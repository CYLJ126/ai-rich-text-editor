package com.arte.ai.infrastructure.provider.deepseek;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.GenerationJson;
import com.arte.ai.infrastructure.http.SseFrame;
import com.arte.ai.infrastructure.provider.chatcompletions.ChatCompletionsResponseMapper;
import com.arte.ai.infrastructure.provider.chatcompletions.ChatCompletionsTools;
import com.arte.ai.infrastructure.provider.chatcompletions.ChatCompletionsWire;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.generation.*;
import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.pojo.tool.ToolSetSnapshot;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.GenerationProviderAdapter;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * DeepSeek 单次文本及工具提议映射
 * <p>
 * 每次订阅拥有独立、有界聚合状态，不调用网络、不推进执行状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public final class DeepSeekGenerationProviderAdapter implements GenerationProviderAdapter<DeepSeekWire.Request, SseFrame> {

    private static final JsonMapper CONTINUATION_JSON = GenerationJson.mapper(ProviderContinuationMaterial.MAX_BYTES);
    private final List<CapabilityDescriptor> capabilities;
    private final boolean useBuiltInSchemas;
    private final ChatCompletionsResponseMapper responses;

    public DeepSeekGenerationProviderAdapter(List<CapabilityDescriptor> capabilities, JsonMapper json) {
        this.useBuiltInSchemas = false;
        this.capabilities = List.copyOf(capabilities);
        this.responses = new ChatCompletionsResponseMapper(json, providerId(), null, false);
        for (var capability : capabilities) {
            ContractChecks.require(capability.kind() == kind() && Set.of(CapabilityDescriptor.Feature.TEXT_INPUT,
                            CapabilityDescriptor.Feature.STREAMING, CapabilityDescriptor.Feature.USAGE_REPORTING,
                            CapabilityDescriptor.Feature.TOOL_CALLS, CapabilityDescriptor.Feature.THINKING, CapabilityDescriptor.Feature.IMAGE_INPUT).containsAll(capability.features()),
                    "Unsupported DeepSeek capability features");
        }
    }

    /**
     * DATABASE 装配只登记本地已实现的 Schema 支持，精确能力版本和当前资格在运行时由业务端口解析。
     */
    public DeepSeekGenerationProviderAdapter(JsonMapper json) {
        this.responses = new ChatCompletionsResponseMapper(json, providerId(), null, false);
        this.capabilities = List.of();
        this.useBuiltInSchemas = true;
    }

    @Override
    public String providerId() {
        return "deepseek";
    }

    @Override
    public CapabilityDescriptor.Kind kind() {
        return CapabilityDescriptor.Kind.GENERATION;
    }

    @Override
    public List<CapabilityDescriptor> capabilities() {
        return capabilities;
    }

    /**
     * 新发布版本复用已登记 Schema；只判断本地协议契约，授权及固定版本仍由目录校验。
     */
    @Override
    public boolean supports(CapabilityDescriptor capability) {
        return capability.kind() == kind()
                && capability.availability() == CapabilityDescriptor.Availability.EXECUTABLE
                && capability.sideEffect() == CapabilityDescriptor.SideEffect.READ_ONLY
                && capability.features().containsAll(Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING))
                && Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING,
                CapabilityDescriptor.Feature.USAGE_REPORTING, CapabilityDescriptor.Feature.TOOL_CALLS,
                CapabilityDescriptor.Feature.THINKING, CapabilityDescriptor.Feature.IMAGE_INPUT).containsAll(capability.features())
                && (useBuiltInSchemas
                ? com.arte.ai.infrastructure.control.ControlDefinitionChecks.INPUT_SCHEMA.equals(capability.inputSchema())
                && com.arte.ai.infrastructure.control.ControlDefinitionChecks.OUTPUT_SCHEMA.equals(capability.outputSchema())
                : capabilities.stream().anyMatch(registered -> Objects.equals(registered.inputSchema(), capability.inputSchema())
                && Objects.equals(registered.outputSchema(), capability.outputSchema())));
    }

    private static final ThinkingContracts.Capability THINKING = new ThinkingContracts.Capability(true, List.of(
            new ThinkingContracts.Option("off", "关闭"),
            new ThinkingContracts.Option("low", "低"),
            new ThinkingContracts.Option("high", "高"),
            new ThinkingContracts.Option("max", "最高")), "off", ThinkingContracts.Visibility.TEXT, true, false, 393_216);

    @Override
    public ThinkingContracts.Capability thinking(ResolvedBinding binding) {
        return binding.capability().features().contains(CapabilityDescriptor.Feature.THINKING)
                && Set.of("deepseek-flash", "deepseek-v4-pro").contains(binding.remoteOperation()) ? THINKING : null;
    }

    @Override
    public boolean supportsToolChat(CapabilityDescriptor capability) {
        return supports(capability) && capability.features().contains(CapabilityDescriptor.Feature.TOOL_CALLS);
    }

    @Override
    public boolean supportsContinuation(ResolvedBinding binding) {
        return thinking(binding) != null && supportsToolChat(binding.capability());
    }

    @Override
    public DeepSeekWire.Request mapRequest(GatewayCall<GenerationRequest> call) {
        return mapRequest(call, null);
    }

    @Override
    public DeepSeekWire.Request mapRequest(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        return mapRequest(call, tools, List.of());
    }

    @Override
    public DeepSeekWire.Request mapRequest(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools,
                                           List<ProviderContinuationMaterial> continuations) {
        var input = call.request().input();
        if (!supports(call.binding().capability())
                || !call.binding().capability().features().contains(CapabilityDescriptor.Feature.STREAMING)
                || !(input.outputFormat() instanceof GenerationRequest.TextOutput)) {
            throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
        }
        return request(call, tools, continuations, java.util.Map.of());
    }

    @Override
    public DeepSeekWire.Request mapVisionRequest(GatewayCall<GenerationRequest> call,
                                                 java.util.Map<com.arte.core.pojo.reference.ArtifactRef, String> images) {
        return request(call, null, List.of(), images);
    }

    private DeepSeekWire.Request request(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools,
                                         List<ProviderContinuationMaterial> continuations,
                                         java.util.Map<com.arte.core.pojo.reference.ArtifactRef, String> images) {
        GenerationRequest input = call.request().input();
        if (!supports(call.binding().capability()) || !(input.outputFormat() instanceof GenerationRequest.TextOutput)) {
            throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
        }
        ChatCompletionsTools toolProtocol = new ChatCompletionsTools(call, tools);
        List<ChatCompletionsWire.Message> messages = images.isEmpty() ? toolProtocol.messages(input.messages())
                : com.arte.ai.infrastructure.provider.VisionWire.chatCompletions(input.messages(), images, false);
        var options = input.options();
        String effort = options.thinkingEffort();
        boolean continuation = continuationCall(call, tools);
        if (effort != null && (!supportsThinking(call.binding(), options, false) || input.action() != null
                || (tools != null || call.runtime().execution().parentExecutionId() != null)
                && (!continuation || !supportsContinuation(call.binding())))) {
            throw GenerationException.beforeSend("UNSUPPORTED_THINKING_CONFIGURATION");
        }
        if (continuation) messages = replay(input.messages(), messages, continuations);
        else if (!continuations.isEmpty()) throw GenerationException.beforeSend("PROVIDER_CONTINUATION_MISMATCH");
        return new DeepSeekWire.Request(messages, call.binding().remoteOperation(), options.maxOutputTokens(),
                options.temperature(), options.topP(), options.stopSequences().isEmpty() ? null : options.stopSequences(),
                true, new ChatCompletionsWire.StreamOptions(true), new DeepSeekWire.Thinking(effort == null ? "disabled" : "enabled"),
                effort, toolProtocol.declarations());
    }

    private static boolean continuationCall(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        return tools != null && call.runtime().execution().parentExecutionId() != null
                && call.request().input().options().thinkingEffort() != null;
    }

    private List<ChatCompletionsWire.Message> replay(List<ChatMessage> history, List<ChatCompletionsWire.Message> mapped,
                                              List<ProviderContinuationMaterial> materials) {
        var ordered = materials.iterator();
        var messages = new ArrayList<>(mapped);
        for (int index = 0; index < history.size(); index++) {
            var message = history.get(index);
            if (message.role() != ChatMessage.Role.ASSISTANT) continue;
            if (!ordered.hasNext()) throw GenerationException.beforeSend("PROVIDER_CONTINUATION_MISSING");
            var material = ordered.next();
            if (!material.messageDigest().equals(CanonicalJson.digest(message)))
                throw GenerationException.beforeSend("PROVIDER_CONTINUATION_MISMATCH");
            ChatCompletionsWire.Message original;
            byte[] payload = material.payload();
            try {
                original = CONTINUATION_JSON.readValue(payload, ChatCompletionsWire.Message.class);
            } catch (RuntimeException invalid) {
                throw GenerationException.beforeSend("INVALID_PROVIDER_CONTINUATION");
            } finally {
                Arrays.fill(payload, (byte) 0);
            }
            if (original == null || !"assistant".equals(original.role()) || original.reasoningContent() == null
                    || original.toolCallId() != null || original.toolCalls() != null && original.toolCalls().stream().anyMatch(Objects::isNull)) {
                throw GenerationException.beforeSend("INVALID_PROVIDER_CONTINUATION");
            }
            var ids = original.toolCalls() == null ? List.of() : original.toolCalls().stream().map(ChatCompletionsWire.ToolProposal::id).toList();
            if (!ids.equals(message.toolCalls().stream().map(ToolCall::callId).toList())) {
                throw GenerationException.beforeSend("INVALID_PROVIDER_CONTINUATION");
            }
            messages.set(index, original);
        }
        if (ordered.hasNext()) throw GenerationException.beforeSend("PROVIDER_CONTINUATION_MISMATCH");
        return List.copyOf(messages);
    }

    /**
     * 完整 JSON 响应映射，仅用于明确的非流响应；当前 Gateway 的传输固定为 SSE。
     */
    @Override
    public ModelResult mapResult(SseFrame frame, GatewayCall<GenerationRequest> call) {
        return mapResult(frame, call, null);
    }

    public ModelResult mapResult(SseFrame frame, GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        if (continuationCall(call, tools))
            throw GenerationException.beforeSend("PROVIDER_CONTINUATION_REQUIRES_STREAM");
        return responses.mapResult(frame, call, tools);
    }

    @Override
    public Flux<GenerationSignal> mapStream(Flux<SseFrame> frames, GatewayCall<GenerationRequest> call) {
        return mapStream(frames, call, null);
    }

    @Override
    public Flux<GenerationSignal> mapStream(Flux<SseFrame> frames, GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        return responses.mapStream(frames, call, tools, continuationCall(call, tools));
    }

    @Override
    public ExecutionError mapError(Throwable failure, GatewayCall<GenerationRequest> call) {
        return responses.mapError(failure, call);
    }
}
