package com.arte.app.platform.ai;

import com.arte.ainew.application.execution.LocalDispatchNotifier;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.pojo.execution.ExecutionCommands.CompleteBeforeAttempt;
import com.arte.ainew.pojo.execution.ExecutionCommands.Version;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolApprovalCommand;
import com.arte.ainew.pojo.tool.ToolApprovalReceipt;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolApprovalDecisionStore;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.ExecutionFact;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.Rejected;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Objects;
import java.util.function.BiFunction;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.IDEMPOTENCY_CONFLICT;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.OWNER_MISMATCH;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.VERSION_CONFLICT;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 原子保存工具审批决定、待办、调用状态和派发，按原顺序锁定调用及审批。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:29 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolApprovalDecisionStore implements ToolApprovalDecisionStore {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcToolApprovalDecisionStore.class);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcToolApprovalReadStore approvals;
    private final R2dbcToolDispatchPreparation snapshots;
    private final R2dbcToolBindingCurrentReader bindings;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcExecutionCompletionStore completions;
    private final LocalDispatchNotifier dispatch;

    public R2dbcToolApprovalDecisionStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                          R2dbcBudgetSettlementService executions, R2dbcToolApprovalReadStore approvals,
                                          R2dbcToolDispatchPreparation snapshots, R2dbcToolBindingCurrentReader bindings,
                                          R2dbcExecutionOutboxStore outbox, R2dbcExecutionCompletionStore completions, LocalDispatchNotifier dispatch) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.executions = executions;
        this.approvals = approvals;
        this.snapshots = snapshots;
        this.bindings = bindings;
        this.outbox = outbox;
        this.completions = completions;
        this.dispatch = dispatch;
    }

    @Override
    public Mono<StoreOutcome<ToolApprovalReceipt>> decide(ToolApprovalCommand command, ExecutionOwner actor,
                                                           BiFunction<ToolApproval, ToolExecutionSnapshot, Mono<Void>> authorization) {
        Objects.requireNonNull(authorization, "authorization");
        String id = key(command.invocationId());
        return transactions.required(() -> executions.lockInvocation(command.owner(), command.invocationId())
                .onErrorMap(Rejected.class, error -> error.code == OWNER_MISMATCH ? rejected(NOT_FOUND) : error)
                .flatMap(fact -> approvals.byKey(id, true).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                        .flatMap(approval -> {
                            require(approval.owner().equals(command.owner()) && approval.approvalId().equals(command.approvalId()), NOT_FOUND);
                            requireActor(approval, actor);
                            return snapshots.frozenSnapshot(approval.owner(), fact.invocation()).flatMap(snapshot -> {
                                require(approval.subjectDigest().equals(ToolApproval.digest(snapshot, approval.plan())), INVALID_STATE);
                                approval.plan().requireMatches(snapshot);
                                return authorization.apply(approval, snapshot)
                                        .then(decideLocked(command, actor, fact, approval, snapshot));
                            });
                        }))).onErrorResume(Rejected.class, error -> Mono.just(StoreOutcome.rejected(error.code)));
    }

    private Mono<StoreOutcome<ToolApprovalReceipt>> decideLocked(ToolApprovalCommand command, ExecutionOwner actor, ExecutionFact fact,
                                                                  ToolApproval approval, ToolExecutionSnapshot snapshot) {
        String id = key(command.invocationId()), operation = key("tool-approval-decision", command.commandKey());
        String digest = CanonicalJson.digest(CanonicalJson.fields("command", command, "actor", actor));
        return database.sql("""
                        SELECT digest, result_snapshot FROM arte_ai_operation
                        WHERE invocation_key = :id AND operation_key = :operation FOR UPDATE
                        """).bind("id", id).bind("operation", operation).map((row, metadata) -> {
                    require(digest.equals(row.get("digest", String.class)), IDEMPOTENCY_CONFLICT);
                    return StoreOutcome.replayed(codec.decode(row.get("result_snapshot", String.class), ToolApprovalReceipt.class));
                }).one().switchIfEmpty(Mono.defer(() -> {
                    var invocation = fact.invocation();
                    require(command.subjectDigest().equals(approval.subjectDigest()), IDEMPOTENCY_CONFLICT);
                    require(command.expectedVersion() == approval.version(), VERSION_CONFLICT);
                    require(approval.state() == ToolApproval.State.PENDING && invocation.state() == Invocation.State.WAITING_APPROVAL
                            && invocation.activeAttemptId() == null, INVALID_STATE);
                    return executions.databaseTime().flatMap(now -> applyDecision(command, actor, fact, approval, snapshot, now))
                            .flatMap(receipt -> writeOne(database.sql("""
                                            INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count, result_snapshot)
                                            VALUES (:id, :operation, :digest, 0, 0, :receipt)
                                            """).bind("id", id).bind("operation", operation).bind("digest", digest).bind("receipt", codec.encode(receipt)))
                                    .thenReturn(StoreOutcome.applied(receipt)));
                }));
    }

    private Mono<ToolApprovalReceipt> applyDecision(ToolApprovalCommand command, ExecutionOwner actor, ExecutionFact fact,
                                                      ToolApproval approval, ToolExecutionSnapshot snapshot, Instant now) {
        require(now.isBefore(approval.plan().expiresAt())
                && !now.plus(approval.plan().executionMargin()).isAfter(fact.invocation().request().options().deadline()), INVALID_STATE);
        boolean approve = command.decision() == ToolApprovalCommand.Decision.APPROVE;
        var decided = approval.decided(approve ? ToolApproval.State.APPROVED : ToolApproval.State.REJECTED, actor.subjectId(), now);
        Mono<Void> governance = approve ? bindings.fixedInCurrentTransaction(approval.owner(), snapshot.binding().definition())
                .doOnNext(fixed -> require(fixed.successful() && fixed.value().equals(snapshot.binding()), INVALID_STATE)).then() : Mono.empty();
        return governance.then(save(decided, approval.version())).then(approve ? queue(fact, snapshot) : reject(fact, approval.owner()))
                .flatMap(invocation -> executions.databaseTime().doOnNext(time -> require(time.isBefore(approval.plan().expiresAt()), INVALID_STATE))
                        .thenReturn(new ToolApprovalReceipt(decided, invocation)));
    }

    private Mono<Void> save(ToolApproval approval, long expected) {
        String id = key(approval.invocationId()), payload = CanonicalJson.normalize(codec.encode(approval));
        return database.sql("""
                        UPDATE arte_ai_tool_approval SET state = :state, version_no = :version, payload_digest = :digest, snapshot = :snapshot
                        WHERE invocation_key = :id AND version_no = :expected AND state = 'PENDING'
                        """).bind("state", approval.state().name()).bind("version", approval.version())
                .bind("digest", CanonicalJson.sha256(payload)).bind("snapshot", payload).bind("id", id).bind("expected", expected)
                .fetch().rowsUpdated().doOnNext(updated -> require(updated == 1, VERSION_CONFLICT))
                .then(database.sql("UPDATE arte_ai_tool_approval_audience SET pending = 0 WHERE invocation_key = :id AND pending = 1")
                        .bind("id", id).then());
    }

    private Mono<Invocation> queue(ExecutionFact fact, ToolExecutionSnapshot snapshot) {
        return Mono.defer(() -> {
            var waiting = fact.invocation();
            var tool = snapshot.binding().tool().tool();
            var plan = outbox.toolDispatchPlan(tool.providerId(), tool.defaultPolicy().timeout());
            return outbox.reserveToolQueue(waiting, plan).then(executions.databaseTime()).flatMap(now -> {
                require(now.isBefore(waiting.request().options().deadline()), INVALID_STATE);
                var queued = new Invocation(waiting.request(), waiting.requestDigest(), waiting.conversation(), waiting.contextSnapshotId(),
                        waiting.replacesInvocationId(), Invocation.State.QUEUED, Math.incrementExact(waiting.version()),
                        null, null, null, waiting.acceptedAt(), now);
                return executions.saveInvocation(queued, fact.nextFence())
                        .then(executions.appendEvent(snapshot.binding().owner(), fact, null, new ExecutionPayload.Status(queued.state()), "status", Mono.just(now)))
                        .then(outbox.insertToolDispatch(queued, plan, now)).then(notifyDispatch()).thenReturn(queued);
            });
        });
    }

    private Mono<Invocation> reject(ExecutionFact fact, ExecutionOwner owner) {
        var error = new ExecutionError("TOOL_APPROVAL_REJECTED", ExecutionError.Phase.INVOCATION, false,
                ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, fact.invocation().request().context().traceId());
        var terminal = new ExecutionPayload.Terminal(Invocation.State.FAILED, null, error);
        return completions.commitCompletion(new CompleteBeforeAttempt(new Version(owner, fact.executionId(), fact.invocation().version()),
                        "tool-approval-completion", terminal))
                .flatMap(result -> result.successful() ? Mono.just(result.value()) : Mono.error(rejected(result.code())));
    }

    private Mono<Void> notifyDispatch() {
        return TransactionSynchronizationManager.forCurrentTransaction().doOnNext(manager -> manager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public Mono<Void> afterCommit() {
                return Mono.<Void>fromRunnable(dispatch::committed).onErrorResume(error -> {
                    LOG.warn("Approved tool dispatch wakeup failed, errorType={}", error.getClass().getName());
                    return Mono.empty();
                });
            }
        })).then();
    }

    private static void requireActor(ToolApproval approval, ExecutionOwner actor) {
        if (!approval.owner().tenantId().equals(actor.tenantId()) || !approval.owner().workspaceId().equals(actor.workspaceId()))
            throw new AccessDeniedException("Approval scope denied");
        boolean requester = approval.owner().subjectId().equals(actor.subjectId());
        boolean allowed = approval.plan().mode() == ToolExecutionPolicy.ApprovalMode.REQUESTER_CONFIRMATION
                ? requester : !requester && approval.plan().approverSubjectIds().contains(actor.subjectId());
        if (!allowed) throw new AccessDeniedException("Approval actor denied");
    }
}
