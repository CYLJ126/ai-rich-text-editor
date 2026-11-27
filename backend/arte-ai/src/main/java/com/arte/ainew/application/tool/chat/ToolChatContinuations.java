package com.arte.ainew.application.tool.chat;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.context.ChatLineageAccess;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.infrastructure.http.GenerationException;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.control.ModelRouteKey;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.ProviderContinuationRef;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.pojo.tool.ToolChatStep;
import com.arte.ainew.pojo.tool.ToolResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.control.AiResourceEntitlementService;
import com.arte.ainew.spi.persistence.ExecutionLookupStore;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.ainew.spi.persistence.ProviderContinuationStore;
import com.arte.ainew.spi.persistence.ToolChatRunStore;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.ArrayList;

/**
 * 校验已提交的模型轮次和既有工具结果，给 Run 检查点与外发边界复用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 17:47 ✾
 */
public final class ToolChatContinuations {
    private final ToolChatRunStore runs;
    private final ExecutionLookupStore executions;
    private final ExecutionResultStore results;
    private final AiResourceEntitlementService entitlements;
    private final ProviderContinuationStore store;
    private final AdmissionAuthorization authorization;
    private final Clock clock;

    public ToolChatContinuations(ToolChatRunStore runs, ExecutionLookupStore executions, ExecutionResultStore results,
                                 AiResourceEntitlementService entitlements, ProviderContinuationStore store,
                                 AdmissionAuthorization authorization, Clock clock) {
        this.runs = runs;
        this.executions = executions;
        this.results = results;
        this.entitlements = entitlements;
        this.store = store;
        this.authorization = authorization;
        this.clock = clock;
    }

    public Mono<ProviderContinuationRef> verifyProposal(ToolChatRunSnapshot run, ToolChatStep.Model model, Invocation child,
                                                        ChatMessage assistant, ExecutionContext current) {
        if (store == null) return Mono.error(rejected("PROVIDER_CONTINUATION_STORAGE_UNAVAILABLE"));
        return ChatLineageAccess.requireTools(model.context().lineage(), current, executions, authorization)
                .then(requireFresh(model.context(), current))
                .then(Mono.defer(() -> entitlements.resolve(run.model().definition(), run.model().capability().definition(), current)))
                .switchIfEmpty(Mono.error(rejected("PROVIDER_CONTINUATION_SCOPE_MISMATCH")))
                .flatMap(value -> {
                    if (!value.binding().equals(run.model()) || child.state() != Invocation.State.SUCCEEDED
                            || child.activeAttemptId() == null || !run.context().executionId().equals(child.request().context().parentExecutionId()))
                        return Mono.error(rejected("PROVIDER_CONTINUATION_SOURCE_UNAVAILABLE"));
                    var ref = ProviderContinuationRef.of(ModelRouteKey.forConnection(value.connection(), run.model().capability().kind()),
                            child.request().context().executionId(), child.activeAttemptId());
                    var refs = new ArrayList<>(model.continuations());
                    refs.add(ref);
                    var digests = new ArrayList<>(model.context().messages().stream().filter(m -> m.role() == ChatMessage.Role.ASSISTANT)
                            .map(CanonicalJson::digest).toList());
                    digests.add(CanonicalJson.digest(assistant));
                    return store.verify(run, value.connection(), refs, digests).thenReturn(ref);
                });
    }

    /**
     * 在审批后的工具 Worker 中复核耐久计划，计划丢失或材料损坏时止于发送前。
     */
    public Mono<Void> requireToolDispatch(ExecutionContext current) {
        var parent = current.parentExecutionId();
        if (parent == null) return Mono.empty();
        var owner = ExecutionOwners.from(current);
        return runs.snapshot(owner, parent).switchIfEmpty(Mono.error(rejected("RUN_CHECKPOINT_UNAVAILABLE")))
                .flatMap(fixed -> {
                    if (fixed.generation().thinkingEffort() == null) return Mono.empty();
                    return runs.find(owner, parent).zipWith(runs.step(owner, parent, current.executionId()))
                            .switchIfEmpty(Mono.error(rejected("RUN_CHECKPOINT_UNAVAILABLE")))
                            .flatMap(pair -> {
                                var run = pair.getT1();
                                var step = pair.getT2();
                                if (!run.checkpoint().children().contains(current.executionId()) || step.roundIndex() != run.checkpoint().roundIndex()
                                        || !(step.input() instanceof ToolChatStep.Tool tool) || tool.modelContinuation() == null
                                        || run.checkpoint().phase() != ToolChatRun.Phase.WAITING_TOOLS
                                        && run.checkpoint().phase() != ToolChatRun.Phase.WAITING_APPROVAL)
                                    return Mono.error(rejected("RUN_CHECKPOINT_UNAVAILABLE"));
                                return runs.cancellationRequested(owner, parent).flatMap(cancelled -> cancelled
                                        ? Mono.error(rejected("RUN_CANCELLED")) : verifyTool(fixed, step, tool, current));
                            });
                });
    }

    private Mono<Void> verifyTool(ToolChatRunSnapshot fixed, ToolChatStep step, ToolChatStep.Tool tool, ExecutionContext current) {
        var reference = tool.modelContinuation();
        var owner = fixed.tools().owner();
        String id = reference.invocationId();
        return runs.step(owner, step.runId(), id).zipWith(executions.find(owner, id))
                .switchIfEmpty(Mono.error(rejected("PROVIDER_CONTINUATION_SOURCE_UNAVAILABLE"))).flatMap(pair -> {
                    var modelStep = pair.getT1();
                    var child = pair.getT2();
                    if (!(modelStep.input() instanceof ToolChatStep.Model model) || modelStep.roundIndex() != step.roundIndex()
                            || child.state() != Invocation.State.SUCCEEDED || child.result() == null || child.result().partial()
                            || !reference.attemptId().equals(child.activeAttemptId()))
                        return Mono.error(rejected("PROVIDER_CONTINUATION_SOURCE_UNAVAILABLE"));
                    return results.find(owner, id, child.result())
                            .switchIfEmpty(Mono.error(rejected("PROVIDER_CONTINUATION_SOURCE_UNAVAILABLE"))).flatMap(result -> {
                                if (!(result instanceof InvocationResult.Generation generation) || generation.value().outputs().size() != 1
                                        || !generation.value().outputs().getFirst().toolCalls().contains(tool.call()))
                                    return Mono.error(rejected("PROVIDER_CONTINUATION_MISMATCH"));
                                return verifyProposal(fixed, model, child, generation.value().outputs().getFirst(), current)
                                        .flatMap(found -> found.equals(reference) ? Mono.empty() : Mono.error(rejected("PROVIDER_CONTINUATION_MISMATCH")));
                            });
                });
    }

    /**
     * 检查所有实际编入下一次模型请求的旧工具结果，包含更早轮次。
     */
    public Mono<Void> requireFresh(ContextSnapshot snapshot, ExecutionContext current) {
        if (snapshot.lineage() == null) return Mono.empty();
        return Flux.fromIterable(snapshot.lineage().tools()).concatMap(evidence -> results.find(ExecutionOwners.from(current), evidence.invocationId(), evidence.result())
                .switchIfEmpty(Mono.error(rejected("TOOL_RESULT_NOT_AVAILABLE"))).doOnNext(value -> {
                    if (!(value instanceof InvocationResult.Tool tool) || tool.value().outcome() != ToolResult.Outcome.SUCCEEDED)
                        throw rejected("TOOL_RESULT_NOT_AVAILABLE");
                    requireFresh(tool.value());
                })).then();
    }

    void requireFresh(ToolResult result) {
        if (result.reuseUntil() != null && !clock.instant().isBefore(result.reuseUntil()))
            throw rejected("TOOL_RESULT_EXPIRED");
    }

    private static GenerationException rejected(String code) {
        return GenerationException.beforeSend(code);
    }
}
