package com.arte.ainew.infrastructure.provider.qwen;

import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.infrastructure.control.ControlDefinitionChecks;
import com.arte.ainew.infrastructure.http.GenerationException;
import com.arte.ainew.infrastructure.http.SseFrame;
import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsResponseMapper;
import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsTools;
import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsWire;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ExecutionTarget;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.generation.GenerationOptions;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.GenerationSignal;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.ainew.pojo.thinking.ThinkingContracts;
import com.arte.ainew.pojo.tool.ToolSetSnapshot;
import com.arte.ainew.spi.adapter.GenerationProviderAdapter;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.List;
import java.util.Set;

import static com.arte.ainew.pojo.control.CapabilityDescriptor.Feature.*;

/**
 * 百炼北京 OpenAI 兼容接口的千问 Plus 固定快照。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:18 ✾
 */
public final class QwenGenerationProviderAdapter implements GenerationProviderAdapter<QwenWire.Request, SseFrame> {

    public static final String MODEL = "qwen-plus-2025-12-01";
    public static final URI ENDPOINT = URI.create("https://dashscope.aliyuncs.com/compatible-mode/v1");
    private static final int MAX_OUTPUT_TOKENS = 32_768;
    private static final int MIN_THINKING_OUTPUT = 64;
    // 百炼在思考上限处补充结束标记，计入 completion_tokens。
    private static final int REASONING_TOKEN_OVERHEAD = 16;
    private static final Set<CapabilityDescriptor.Feature> FEATURES = Set.of(TEXT_INPUT, STREAMING, USAGE_REPORTING, THINKING, TOOL_CALLS);
    private static final ThinkingContracts.Capability THINKING_CAPABILITY = new ThinkingContracts.Capability(true, List.of(
            new ThinkingContracts.Option("off", "关闭"),
            new ThinkingContracts.Option("on", "开启")), "off", ThinkingContracts.Visibility.TEXT, true, false, MAX_OUTPUT_TOKENS);

    private final ChatCompletionsResponseMapper responses;

    public QwenGenerationProviderAdapter(JsonMapper json) {
        responses = new ChatCompletionsResponseMapper(json, providerId(), MODEL, true);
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
        return binding.target() instanceof ExecutionTarget.Remote remote && MODEL.equals(remote.operation())
                && binding.contextWindowTokens() != null && binding.contextWindowTokens() <= 1_000_000
                && supports(binding.capability());
    }

    @Override
    public boolean supportsBinding(ResolvedBinding binding, ConnectionDefinition connection) {
        var endpoint = connection.endpoint();
        return supportsModel(binding) && (ENDPOINT.equals(endpoint) || (ENDPOINT + "/").equals(endpoint.toString()));
    }

    @Override
    public ThinkingContracts.Capability thinking(ResolvedBinding binding) {
        return supportsModel(binding) && binding.capability().features().contains(THINKING) ? THINKING_CAPABILITY : null;
    }

    @Override
    public boolean supportsThinking(ResolvedBinding binding, GenerationOptions options, boolean usesTools) {
        return options.maxOutputTokens() >= MIN_THINKING_OUTPUT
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
        var input = call.request().input();
        var options = input.options();
        if (!supportsModel(call.binding()) || !(input.outputFormat() instanceof GenerationRequest.TextOutput)
                || options.maxOutputTokens() > MAX_OUTPUT_TOKENS || options.stopSequences().size() > 4) {
            throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
        }
        boolean thinking = options.thinkingEffort() != null;
        if (thinking && (!supportsThinking(call.binding(), options, tools != null || !input.tools().isEmpty())
                || input.action() != null || call.runtime().execution().parentExecutionId() != null)) {
            throw GenerationException.beforeSend("UNSUPPORTED_THINKING_CONFIGURATION");
        }
        var toolProtocol = new ChatCompletionsTools(call, tools);
        int answerTokens = thinking ? options.maxOutputTokens() / 2 : options.maxOutputTokens();
        Integer thinkingBudget = thinking ? options.maxOutputTokens() - answerTokens - REASONING_TOKEN_OVERHEAD : null;
        var stop = options.stopSequences().isEmpty() ? null : options.stopSequences();
        return new QwenWire.Request(toolProtocol.messages(input.messages()), MODEL, answerTokens, options.temperature(),
                options.topP(), stop, true, new ChatCompletionsWire.StreamOptions(true), thinking,
                thinkingBudget, toolProtocol.declarations());
    }

    @Override
    public ModelResult mapResult(SseFrame frame, GatewayCall<GenerationRequest> call) {
        return responses.mapResult(frame, call, null);
    }

    @Override
    public Flux<GenerationSignal> mapStream(Flux<SseFrame> frames, GatewayCall<GenerationRequest> call) {
        return mapStream(frames, call, null);
    }

    @Override
    public Flux<GenerationSignal> mapStream(Flux<SseFrame> frames, GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        return responses.mapStream(frames, call, tools, false);
    }

    @Override
    public ExecutionError mapError(Throwable failure, GatewayCall<GenerationRequest> call) {
        return responses.mapError(failure, call);
    }
}
