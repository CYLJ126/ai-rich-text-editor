package com.arte.ai.infrastructure.provider.chatcompletions;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.GenerationJson;
import com.arte.ai.infrastructure.http.SseFrame;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.generation.*;
import com.arte.ai.pojo.tool.ToolExecutionPolicy;
import com.arte.ai.pojo.tool.ToolSetSnapshot;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.core.diagnostics.SafeExceptionDiagnostics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/**
 * Chat Completions 的有界响应聚合。是否要求固定返回模型和允许协议占位符由供应商适配器声明。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:18 ✾
 */
@Slf4j
public final class ChatCompletionsResponseMapper {
    private static final JsonMapper CONTINUATION_JSON = GenerationJson.mapper(ProviderContinuationMaterial.MAX_BYTES);
    private final JsonMapper json;
    private final String providerId;
    private final String expectedModel;
    private final boolean allowsToolPlaceholders;

    public ChatCompletionsResponseMapper(JsonMapper json, String providerId, String expectedModel, boolean allowsToolPlaceholders) {
        this.json = json;
        this.providerId = providerId;
        this.expectedModel = expectedModel;
        this.allowsToolPlaceholders = allowsToolPlaceholders;
    }

    public ModelResult mapResult(SseFrame frame, GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
        if (!(frame instanceof SseFrame.Data data)) {
            throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
        }
        var state = new State(call, tools, false);
        state.accept(parse(data), false);
        return state.result(true);
    }

    public Flux<GenerationSignal> mapStream(Flux<SseFrame> responses, GatewayCall<GenerationRequest> call,
                                            ToolSetSnapshot tools, boolean captureAssistantMessage) {
        return Flux.defer(() -> {
            var state = new State(call, tools, captureAssistantMessage);
            return responses.takeUntil(frame -> frame instanceof SseFrame.Done).concatMap(frame -> {
                        if (frame instanceof SseFrame.Done) {
                            state.done = true;
                            return Flux.fromIterable(state.end());
                        }
                        return Flux.fromIterable(state.accept(parse((SseFrame.Data) frame), true));
                    }, 1)
                    .concatWith(Flux.defer(() -> state.done ? Flux.empty()
                            : Flux.error(GenerationException.output("PROVIDER_STREAM_INTERRUPTED"))))
                    .onErrorResume(error -> Flux.just(state.failure(error)));
        });
    }

    private ChatCompletionsWire.Response parse(SseFrame.Data frame) {
        try {
            return json.readValue(frame.json(), ChatCompletionsWire.Response.class);
        } catch (RuntimeException ignored) {
            throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
        }
    }

    public ExecutionError mapError(Throwable failure, GatewayCall<GenerationRequest> call) {
        var error = Exceptions.unwrap(failure);
        if (error instanceof GenerationException known) {
            return known.error(call.request().context().traceId());
        }
        if (error instanceof org.springframework.core.io.buffer.DataBufferLimitException) {
            return GenerationException.output("SSE_FRAME_LIMIT_EXCEEDED").error(call.request().context().traceId());
        }
        if (error instanceof AccessDeniedException) {
            return new ExecutionError("AUTHORIZATION_DENIED", ExecutionError.Phase.AUTHORIZATION, false,
                    ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, call.request().context().traceId());
        }
        String code = error instanceof CancellationException ? "INVOCATION_CANCELLED"
                : error instanceof TimeoutException ? "INVOCATION_TIMED_OUT" : "PROVIDER_INTERACTION_FAILED";
        return new ExecutionError(code, ExecutionError.Phase.INVOCATION, false, ExecutionError.SideEffect.POSSIBLE,
                ExecutionError.Certainty.UNKNOWN, call.request().context().traceId());
    }

    private final class State {
        private final GatewayCall<GenerationRequest> call;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning;
        private final ChatCompletionsTools tools;
        private final TreeMap<Integer, Proposal> proposals = new TreeMap<>();
        private final Set<String> callIds = new HashSet<>();
        private long characters;
        private long bytes;
        private String responseId;
        private String model;
        private ModelResult.FinishReason finish;
        private Usage usage = Usage.unknown();
        private boolean done;
        private boolean reasoningPresent;
        private boolean reasoningExceeded;
        private boolean contentPresent;

        State(GatewayCall<GenerationRequest> call, ToolSetSnapshot snapshot, boolean captureAssistantMessage) {
            this.call = call;
            reasoning = captureAssistantMessage ? new StringBuilder() : null;
            tools = new ChatCompletionsTools(call, snapshot);
            if (snapshot != null || call.request().input().vision() == null) {
                tools.messages(call.request().input().messages());
            }
        }

        List<GenerationSignal> accept(ChatCompletionsWire.Response response, boolean streaming) {
            if (done || response == null || response.error() != null || response.id() == null || response.model() == null) {
                throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
            }
            try {
                ContractChecks.id(response.id(), "providerResponseId");
                ContractChecks.id(response.model(), "providerModel");
            } catch (IllegalArgumentException ignored) {
                throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
            }
            if (expectedModel != null && !expectedModel.equals(response.model())) {
                throw GenerationException.output("UNEXPECTED_PROVIDER_MODEL");
            }
            if (responseId == null) {
                responseId = response.id();
                model = response.model();
            }
            if (!responseId.equals(response.id()) || !model.equals(response.model())) {
                throw GenerationException.output("PROVIDER_RESPONSE_IDENTITY_CHANGED");
            }
            var signals = new ArrayList<GenerationSignal>(3);
            if (response.choices() == null || response.choices().size() > 1) {
                throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
            }
            for (var choice : response.choices()) {
                if (choice.index() == null || choice.index() != 0) {
                    throw GenerationException.output("INVALID_PROVIDER_RESPONSE");
                }
                var delta = streaming ? choice.delta() : choice.message();
                if (delta != null) {
                    if (delta.role() != null && !delta.role().equals("assistant")) {
                        throw GenerationException.output("UNSUPPORTED_PROVIDER_OUTPUT");
                    }
                    if (delta.reasoningContent() != null && (reasoning != null || !delta.reasoningContent().isEmpty())) {
                        if (call.request().input().options().thinkingEffort() == null || finish != null)
                            throw GenerationException.output("UNSUPPORTED_PROVIDER_OUTPUT");
                        consume(delta.reasoningContent());
                        if (reasoning != null && !reasoningExceeded) {
                            reasoningPresent = true;
                            if ((long) reasoning.length() + delta.reasoningContent().length() > ProviderContinuationMaterial.MAX_BYTES) {
                                reasoningExceeded = true;
                                reasoning.setLength(0);
                            } else {
                                reasoning.append(delta.reasoningContent());
                            }
                        }
                        if (!delta.reasoningContent().isEmpty())
                            signals.add(new GenerationSignal.ThinkingText(delta.reasoningContent()));
                    }
                    if (delta.content() != null) contentPresent = true;
                    if (delta.content() != null && !delta.content().isEmpty()) {
                        if (finish != null) {
                            throw GenerationException.output("OUTPUT_AFTER_FINISH");
                        }
                        consume(delta.content());
                        text.append(delta.content());
                        signals.add(new GenerationSignal.Delta(new GenerationEvent.TextDelta(delta.content())));
                    }
                    if (delta.toolCalls() != null) {
                        if (delta.toolCalls().size() > ContractChecks.MAX_TOOLS)
                            throw GenerationException.output("TOOL_CALL_LIMIT_EXCEEDED");
                        var indices = new HashSet<Integer>();
                        for (int i = 0; i < delta.toolCalls().size(); i++) {
                            var proposal = delta.toolCalls().get(i);
                            if (proposal == null) throw GenerationException.output("INVALID_TOOL_CALL");
                            int index = streaming && proposal.index() != null ? proposal.index() : streaming ? -1 : i;
                            if (!indices.add(index)) throw GenerationException.output("INVALID_TOOL_CALL_INDEX");
                            var signal = acceptProposal(index, proposal);
                            if (signal != null && reasoning == null) signals.add(signal);
                        }
                    }
                }
                if (choice.finishReason() != null) {
                    var reason = switch (choice.finishReason()) {
                        case "stop" -> ModelResult.FinishReason.STOP;
                        case "length" -> ModelResult.FinishReason.LENGTH;
                        case "content_filter" -> ModelResult.FinishReason.CONTENT_FILTER;
                        case "tool_calls" -> ModelResult.FinishReason.TOOL_CALLS;
                        default -> ModelResult.FinishReason.OTHER;
                    };
                    if (finish != null && finish != reason) {
                        throw GenerationException.output("PROVIDER_FINISH_CHANGED");
                    }
                    if (finish == null) {
                        signals.add(new GenerationSignal.Delta(new GenerationEvent.Finished(reason)));
                    }
                    finish = reason;
                }
            }
            if (response.usage() != null) {
                var tokens = response.usage();
                Usage reported;
                try {
                    reported = tokens.input() == null && tokens.output() == null && tokens.total() == null ? Usage.unknown()
                            : new Usage(Usage.Basis.PROVIDER_REPORTED, tokens.input(), tokens.output(), tokens.total());
                } catch (IllegalArgumentException ignored) {
                    throw GenerationException.output("INVALID_PROVIDER_USAGE");
                }
                if (usage.basis() != Usage.Basis.UNKNOWN && !reported.equals(usage)) {
                    throw GenerationException.output("PROVIDER_USAGE_CHANGED");
                }
                if (!reported.equals(usage)) {
                    usage = reported;
                    signals.add(new GenerationSignal.Delta(new GenerationEvent.UsageReported(usage)));
                }
            }
            return signals;
        }

        private void consume(String fragment) {
            long added = fragment.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + added > call.request().options().maxOutputBytes()
                    || characters + fragment.length() > ContractChecks.MAX_TEXT_CHARS)
                throw GenerationException.output("OUTPUT_LIMIT_EXCEEDED");
            bytes += added;
            characters += fragment.length();
        }

        private GenerationSignal acceptProposal(int index, ChatCompletionsWire.ToolProposal delta) {
            if (finish != null) throw GenerationException.output("OUTPUT_AFTER_FINISH");
            if (index < 0 || index >= ContractChecks.MAX_TOOLS)
                throw GenerationException.output("INVALID_TOOL_CALL_INDEX");
            if (!proposals.containsKey(index) && proposals.size() >= call.request().options().maxToolSteps())
                throw GenerationException.output("TOOL_CALL_LIMIT_EXCEEDED");
            if (delta.type() != null && !delta.type().equals("function"))
                throw GenerationException.output("INVALID_TOOL_CALL");
            String id = "".equals(delta.id()) && allowsToolPlaceholders ? null : delta.id();
            var function = delta.function();
            String fragment = function == null || function.arguments() == null ? "" : function.arguments();
            String name = function == null ? null : function.name();
            if (id == null && name == null && fragment.isEmpty()) {
                // 千问偶尔为已确认的工具调用发送空参数帧，仅忽略该已知占位形式。
                var existing = proposals.get(index);
                if (allowsToolPlaceholders && "function".equals(delta.type()) && function != null
                        && "".equals(function.arguments()) && existing != null && existing.id != null && existing.name != null)
                    return null;
                throw GenerationException.output("INVALID_TOOL_CALL");
            }
            var proposal = proposals.computeIfAbsent(index, ignored -> new Proposal());
            if (id != null) {
                if (id.isBlank() || id.length() > 256)
                    throw GenerationException.output("INVALID_TOOL_CALL");
                if (proposal.id != null && !proposal.id.equals(id))
                    throw GenerationException.output("TOOL_CALL_ID_CHANGED");
                if (proposal.id == null) {
                    tools.requireNewId(id);
                    if (!callIds.add(id)) throw GenerationException.output("DUPLICATE_TOOL_CALL_ID");
                    proposal.id = id;
                }
                consume(id);
            }
            if (delta.type() != null) proposal.function = true;
            if (name != null) {
                tools.named(name);
                if (proposal.name != null && !proposal.name.equals(name))
                    throw GenerationException.output("TOOL_CALL_NAME_CHANGED");
                proposal.name = name;
                consume(name);
            }
            consume(fragment);
            proposal.argumentBytes += fragment.getBytes(StandardCharsets.UTF_8).length;
            long limit = proposal.name == null ? ToolExecutionPolicy.MAX_INPUT_BYTES
                    : tools.named(proposal.name).policy().maxInputBytes();
            if (proposal.argumentBytes > limit) throw GenerationException.output("TOOL_ARGUMENT_LIMIT_EXCEEDED");
            proposal.arguments.append(fragment);
            return new GenerationSignal.Delta(new GenerationEvent.ToolCallDelta(index, id, name, fragment));
        }

        private final class Proposal {
            String id;
            String name;
            boolean function;
            long argumentBytes;
            final StringBuilder arguments = new StringBuilder();
        }

        List<GenerationSignal> end() {
            var result = result(true);
            var terminal = new GenerationSignal.Result(result);
            if (reasoning == null || !result.complete()) return List.of(terminal);
            if (reasoningExceeded || !reasoningPresent) return missingContinuation(terminal, reasoningExceeded
                    ? GenerationSignal.ContinuationIssue.LIMIT_EXCEEDED : GenerationSignal.ContinuationIssue.MISSING);
            var originalCalls = proposals.isEmpty() ? null : proposals.values().stream().map(proposal ->
                    new ChatCompletionsWire.ToolProposal(null, proposal.id, "function",
                            new ChatCompletionsWire.Function(proposal.name, proposal.arguments.toString()))).toList();
            var original = new ChatCompletionsWire.Message("assistant", contentPresent ? text.toString() : null, originalCalls, null,
                    reasoning.toString());
            byte[] payload = CONTINUATION_JSON.writeValueAsBytes(original);
            try {
                if (payload.length > ProviderContinuationMaterial.MAX_BYTES)
                    return missingContinuation(terminal, GenerationSignal.ContinuationIssue.LIMIT_EXCEEDED);
                var material = new ProviderContinuationMaterial(CanonicalJson.digest(result.outputs().getFirst()), payload);
                return List.of(new GenerationSignal.ContinuationCaptured(material), terminal);
            } finally {
                Arrays.fill(payload, (byte) 0);
            }
        }

        private List<GenerationSignal> missingContinuation(GenerationSignal.Result terminal, GenerationSignal.ContinuationIssue issue) {
            if (terminal.result().finishReason() == ModelResult.FinishReason.TOOL_CALLS)
                return List.of(issue, terminal);
            return List.of(terminal);
        }

        ModelResult result(boolean terminal) {
            if (terminal && (finish == null || model == null || finish == ModelResult.FinishReason.STOP && text.toString().isBlank())) {
                throw GenerationException.output("INVALID_PROVIDER_COMPLETION");
            }
            var completeCalls = new ArrayList<ToolCall>();
            if (terminal) {
                if (!proposals.isEmpty() && finish != ModelResult.FinishReason.TOOL_CALLS)
                    throw GenerationException.output("INCOMPLETE_TOOL_CALLS");
                if (finish == ModelResult.FinishReason.TOOL_CALLS) {
                    if (proposals.isEmpty()) throw GenerationException.output("INVALID_PROVIDER_COMPLETION");
                    int expected = 0;
                    for (var entry : proposals.entrySet()) {
                        var proposal = entry.getValue();
                        if (entry.getKey() != expected++ || proposal.id == null || proposal.name == null || !proposal.function)
                            throw GenerationException.output("INCOMPLETE_TOOL_CALLS");
                        completeCalls.add(tools.complete(proposal.id, proposal.name, proposal.arguments.toString()));
                    }
                }
            }
            var outputs = text.toString().isBlank() && completeCalls.isEmpty() ? List.<ChatMessage>of() : List.of(new ChatMessage(
                    CanonicalJson.key(call.attempt().attemptId(), "assistant-output"), ChatMessage.Role.ASSISTANT,
                    text.toString().isBlank() ? List.of() : List.of(new ChatMessage.Text(text.toString())), completeCalls, null));
            return new ModelResult(CanonicalJson.key(call.request().context().executionId(), call.attempt().attemptId(), "model-result"),
                    new ModelResult.ModelIdentity(providerId, model, null), outputs,
                    finish == null || !terminal && finish == ModelResult.FinishReason.TOOL_CALLS ? ModelResult.FinishReason.OTHER : finish,
                    terminal && (finish == ModelResult.FinishReason.STOP || finish == ModelResult.FinishReason.TOOL_CALLS), null, usage, List.of());
        }

        GenerationSignal.Failure failure(Throwable error) {
            var mapped = mapError(error, call);
            var root = Exceptions.unwrap(error);
            log.warn("AI provider interaction failed, invocationId={}, traceId={}, attemptId={}, providerId={}, code={}, phase={}, certainty={}, sideEffect={}, outputBytes={}, usageBasis={}, type={}",
                    call.request().context().executionId(), call.request().context().traceId(), call.attempt().attemptId(), providerId,
                    mapped.code(), mapped.phase(), mapped.certainty(), mapped.sideEffect(), bytes, usage.basis(), root.getClass().getName());
            if (!(root instanceof GenerationException || root instanceof TimeoutException || root instanceof CancellationException
                    || root instanceof AccessDeniedException || root instanceof org.springframework.core.io.buffer.DataBufferLimitException)) {
                log.error("AI provider unexpected failure, invocationId={}, traceId={}, attemptId={}, providerId={}, code={}, type={}",
                        call.request().context().executionId(), call.request().context().traceId(), call.attempt().attemptId(), providerId,
                        mapped.code(), root.getClass().getName(), SafeExceptionDiagnostics.forLogging(root));
            }
            return new GenerationSignal.Failure(mapped, usage, model == null || text.toString().isBlank() ? null : result(false));
        }
    }
}
