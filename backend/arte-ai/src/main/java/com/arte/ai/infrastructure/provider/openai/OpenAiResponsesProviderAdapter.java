package com.arte.ai.infrastructure.provider.openai;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.OpenAiResponsesProtocolAdapter;
import com.arte.ai.infrastructure.http.SseFrame;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ExecutionTarget;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.generation.*;
import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.GenerationProviderAdapter;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import static com.arte.ai.pojo.control.CapabilityDescriptor.Feature.*;

/**
 * OpenAI Responses 单次文本生成和思考摘要映射
 * <p>
 * 校验精确模型和请求选项，每次订阅独立聚合正文与思考摘要，并根据供应商的终态事件生成结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:06 ✾
 */
public final class OpenAiResponsesProviderAdapter implements GenerationProviderAdapter<OpenAiResponsesWire.Request, SseFrame> {

    public static final String PROVIDER = "openai";
    public static final String COMPATIBLE_PROVIDER = "openai-compatible";
    public static final String MODEL = "gpt-5.4-mini-2026-03-17";
    private static final String GPT_6_2_SOL = "gpt-6.2-sol";
    public static final URI ENDPOINT = URI.create("https://api.openai.com/v1");
    private static final int CONTEXT_WINDOW = 400_000;
    private static final int MAX_OUTPUT = 128_000;
    private static final int MIN_OUTPUT = 16;
    private static final Set<CapabilityDescriptor.Feature> FEATURES = Set.of(TEXT_INPUT, STREAMING, USAGE_REPORTING, THINKING, CapabilityDescriptor.Feature.IMAGE_INPUT);
    private static final Set<CapabilityDescriptor.Feature> COMPATIBLE_FEATURES = Set.of(TEXT_INPUT, STREAMING, USAGE_REPORTING);
    private static final ThinkingContracts.Capability THINKING_OPTIONS = new ThinkingContracts.Capability(true, List.of(
            new ThinkingContracts.Option("off", "关闭"),
            new ThinkingContracts.Option("low", "低"),
            new ThinkingContracts.Option("medium", "中"),
            new ThinkingContracts.Option("high", "高"),
            new ThinkingContracts.Option("xhigh", "极高")), "off", ThinkingContracts.Visibility.SUMMARY, true, false, MAX_OUTPUT);

    private final JsonMapper json;
    private final String provider;

    public OpenAiResponsesProviderAdapter(JsonMapper json) {
        this(json, PROVIDER);
    }

    private OpenAiResponsesProviderAdapter(JsonMapper json, String provider) {
        this.json = json;
        this.provider = provider;
    }

    public static OpenAiResponsesProviderAdapter compatible(JsonMapper json) {
        return new OpenAiResponsesProviderAdapter(json, COMPATIBLE_PROVIDER);
    }

    @Override
    public String providerId() {
        return provider;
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
                && (PROVIDER.equals(provider) ? FEATURES : COMPATIBLE_FEATURES).containsAll(capability.features())
                && ControlDefinitionChecks.INPUT_SCHEMA.equals(capability.inputSchema())
                && ControlDefinitionChecks.OUTPUT_SCHEMA.equals(capability.outputSchema());
    }

    private boolean supportsModel(ResolvedBinding binding) {
        return binding.target() instanceof ExecutionTarget.Remote remote && supports(binding.capability())
                && (PROVIDER.equals(provider)
                ? MODEL.equals(remote.operation()) && binding.contextWindowTokens() <= CONTEXT_WINDOW
                : compatibleModel(remote.operation()));
    }

    public static boolean supportsProbe(ConnectionDefinition connection, String model) {
        if (!OpenAiResponsesProtocolAdapter.DEFINITION.equals(connection.protocol())) {
            return false;
        }
        URI endpoint = connection.endpoint();
        if (PROVIDER.equals(connection.providerId())) {
            return MODEL.equals(model) && (ENDPOINT.equals(endpoint) || (ENDPOINT + "/").equals(endpoint.toString()));
        }
        return COMPATIBLE_PROVIDER.equals(connection.providerId()) && "https".equalsIgnoreCase(endpoint.getScheme())
                && compatibleModel(model);
    }

    private static boolean compatibleModel(String model) {
        return model != null && !model.isBlank() && model.length() <= 256
                && model.chars().noneMatch(value -> Character.isISOControl(value) || Character.isWhitespace(value));
    }

    @Override
    public boolean supportsBinding(ResolvedBinding binding, ConnectionDefinition connection) {
        return provider.equals(connection.providerId()) && supportsModel(binding)
                && supportsProbe(connection, binding.remoteOperation());
    }

    @Override
    public ThinkingContracts.Capability thinking(ResolvedBinding binding) {
        return supportsModel(binding) && binding.capability().features().contains(THINKING) ? THINKING_OPTIONS : null;
    }

    @Override
    public boolean supportsThinking(ResolvedBinding binding, GenerationOptions options, boolean usesTools) {
        return supportsOptions(options) && GenerationProviderAdapter.super.supportsThinking(binding, options, usesTools);
    }

    private static boolean supportsOptions(GenerationOptions options) {
        return options.maxOutputTokens() >= MIN_OUTPUT && options.maxOutputTokens() <= MAX_OUTPUT
                && options.stopSequences().isEmpty();
    }

    @Override
    public OpenAiResponsesWire.Request mapRequest(GatewayCall<GenerationRequest> call) {
        return mapVisionRequest(call, java.util.Map.of());
    }

    @Override
    public OpenAiResponsesWire.Request mapVisionRequest(GatewayCall<GenerationRequest> call,
                                                        java.util.Map<com.arte.core.pojo.reference.ArtifactRef, String> images) {
        var input = call.request().input();
        var options = input.options();
        if (!supportsModel(call.binding()) || !(input.outputFormat() instanceof GenerationRequest.TextOutput)
                || !PROVIDER.equals(provider) && (!images.isEmpty() || input.vision() != null && !input.vision().images().isEmpty())
                || !input.tools().isEmpty() || !supportsOptions(options)) {
            throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
        }
        String effort = options.thinkingEffort();
        if (effort != null && (!supportsThinking(call.binding(), options, false)
                || input.action() != null || call.runtime().execution().parentExecutionId() != null)) {
            throw GenerationException.beforeSend("UNSUPPORTED_THINKING_CONFIGURATION");
        }
        List<OpenAiResponsesWire.Message> messages = input.messages().stream().map(message -> message(message, images)).toList();
        String model = call.binding().remoteOperation();
        if (GPT_6_2_SOL.equals(model)) {
            // GPT-6.2 Sol requires reasoning and does not accept sampling parameters.
            return new OpenAiResponsesWire.Request(model, messages, options.maxOutputTokens(), null, null,
                    new OpenAiResponsesWire.Reasoning("low", null), null, true, false);
        }
        OpenAiResponsesWire.Reasoning reasoning = null;
        if (PROVIDER.equals(provider)) {
            reasoning = effort == null ? new OpenAiResponsesWire.Reasoning("none", null)
                    : new OpenAiResponsesWire.Reasoning(effort, "auto");
        }
        return new OpenAiResponsesWire.Request(model, messages, options.maxOutputTokens(), options.temperature(),
                options.topP(), reasoning, PROVIDER.equals(provider) ? "disabled" : null, true, false);
    }

    private static OpenAiResponsesWire.Message message(ChatMessage message,
                                                       java.util.Map<com.arte.core.pojo.reference.ArtifactRef, String> images) {
        if (!message.toolCalls().isEmpty() || message.toolCallId() != null) {
            throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
        }
        String role = switch (message.role()) {
            case SYSTEM -> "system";
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case TOOL -> throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
        };
        if (message.content().stream().anyMatch(ChatMessage.Artifact.class::isInstance)) {
            if (message.role() != ChatMessage.Role.USER) {
                throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
            }
            return new OpenAiResponsesWire.Message(role, com.arte.ai.infrastructure.provider.VisionWire.responses(message, images));
        }
        var text = new StringBuilder();
        for (var part : message.content()) {
            if (!(part instanceof ChatMessage.Text fragment)) {
                throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
            }
            text.append(fragment.text());
        }
        return new OpenAiResponsesWire.Message(role, text.toString());
    }

    @Override
    public ModelResult mapResult(SseFrame frame, GatewayCall<GenerationRequest> call) {
        return new Stream(call).accept(frame).stream()
                .filter(GenerationSignal.Result.class::isInstance).map(GenerationSignal.Result.class::cast)
                .map(GenerationSignal.Result::result).findFirst()
                .orElseThrow(() -> GenerationException.output("INVALID_PROVIDER_COMPLETION"));
    }

    @Override
    public Flux<GenerationSignal> mapStream(Flux<SseFrame> frames, GatewayCall<GenerationRequest> call) {
        return Flux.defer(() -> {
            var stream = new Stream(call);
            return frames.concatMapIterable(stream::accept, 1)
                    .takeUntil(signal -> signal instanceof GenerationSignal.Result)
                    .concatWith(Flux.defer(() -> stream.ended ? Flux.empty()
                            : Flux.error(GenerationException.output("MISSING_GENERATION_TERMINAL"))))
                    .onErrorResume(error -> Flux.just(stream.failure(error)));
        });
    }

    @Override
    public ExecutionError mapError(Throwable failure, GatewayCall<GenerationRequest> call) {
        var error = Exceptions.unwrap(failure);
        String trace = call.request().context().traceId();
        if (error instanceof GenerationException known) return known.error(trace);
        if (error instanceof DataBufferLimitException) return GenerationException.output("SSE_FRAME_LIMIT_EXCEEDED").error(trace);
        if (error instanceof AccessDeniedException) {
            return new ExecutionError("AUTHORIZATION_DENIED", ExecutionError.Phase.AUTHORIZATION, false,
                    ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, trace);
        }
        String code = error instanceof CancellationException ? "INVOCATION_CANCELLED"
                : error instanceof TimeoutException ? "INVOCATION_TIMED_OUT" : "PROVIDER_INTERACTION_FAILED";
        return new ExecutionError(code, ExecutionError.Phase.INVOCATION, false,
                ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN, trace);
    }

    private final class Stream {
        private final GatewayCall<GenerationRequest> call;
        private final boolean showSummary;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder summary = new StringBuilder();
        private final long maxBytes;
        private long textBytes;
        private String responseId;
        private Usage usage = Usage.unknown();
        private boolean ended;

        private Stream(GatewayCall<GenerationRequest> call) {
            this.call = call;
            showSummary = call.request().input().options().thinkingEffort() != null;
            maxBytes = call.request().options().maxOutputBytes();
        }

        private List<GenerationSignal> accept(SseFrame frame) {
            if (!(frame instanceof SseFrame.Data data)) {
                throw GenerationException.output("MISSING_GENERATION_TERMINAL");
            }
            JsonNode event;
            try {
                event = json.readTree(data.json());
            } catch (RuntimeException invalid) {
                throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
            }
            if (event == null || !event.path("type").isString()) {
                throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
            }
            return switch (event.path("type").asString()) {
                case "response.created", "response.in_progress" -> {
                    checkIdentity(event.path("response"));
                    yield List.of();
                }
                case "response.output_text.delta" -> textDelta(requiredText(event.path("delta")));
                case "response.reasoning_summary_text.delta" -> summaryDelta(requiredText(event.path("delta")));
                case "response.completed", "response.incomplete" -> terminal(event);
                case "response.failed", "error" -> throw GenerationException.output("PROVIDER_RESPONSE_FAILED");
                default -> List.of();
            };
        }

        private void checkIdentity(JsonNode response) {
            String id = requiredText(response.path("id"));
            if (id.isBlank() || id.length() > 256 || responseId != null && !responseId.equals(id)) {
                throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
            }
            if (!call.binding().remoteOperation().equals(requiredText(response.path("model")))) {
                throw GenerationException.output("UNEXPECTED_PROVIDER_MODEL");
            }
            responseId = id;
        }

        private List<GenerationSignal> textDelta(String delta) {
            if (delta.isEmpty()) return List.of();
            textBytes += delta.getBytes(StandardCharsets.UTF_8).length;
            if (textBytes > maxBytes || (long) text.length() + delta.length() > ContractChecks.MAX_TEXT_CHARS) {
                throw GenerationException.output("OUTPUT_LIMIT_EXCEEDED");
            }
            text.append(delta);
            return List.of(new GenerationSignal.Delta(new GenerationEvent.TextDelta(delta)));
        }

        private List<GenerationSignal> summaryDelta(String delta) {
            if (!showSummary || delta.isEmpty() || summary.length() > ThinkingContracts.MAX_VISIBLE_CHARS) return List.of();
            summary.append(delta);
            return List.of(new GenerationSignal.ThinkingText(delta, ThinkingContracts.BlockKind.SUMMARY));
        }

        private List<GenerationSignal> terminal(JsonNode event) {
            JsonNode response = event.path("response");
            checkIdentity(response);
            boolean completed = "response.completed".equals(event.path("type").asString());
            if (!(completed ? "completed" : "incomplete").equals(response.path("status").asString())
                    || !response.path("output").isArray()) {
                throw GenerationException.output("INVALID_PROVIDER_COMPLETION");
            }
            usage = reportedUsage(response.path("usage"));
            var answer = new StringBuilder();
            var finalSummary = new StringBuilder();
            boolean refused = false;
            for (JsonNode item : response.path("output")) {
                switch (item.path("type").asString()) {
                    case "reasoning" -> {
                        if (showSummary) {
                            for (JsonNode part : item.path("summary")) {
                                if ("summary_text".equals(part.path("type").asString())) {
                                    finalSummary.append(requiredText(part.path("text")));
                                }
                            }
                        }
                    }
                    case "message" -> {
                        if (!"assistant".equals(item.path("role").asString()) || !item.path("content").isArray()) {
                            throw GenerationException.output("INVALID_PROVIDER_COMPLETION");
                        }
                        for (JsonNode part : item.path("content")) {
                            switch (part.path("type").asString()) {
                                case "output_text" -> answer.append(requiredText(part.path("text")));
                                case "refusal" -> refused = true;
                                default -> throw GenerationException.output("UNSUPPORTED_PROVIDER_OUTPUT");
                            }
                        }
                    }
                    default -> throw GenerationException.output("UNSUPPORTED_PROVIDER_OUTPUT");
                }
            }
            if (!answer.toString().startsWith(text.toString())) {
                throw GenerationException.output("INVALID_PROVIDER_COMPLETION");
            }
            var signals = new ArrayList<GenerationSignal>();
            signals.addAll(textDelta(answer.substring(text.length())));
            if (finalSummary.toString().startsWith(summary.toString())) {
                signals.addAll(summaryDelta(finalSummary.substring(summary.length())));
            }
            String incompleteReason = response.path("incomplete_details").path("reason").asString();
            var reason = refused || "content_filter".equals(incompleteReason) ? ModelResult.FinishReason.CONTENT_FILTER
                    : completed ? ModelResult.FinishReason.STOP : "max_output_tokens".equals(incompleteReason)
                    ? ModelResult.FinishReason.LENGTH : ModelResult.FinishReason.OTHER;
            if (reason == ModelResult.FinishReason.STOP && text.toString().isBlank()) {
                throw GenerationException.output("INVALID_PROVIDER_COMPLETION");
            }
            if (usage.basis() != Usage.Basis.UNKNOWN) {
                signals.add(new GenerationSignal.Delta(new GenerationEvent.UsageReported(usage)));
            }
            signals.add(new GenerationSignal.Delta(new GenerationEvent.Finished(reason)));
            signals.add(new GenerationSignal.Result(result(reason, reason == ModelResult.FinishReason.STOP)));
            ended = true;
            return signals;
        }

        private ModelResult result(ModelResult.FinishReason reason, boolean complete) {
            String answer = text.toString();
            var outputs = answer.isBlank() ? List.<ChatMessage>of() : List.of(new ChatMessage(
                    CanonicalJson.key(call.attempt().attemptId(), "assistant-output"), ChatMessage.Role.ASSISTANT,
                    List.of(new ChatMessage.Text(answer)), List.of(), null));
            return new ModelResult(CanonicalJson.key(call.request().context().executionId(), call.attempt().attemptId(), "model-result"),
                    new ModelResult.ModelIdentity(provider, call.binding().remoteOperation(), null), outputs, reason, complete, null, usage, List.of());
        }

        private GenerationSignal.Failure failure(Throwable error) {
            var partial = text.toString().isBlank() ? null : result(ModelResult.FinishReason.OTHER, false);
            return new GenerationSignal.Failure(mapError(error, call), usage, partial);
        }
    }

    private static String requiredText(JsonNode node) {
        if (!node.isString()) throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
        return node.asString();
    }

    private static Usage reportedUsage(JsonNode usage) {
        var input = usage.path("input_tokens");
        var output = usage.path("output_tokens");
        var total = usage.path("total_tokens");
        if (!input.isIntegralNumber() || !input.canConvertToLong() || !output.isIntegralNumber()
                || !output.canConvertToLong() || !total.isIntegralNumber() || !total.canConvertToLong()) {
            return Usage.unknown();
        }
        long in = input.asLong();
        long out = output.asLong();
        long sum = total.asLong();
        // Responses already includes reasoning tokens in output_tokens.
        return in < 0 || out < 0 || in > Long.MAX_VALUE - out || sum != in + out ? Usage.unknown()
                : new Usage(Usage.Basis.PROVIDER_REPORTED, in, out, sum);
    }
}
