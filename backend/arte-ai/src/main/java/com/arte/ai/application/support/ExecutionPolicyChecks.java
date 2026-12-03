package com.arte.ai.application.support;

import com.arte.ai.application.tool.chat.ToolChatInputs;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.AiExecutionPolicy;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.VisionInput;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.ArtifactRef;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * 受理、派发和外发共用政策规则
 * <p>
 * 不重写原请求、期限或预留。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 15:00 ✾
 */
public final class ExecutionPolicyChecks {

    private ExecutionPolicyChecks() {
    }

    public static void require(AiAdmissionAuthorizationGuard.Check check, AiExecutionPolicy policy, Clock clock) {
        InvocationRequest<?> request = check.request();
        if (!(request.input() instanceof GenerationRequest generation)) {
            throw new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY);
        }
        List<ChatMessage> messages = generation.messages();
        GenerationOptions options1 = generation.options();
        List<GenerationRequest.ToolDefinition> tools = generation.tools();
        GenerationRequest.OutputFormat outputFormat = generation.outputFormat();
        if (request.kind() != CapabilityDescriptor.Kind.GENERATION
                || !(outputFormat instanceof GenerationRequest.TextOutput)
                || !tools.isEmpty() && !check.binding().capability().features().contains(CapabilityDescriptor.Feature.TOOL_CALLS)) {
            throw new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY);
        }
        ExecutionOptions options = request.options();
        requireVision(check, generation);
        if (tools.isEmpty() && (options.maxToolSteps() != 0 || options.maxConcurrentTools() != 0)
                || options1.maxOutputTokens() > policy.maxOutputTokens() || options.maxOutputBytes() > policy.maxOutputBytes()) {
            throw new AdmissionException(ResultCodeEnum.AI_EXECUTION_LIMIT_EXCEEDED);
        }
        Duration timeout = options.requestedTimeout() == null ? policy.maximumTimeout() : options.requestedTimeout();
        if (timeout.compareTo(policy.maximumTimeout()) > 0 || options.deadline().isAfter(clock.instant().plus(timeout))) {
            throw new AdmissionException(ResultCodeEnum.AI_EXECUTION_LIMIT_EXCEEDED);
        }
        if (!clock.instant().isBefore(options.deadline()) || !clock.instant().isBefore(request.context().deadline())) {
            throw new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED);
        }
        AiProperties.Limits limits = ExecutionPolicies.legacy(policy);
        if (check.snapshot() != null) {
            ContextSnapshot snapshot = check.snapshot();
            if (!snapshot.sources().equals(generation.sources()) || !snapshot.messages().equals(messages)) {
                throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
            }
            if (!snapshot.expiresAt().isAfter(clock.instant()) || snapshot.createdAt().isAfter(clock.instant())
                    || snapshot.expiresAt().isAfter(snapshot.createdAt().plus(policy.snapshotRetention()))) {
                throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID);
            }
            if (check.tools() == null && ToolChatInputs.TOKENIZER.equals(snapshot.tokenizerVersion())) {
                // Run 模型子调用的完整工具集合由耐久 Run 及派发端复核；保存的估算含固定协议开销，可还原原输入字节数。
                long inputBytes = snapshot.inputTokens() - 256L - 64L * snapshot.messages().size() - 64L * tools.size();
                if (inputBytes < 0 || inputBytes > policy.maxInputBytes()) {
                    throw new AdmissionException(ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED);
                }
                if (!snapshot.messages().equals(messages)
                        || !snapshot.modelBinding().equals(check.binding().definition())
                        || !snapshot.estimatedTokens()) {
                    throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
                }
            } else if (check.tools() == null) {
                if (snapshot.hasSystemMessage() && (!snapshot.messages().equals(messages) || !tools.isEmpty())) {
                    throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
                }
                TextInputs.verify(snapshot, check.binding(), limits);
            } else {
                ToolChatInputs.verify(snapshot, check.tools(), limits);
            }
        } else if (check.tools() != null) {
            ToolChatInputs.estimate(messages, check.tools(), limits);
        } else if (tools.isEmpty()) TextInputs.validateContext(messages, limits);
    }

    private static void requireVision(AiAdmissionAuthorizationGuard.Check check, GenerationRequest generation) {
        List<ArtifactRef> direct = generation.messages().stream().flatMap(message -> message.content().stream())
                .filter(ChatMessage.Artifact.class::isInstance).map(ChatMessage.Artifact.class::cast)
                .map(ChatMessage.Artifact::reference).toList();
        VisionInput vision = generation.vision();
        if (vision == null) {
            if (!direct.isEmpty()) {
                throw new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY);
            }
            return;
        }
        int maximum = VisionInput.maximumImageTokens(check.binding().remoteOperation());
        if (generation.action() != null || generation.options().thinkingEffort() != null || !generation.tools().isEmpty()
                || check.request().context().parentExecutionId() != null || check.request().options().spendLimit() == null
                || !direct.isEmpty() && (maximum == 0
                || !check.binding().capability().features().contains(CapabilityDescriptor.Feature.IMAGE_INPUT))) {
            throw new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY);
        }
        if (!vision.images().stream().map(VisionInput.Image::original).toList().equals(direct.stream().distinct().toList())
                || !vision.dependencies().containsAll(direct) || vision.imageTokens() != (long) direct.size() * maximum) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
        ContextSnapshot snapshot = check.snapshot();
        if (snapshot != null && Math.addExact(snapshot.inputTokens(), vision.imageTokens()) > snapshot.budget().maxInputTokens()) {
            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_CAPACITY_EXCEEDED);
        }
    }
}
