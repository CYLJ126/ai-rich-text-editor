package com.arte.ai.infrastructure.provider.qwen;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.SseFrame;
import com.arte.ai.infrastructure.provider.chatcompletions.ChatCompletionsResponseMapper;
import com.arte.ai.infrastructure.provider.chatcompletions.ChatCompletionsTools;
import com.arte.ai.infrastructure.provider.chatcompletions.ChatCompletionsWire;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ExecutionTarget;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.GenerationSignal;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.pojo.tool.ToolSetSnapshot;
import com.arte.ai.spi.adapter.GenerationProviderAdapter;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.List;
import java.util.Set;

import static com.arte.ai.pojo.control.CapabilityDescriptor.Feature.*;

/**
 * 千问已验收模型和端点的 OpenAI 兼容 Chat Completions 适配。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:18 ✾
 */
public final class QwenGenerationProviderAdapter implements GenerationProviderAdapter<QwenWire.Request, SseFrame> {

    public static final String MODEL = "qwen-plus-2025-12-01";
    public static final URI ENDPOINT = URI.create("https://dashscope.aliyuncs.com/compatible-mode/v1");
    public static final String QWEN4_MAX = "qwen4-max";
    public static final URI QWEN4_MAX_ENDPOINT = URI.create("https://maas.qianwenaiapi.com/compatible-mode/v1");
    private static final int CONTEXT_WINDOW = 1_000_000;
    private static final int PLUS_MAX_OUTPUT = 32_768;
    private static final int PLUS_MIN_THINKING_OUTPUT = 64;
    private static final int QWEN4_MAX_PLAIN_OUTPUT = 131_072;
    private static final int QWEN4_MAX_THINKING_OUTPUT = 262_144;
    // 百炼在思考上限处补充结束标记，计入 completion_tokens。
    private static final int REASONING_TOKEN_OVERHEAD = 16;
    private static final Set<CapabilityDescriptor.Feature> FEATURES = Set.of(TEXT_INPUT, STREAMING, USAGE_REPORTING, THINKING, TOOL_CALLS, CapabilityDescriptor.Feature.IMAGE_INPUT);
    private static final ThinkingContracts.Capability PLUS_THINKING = new ThinkingContracts.Capability(true, List.of(
            new ThinkingContracts.Option("off", "关闭"),
            new ThinkingContracts.Option("on", "开启")), "off", ThinkingContracts.Visibility.TEXT, true, false, PLUS_MAX_OUTPUT);
    private static final ThinkingContracts.Capability QWEN4_MAX_THINKING = new ThinkingContracts.Capability(true, List.of(
            new ThinkingContracts.Option("off", "关闭"),
            new ThinkingContracts.Option("low", "低"),
            new ThinkingContracts.Option("high", "高"),
            new ThinkingContracts.Option("xhigh", "极高")), "off", ThinkingContracts.Visibility.TEXT, true, false, QWEN4_MAX_THINKING_OUTPUT);
    private static final ChatCompletionsWire.StreamOptions INCLUDE_USAGE = new ChatCompletionsWire.StreamOptions(true);

    private final ChatCompletionsResponseMapper plusResponses;
    private final ChatCompletionsResponseMapper maxResponses;

    public QwenGenerationProviderAdapter(JsonMapper json) {
        plusResponses = new ChatCompletionsResponseMapper(json, providerId(), MODEL, true);
        maxResponses = new ChatCompletionsResponseMapper(json, providerId(), QWEN4_MAX, true);
    }

    @Override
    public String providerId() {
        return "qwen";
    }

    @Override
    public CapabilityDescriptor.Kind kind() {
        return CapabilityDescriptor.Kind.GENERATION;
    }

    @Override
    public List<CapabilityDescriptor> capabilities() {
        return List.of();
    }

    @Override
    public boolean supports(CapabilityDescriptor capability) {
        return capability.kind() == kind()
                && capability.availability() == CapabilityDescriptor.Availability.EXECUTABLE
                && capability.sideEffect() == CapabilityDescriptor.SideEffect.READ_ONLY
                && capability.features().containsAll(Set.of(TEXT_INPUT, STREAMING))
                && FEATURES.containsAll(capability.features())
                && ControlDefinitionChecks.INPUT_SCHEMA.equals(capability.inputSchema())
                && ControlDefinitionChecks.OUTPUT_SCHEMA.equals(capability.outputSchema());
    }

    private boolean supportsModel(ResolvedBinding binding) {
        return binding.target() instanceof ExecutionTarget.Remote remote
                && (MODEL.equals(remote.operation()) || QWEN4_MAX.equals(remote.operation()))
                && supports(binding.capability()) && binding.contextWindowTokens() <= CONTEXT_WINDOW;
    }

    private static boolean qwen4Max(ResolvedBinding binding) {
        return binding.target() instanceof ExecutionTarget.Remote remote && QWEN4_MAX.equals(remote.operation());
    }

    @Override
    public boolean supportsBinding(ResolvedBinding binding, ConnectionDefinition connection) {
        var endpoint = connection.endpoint();
        var expected = qwen4Max(binding) ? QWEN4_MAX_ENDPOINT : ENDPOINT;
        return supportsModel(binding) && (expected.equals(endpoint) || (expected + "/").equals(endpoint.toString()));
    }

    @Override
    public ThinkingContracts.Capability thinking(ResolvedBinding binding) {
        if (!supportsModel(binding) || !binding.capability().features().contains(THINKING)) return null;
        return qwen4Max(binding) ? QWEN4_MAX_THINKING : PLUS_THINKING;
    }

    @Override
    public boolean supportsThinking(ResolvedBinding binding, GenerationOptions options, boolean usesTools) {
        return (qwen4Max(binding) || options.maxOutputTokens() >= PLUS_MIN_THINKING_OUTPUT)
                && GenerationProviderAdapter.super.supportsThinking(binding, options, usesTools);
    }

    @Override
    public boolean supportsToolChat(CapabilityDescriptor capability) {
        return supports(capability) && capability.features().contains(TOOL_CALLS);
    }

    @Override
    public QwenWire.Request mapRequest(GatewayCall<GenerationRequest> call) {
        return mapRequest(call, null);
    }

    @Override
    public QwenWire.Request mapRequest(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        return request(call, tools, java.util.Map.of());
    }

    @Override
    public QwenWire.Request mapVisionRequest(GatewayCall<GenerationRequest> call,
                                             java.util.Map<com.arte.core.pojo.reference.ArtifactRef, String> images) {
        return request(call, null, images);
    }

    private QwenWire.Request request(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools,
                                     java.util.Map<com.arte.core.pojo.reference.ArtifactRef, String> images) {
        var input = call.request().input();
        var options = input.options();
        boolean max = qwen4Max(call.binding());
        boolean thinking = options.thinkingEffort() != null;
        int maximum = !max ? PLUS_MAX_OUTPUT : thinking ? QWEN4_MAX_THINKING_OUTPUT : QWEN4_MAX_PLAIN_OUTPUT;
        if (!supportsModel(call.binding()) || !(input.outputFormat() instanceof GenerationRequest.TextOutput)
                || options.maxOutputTokens() > maximum || options.stopSequences().size() > 4) {
            throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
        }
        if (thinking && (!supportsThinking(call.binding(), options, tools != null || !input.tools().isEmpty())
                || input.action() != null || call.runtime().execution().parentExecutionId() != null)) {
            throw GenerationException.beforeSend("UNSUPPORTED_THINKING_CONFIGURATION");
        }
        var toolProtocol = new ChatCompletionsTools(call, tools);
        List<ChatCompletionsWire.Message> messages = images.isEmpty() ? toolProtocol.messages(input.messages())
                : com.arte.ai.infrastructure.provider.VisionWire.chatCompletions(input.messages(), images, true);
        var stop = options.stopSequences().isEmpty() ? null : options.stopSequences();
        if (max) {
            // 仅当前轮展示思考，显式关闭供应商默认的历史思考回放。
            return new QwenWire.Request(messages, QWEN4_MAX, null, options.maxOutputTokens(), options.temperature(),
                    options.topP(), stop, true, INCLUDE_USAGE, thinking, null, options.thinkingEffort(), false,
                    toolProtocol.declarations());
        }
        int answerTokens = thinking ? options.maxOutputTokens() / 2 : options.maxOutputTokens();
        Integer thinkingBudget = thinking ? options.maxOutputTokens() - answerTokens - REASONING_TOKEN_OVERHEAD : null;
        return new QwenWire.Request(messages, MODEL, answerTokens, null, options.temperature(),
                options.topP(), stop, true, INCLUDE_USAGE, thinking, thinkingBudget, null, null, toolProtocol.declarations());
    }

    private ChatCompletionsResponseMapper responses(GatewayCall<GenerationRequest> call) {
        return qwen4Max(call.binding()) ? maxResponses : plusResponses;
    }

    @Override
    public ModelResult mapResult(SseFrame frame, GatewayCall<GenerationRequest> call) {
        return responses(call).mapResult(frame, call, null);
    }

    @Override
    public Flux<GenerationSignal> mapStream(Flux<SseFrame> frames, GatewayCall<GenerationRequest> call) {
        return mapStream(frames, call, null);
    }

    @Override
    public Flux<GenerationSignal> mapStream(Flux<SseFrame> frames, GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        return responses(call).mapStream(frames, call, tools, false);
    }

    @Override
    public ExecutionError mapError(Throwable failure, GatewayCall<GenerationRequest> call) {
        return responses(call).mapError(failure, call);
    }
}
