package com.arte.ai.application.entry;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.entry.ChatResultEvidenceService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.context.ChatLineageAccess;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.context.ChatLineage;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationResult;
import com.arte.ai.pojo.execution.ResultRef;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.pojo.tool.ToolChatRun;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ai.spi.conversation.ConversationContentVisibility;
import com.arte.ai.spi.persistence.*;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 默认的对话结果证据服务
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 20:12 ✾
 */
public final class DefaultChatResultEvidenceService implements ChatResultEvidenceService {

    public interface TransactionalExecutionReads extends ExecutionLookupStore {
        Invocation findInCurrentTransaction(ExecutionOwner owner, String invocationId);

        boolean containsCandidateInCurrentTransaction(ExecutionOwner owner, String conversationId,
                                                      String turnId, AnswerCandidate candidate);
    }

    public interface TransactionalPayloadReads extends ContextSnapshotReader, ExecutionResultStore {
        ContextSnapshot findInCurrentTransaction(ExecutionOwner owner, String snapshotId);

        InvocationResult resultInCurrentTransaction(ExecutionOwner owner, String invocationId, ResultRef reference);
    }

    private final ConversationService conversations;
    private final AdmissionAuthorization authorization;
    private final TransactionalExecutionReads executions;
    private final TransactionalPayloadReads payloads;
    private ExecutionLookupStore lookups;
    private ContextSnapshotReader snapshots;
    private ExecutionResultStore results;
    private ConversationStateStore conversationStates;
    private final ToolChatRunStore runs;
    private final ConversationContentVisibility visibility;

    public DefaultChatResultEvidenceService(ConversationService conversations, AdmissionAuthorization authorization,
                                            TransactionalExecutionReads executions, TransactionalPayloadReads payloads,
                                            ToolChatRunStore runs) {
        this(conversations, authorization, executions, payloads, runs, null);
    }

    public DefaultChatResultEvidenceService(ConversationService conversations, AdmissionAuthorization authorization,
                                            TransactionalExecutionReads executions, TransactionalPayloadReads payloads,
                                            ToolChatRunStore runs, ConversationContentVisibility visibility) {
        this.conversations = conversations;
        this.authorization = authorization;
        this.executions = executions;
        this.payloads = payloads;
        this.lookups = executions;
        this.snapshots = payloads;
        this.results = payloads;
        this.runs = runs;
        this.visibility = visibility;
    }

    public DefaultChatResultEvidenceService executionReads(ExecutionLookupStore lookups, ContextSnapshotReader snapshots, ExecutionResultStore results) {
        this.lookups = java.util.Objects.requireNonNull(lookups);
        this.snapshots = java.util.Objects.requireNonNull(snapshots);
        this.results = java.util.Objects.requireNonNull(results);
        return this;
    }

    public DefaultChatResultEvidenceService conversationStates(ConversationStateStore states) {
        this.conversationStates = java.util.Objects.requireNonNull(states);
        return this;
    }

    @Override
    public Mono<Evidence> find(Query query, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(current ->
                conversations.find(query.conversationId(), current)
                        .then(conversations.turn(query.conversationId(), query.turnId(), current))
                        .filter(turn -> turn.candidates().contains(query.candidate()))
                        .switchIfEmpty(Mono.error(unavailable())).flatMap(turn -> {
                            var owner = ExecutionOwners.from(current);
                            return switch (query.candidate().kind()) {
                                case INVOCATION -> invocation(query, owner, current);
                                case TOOL_CHAT_RUN -> run(query, owner, current);
                            };
                        }));
    }

    @Override
    public Mono<ResultRef> pinHistoryResult(Query query, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(current -> {
                    var owner = ExecutionOwners.from(current);
                    String id = query.candidate().executionId();
                    if (query.candidate().kind() == AnswerCandidate.Kind.TOOL_CHAT_RUN) {
                        return run(query, owner, current).map(Evidence::result);
                    }
                    return lookups.find(owner, id).filter(value -> value.result() != null && value.conversation() != null
                                    && query.conversationId().equals(value.conversation().conversationId())
                                    && query.turnId().equals(value.conversation().turnId()))
                            .flatMap(value -> visible(value, owner).then(authorization.readInvocation(value, current)).thenReturn(value.result()));
                }).onErrorResume(org.springframework.security.access.AccessDeniedException.class, denied -> Mono.empty())
                .onErrorResume(AdmissionException.class, missing -> missing.getResultCode() == ResultCodeEnum.AI_RESULT_NOT_AVAILABLE
                        ? Mono.empty() : Mono.error(missing));
    }

    private Mono<Evidence> invocation(Query query, ExecutionOwner owner, ExecutionContext context) {
        return lookups.find(owner, query.candidate().executionId()).filter(value -> matches(value, query))
                .switchIfEmpty(Mono.error(unavailable())).flatMap(value -> visible(value, owner)
                        .then(authorization.readInvocation(value, context))
                        .then(snapshots.findSnapshot(owner, value.contextSnapshotId()))
                        .switchIfEmpty(Mono.error(unavailable())).flatMap(snapshot -> {
                            TextInputs.requireActualSnapshot(value, snapshot);
                            return ChatLineageAccess.requireTools(snapshot.lineage(), context, lookups, authorization)
                                    .then(results.find(owner, query.candidate().executionId(), value.result()))
                                    .switchIfEmpty(Mono.error(unavailable()))
                                    .flatMap(result -> visible(value, owner).then(authorization.readInvocation(value, context))
                                            .thenReturn(evidence(query, value, snapshot, result)));
                        }));
    }

    private Mono<Void> visible(Invocation value, ExecutionOwner owner) {
        if (visibility == null) return Mono.empty();
        String id = value.request().context().executionId();
        return visibility.readableInvocations(owner, java.util.Map.of(id, value)).filter(ids -> ids.contains(id))
                .switchIfEmpty(Mono.error(unavailable())).then();
    }

    private Mono<Evidence> run(Query query, ExecutionOwner owner, ExecutionContext context) {
        if (runs == null) return Mono.error(unavailable());
        String id = query.candidate().executionId();
        return runs.link(owner, id).filter(link -> query.conversationId().equals(link.conversationId())
                        && query.turnId().equals(link.turnId()) && link.finalInvocationId() != null)
                .zipWith(runs.find(owner, id).filter(run -> run.state() == ToolChatRun.State.SUCCEEDED && run.result() != null && !run.result().partial()))
                .zipWith(runs.snapshot(owner, id)).switchIfEmpty(Mono.error(unavailable())).flatMap(records -> {
                    var link = records.getT1().getT1();
                    var run = records.getT1().getT2();
                    var snapshot = records.getT2().initialContext();
                    return lookups.find(owner, link.finalInvocationId()).filter(finalCall -> id.equals(finalCall.request().context().parentExecutionId())
                                    && finalCall.state() == Invocation.State.SUCCEEDED && run.result().equals(finalCall.result()))
                            .switchIfEmpty(Mono.error(unavailable()))
                            .flatMap(finalCall -> authorization.readInvocation(finalCall, context))
                            .flatMap(finalCall -> ChatLineageAccess.requireTools(snapshot.lineage(), context, lookups, authorization)
                                    .then(ChatLineageAccess.run(id, snapshot.lineage(), snapshot.sources(), context, runs, lookups, results, authorization)))
                            .flatMap(lineage -> authorization.resourceContexts().authorize(lineage.sources(), Purpose.REPLAY, context)
                                    .then(results.find(owner, link.finalInvocationId(), run.result()))
                                    .switchIfEmpty(Mono.error(unavailable()))
                                    .map(result -> new Evidence(query, run.result(), run.version(), text(result), lineage.sources(),
                                            snapshot.truncations(), lineage.lineage(), Adoption.TOOL_RESTRICTED, snapshot.assistant(),
                                            records.getT2().tools().entries().stream().map(entry -> entry.binding().definition()).toList(),
                                            snapshot.historySources().isEmpty() ? null : snapshot.historySources())));
                });
    }

    @Override
    public void requireForAdoption(Evidence expected, ExecutionContext current) {
        if (executions == null || payloads == null) throw unavailable();
        authorization.requireInCurrentTransaction(current, AdmissionAuthorization.READ);
        authorization.requireInCurrentTransaction(current, AdmissionAuthorization.CONVERSATION);
        var query = expected.query();
        if (query.candidate().kind() != AnswerCandidate.Kind.INVOCATION || expected.adoption() != Adoption.ELIGIBLE)
            throw unavailable();
        var owner = ExecutionOwners.from(current);
        var value = executions.findInCurrentTransaction(owner, query.candidate().executionId());
        if (value == null || !matches(value, query) || !expected.result().equals(value.result())
                || !executions.containsCandidateInCurrentTransaction(owner, query.conversationId(), query.turnId(), query.candidate())) {
            throw unavailable();
        }
        var snapshot = payloads.findInCurrentTransaction(owner, value.contextSnapshotId());
        var result = payloads.resultInCurrentTransaction(owner, query.candidate().executionId(), value.result());
        if (snapshot == null || result == null) throw unavailable();
        requireSameEvidence(expected, value, snapshot, result);
        authorization.resourceContexts().requireInCurrentTransaction(expected.sources().stream().map(source -> source.resource()).toList(),
                Purpose.REPLAY, current);
    }

    @Override
    public Mono<Void> requireForReactiveAdoption(Evidence expected, ExecutionContext current) {
        return Mono.defer(() -> {
            var query = expected.query();
            if (conversationStates == null || query.candidate().kind() != AnswerCandidate.Kind.INVOCATION || expected.adoption() != Adoption.ELIGIBLE) {
                return Mono.error(unavailable());
            }
            var owner = ExecutionOwners.from(current);
            String id = query.candidate().executionId();
            return authorization.requireInReactiveTransaction(current, AdmissionAuthorization.READ)
                    .then(authorization.requireInReactiveTransaction(current, AdmissionAuthorization.CONVERSATION))
                    .then(Mono.defer(() -> conversationStates.lockActiveTurn(owner, query.conversationId(), query.turnId())))
                    .filter(turn -> turn.candidates().contains(query.candidate())).switchIfEmpty(Mono.error(unavailable()))
                    .then(Mono.defer(() -> lookups.lockInvocation(owner, id)))
                    .filter(value -> matches(value, query) && expected.result().equals(value.result())).switchIfEmpty(Mono.error(unavailable()))
                    .flatMap(value -> snapshots.findSnapshot(owner, value.contextSnapshotId()).switchIfEmpty(Mono.error(unavailable()))
                            .flatMap(snapshot -> results.find(owner, id, value.result()).switchIfEmpty(Mono.error(unavailable()))
                                    .doOnNext(result -> requireSameEvidence(expected, value, snapshot, result))))
                    .then(Mono.defer(() -> authorization.resourceContexts().requireInReactiveTransaction(
                            expected.sources().stream().map(source -> source.resource()).toList(), Purpose.REPLAY, current)));
        });
    }

    private static void requireSameEvidence(Evidence expected, Invocation value, ContextSnapshot snapshot, InvocationResult result) {
        TextInputs.requireActualSnapshot(value, snapshot);
        var actual = evidence(expected.query(), value, snapshot, result);
        if (!expected.equals(actual) && !expected.equals(new Evidence(actual.query(), actual.result(), actual.executionVersion(),
                actual.text(), actual.sources(), actual.truncations(), actual.lineage(), actual.adoption()))) throw unavailable();
    }

    private static Evidence evidence(Query query, Invocation value, ContextSnapshot snapshot, InvocationResult result) {
        ChatLineage lineage = snapshot.lineage();
        boolean vision = value.request().input() instanceof com.arte.ai.pojo.generation.GenerationRequest generation
                && generation.vision() != null;
        if (vision && lineage != null) {
            com.arte.ai.pojo.generation.GenerationRequest generation = (com.arte.ai.pojo.generation.GenerationRequest) value.request().input();
            lineage = new ChatLineage(lineage.candidates(), lineage.excluded(), lineage.unknown(), lineage.tools(),
                    lineage.truncated(), lineage.rewriteSource(), lineage.toolRestricted(), generation.vision().dependencies());
        }
        Adoption adoption = vision || lineage == null || lineage.unknown() ? Adoption.INCOMPLETE_LINEAGE
                : lineage.toolRestricted() ? Adoption.TOOL_RESTRICTED
                : (!snapshot.truncations().isEmpty() || lineage.truncated()) ? Adoption.TRUNCATED : Adoption.ELIGIBLE;
        return new Evidence(query, value.result(), value.version(), text(result), snapshot.sources(), snapshot.truncations(), lineage,
                adoption, snapshot.assistant(), List.of(), snapshot.historySources().isEmpty() ? null : snapshot.historySources());
    }

    private static boolean matches(Invocation value, Query query) {
        return value.conversation() != null && query.candidate().executionId().equals(value.request().context().executionId())
                && query.conversationId().equals(value.conversation().conversationId()) && query.turnId().equals(value.conversation().turnId())
                && value.state() == Invocation.State.SUCCEEDED && value.result() != null && !value.result().partial()
                && value.request().input() instanceof GenerationRequest generation && generation.action() == null;
    }

    private static String text(InvocationResult result) {
        if (!(result instanceof InvocationResult.Generation generation) || !generation.value().complete()
                || generation.value().finishReason() != ModelResult.FinishReason.STOP || generation.value().structuredOutput() != null
                || generation.value().outputs().stream().anyMatch(message -> message.role() != ChatMessage.Role.ASSISTANT
                || !message.toolCalls().isEmpty() || message.toolCallId() != null
                || message.content().stream().anyMatch(part -> !(part instanceof ChatMessage.Text)))) {
            throw unavailable();
        }
        String text = generation.value().outputs().stream().flatMap(message -> message.content().stream())
                .map(part -> ((ChatMessage.Text) part).text()).collect(Collectors.joining("\n"));
        if (text.isBlank()) throw unavailable();
        return text;
    }

    private static AdmissionException unavailable() {
        return new AdmissionException(ResultCodeEnum.AI_RESULT_NOT_AVAILABLE);
    }
}
