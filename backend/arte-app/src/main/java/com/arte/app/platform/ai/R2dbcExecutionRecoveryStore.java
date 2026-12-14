package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.ExecutionRecoveryStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;

/**
 * 在原执行锁下停止已过期的 Attempt，原子落库终态、队列结束标记和耐久事件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 19:08 ✾
 */
@Component
@Primary
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class R2dbcExecutionRecoveryStore implements ExecutionRecoveryStore {
    private static final String CANCEL_REQUEST_KEY = key("control-cancel-requested", "v1");
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionOutboxStore outbox;
    private final ExecutionRecordCodec codec;
    private final ObjectProvider<R2dbcToolOutcomeRegistration> reviews;

    public R2dbcExecutionRecoveryStore(DatabaseClient database, PublicTransactionRunner transactions,
                                      R2dbcBudgetSettlementService executions, R2dbcExecutionOutboxStore outbox,
                                      ExecutionRecordCodec codec, ObjectProvider<R2dbcToolOutcomeRegistration> reviews) {
        this.database = database;
        this.transactions = transactions;
        this.executions = executions;
        this.outbox = outbox;
        this.codec = codec;
        this.reviews = reviews;
    }

    @Override
    public Mono<StoreOutcome<Invocation>> stopExpired(ExecutionCommands.Version target) {
        return recover(target, null);
    }

    @Override
    public Mono<StoreOutcome<Invocation>> stopExpiredOrDefer(ExecutionCommands.Version target, OutboxMessage claim) {
        if (claim.workClass() != OutboxMessage.WorkClass.GENERATION || claim.kind() != OutboxMessage.Kind.DISPATCH) {
            return stopExpired(target);
        }
        if (!target.invocationId().equals(claim.invocationId()) || !target.owner().equals(claim.owner())) {
            return Mono.just(StoreOutcome.rejected(OWNER_MISMATCH));
        }
        return recover(target, claim);
    }

    private Mono<StoreOutcome<Invocation>> recover(ExecutionCommands.Version target, OutboxMessage claim) {
        return transactions.required(() -> executions.lockInvocation(target.owner(), target.invocationId())
                        .flatMap(fact -> stopExpired(target, fact, claim)))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<Invocation>> stopExpired(ExecutionCommands.Version target, R2dbcBudgetSettlementService.ExecutionFact fact,
                                                       OutboxMessage claim) {
        var invocation = fact.invocation();
        require(invocation.version() == target.expectedVersion(), VERSION_CONFLICT);
        require(invocation.request().kind() != CapabilityDescriptor.Kind.MEDIA, INVALID_STATE);
        require(!invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
        return executions.lockAttempt(invocation.activeAttemptId())
                .filter(attempt -> fact.executionId().equals(attempt.invocationId()) && invocation.activeAttemptId().equals(attempt.attemptId()))
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(attempt -> executions.databaseTime().flatMap(now -> {
                    if (attempt.leaseExpiresAt().isAfter(now)) {
                        require(claim != null && invocation.request().kind() == CapabilityDescriptor.Kind.GENERATION
                                && invocation.state() == Invocation.State.RUNNING && R2dbcExecutionAttemptStore.running(attempt)
                                && attempt.dispatch() == Attempt.Dispatch.NOT_STARTED, LEASE_LOST);
                        return outbox.deferUntil(claim, attempt.leaseExpiresAt()).flatMap(result -> result.successful()
                                ? Mono.empty() : Mono.just(StoreOutcome.rejected(result.code())));
                    }
                    boolean uncertain = attempt.dispatch() != Attempt.Dispatch.NOT_STARTED;
                    var cancellation = database.sql("""
                                    SELECT operation_key FROM arte_ai_operation
                                    WHERE invocation_key = :id AND operation_key = :cancel FOR UPDATE
                                    """).bind("id", key(fact.executionId())).bind("cancel", CANCEL_REQUEST_KEY)
                            .mapValue(String.class).one().hasElement();
                    var currentClaim = claim == null ? Mono.<Void>empty()
                            : outbox.validateClaim(claim).doOnNext(result -> require(result.successful(), result.code())).then();
                    return currentClaim.then(requireNoStoredResult(target.owner(), invocation, attempt, uncertain))
                            .then(cancellation).flatMap(cancelled -> persist(target.owner(), fact, attempt, now, uncertain, cancelled));
                }));
    }

    private Mono<Void> requireNoStoredResult(ExecutionOwner owner, Invocation invocation, Attempt attempt, boolean uncertain) {
        if (!uncertain || invocation.request().kind() != CapabilityDescriptor.Kind.TOOL) return Mono.empty();
        String result = key(key(owner.tenantId(), owner.workspaceId(), owner.subjectId()), attempt.invocationId(), attempt.attemptId(), "tool-result");
        // 保存工具结果也锁定同一个 Invocation，恢复和结果提交只允许一个状态转换获胜。
        return database.sql("SELECT id_key FROM arte_ai_result WHERE id_key = :id FOR UPDATE").bind("id", result).mapValue(String.class)
                .one().hasElement().doOnNext(found -> require(!found, VERSION_CONFLICT)).then();
    }

    private Mono<StoreOutcome<Invocation>> persist(ExecutionOwner owner, R2dbcBudgetSettlementService.ExecutionFact fact,
                                                    Attempt attempt, Instant now, boolean uncertain, boolean cancelled) {
        var invocation = fact.invocation();
        var error = new ExecutionError(cancelled ? "INVOCATION_CANCELLED" : "WORKER_LEASE_EXPIRED", ExecutionError.Phase.DISPATCH, false,
                uncertain ? ExecutionError.SideEffect.POSSIBLE : ExecutionError.SideEffect.NONE,
                uncertain ? ExecutionError.Certainty.UNKNOWN : ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
        var state = uncertain ? Invocation.State.UNKNOWN : cancelled ? Invocation.State.CANCELLED : Invocation.State.INTERRUPTED;
        var completed = new Invocation(invocation.request(), invocation.requestDigest(), invocation.conversation(), invocation.contextSnapshotId(),
                invocation.replacesInvocationId(), state, Math.incrementExact(invocation.version()), attempt.attemptId(), null, error,
                invocation.acceptedAt(), now);
        long fence = Math.incrementExact(fact.nextFence());
        var stopped = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                fence, attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()), Attempt.State.valueOf(state.name()),
                attempt.dispatch(), attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(), error, attempt.createdAt(), now);
        return executions.saveAttempt(stopped).then(executions.saveInvocation(completed, fence))
                .then(outbox.updateQueue(fact.executionId(), true))
                .then(R2dbcToolOutcomeRegistration.registerIfUnknownTool(reviews, completed, stopped))
                .then(executions.appendEvent(owner, fact, attempt.attemptId(), new ExecutionPayload.Terminal(state, null, error),
                        "terminal", Mono.just(now)))
                .then(executions.releaseUnblockedConversation(completed)).thenReturn(StoreOutcome.applied(completed));
    }
}
