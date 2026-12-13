package com.arte.app.platform.ai;

import com.arte.ai.application.execution.ExecutionCancellationMonitor;
import com.arte.ai.application.execution.ExecutionEventBroadcast;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.InvocationControlStore;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.*;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 使用同源 R2DBC 事务持久化控制回执、取消标记、未外发终态及执行事件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:23 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcInvocationControlStore implements InvocationControlStore {
    private static final String CANCEL = key("control-cancel-requested", "v1");

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcExecutionCompletionStore completions;
    private final ExecutionCancellationMonitor cancellationMonitor;
    private final ExecutionEventBroadcast broadcast;

    public R2dbcInvocationControlStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                        R2dbcBudgetSettlementService executions, R2dbcExecutionOutboxStore outbox,
                                        R2dbcExecutionCompletionStore completions) {
        this(database, transactions, codec, executions, outbox, completions, null, null);
    }

    @Autowired
    public R2dbcInvocationControlStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                        R2dbcBudgetSettlementService executions, R2dbcExecutionOutboxStore outbox,
                                        R2dbcExecutionCompletionStore completions, ExecutionCancellationMonitor cancellationMonitor,
                                        ExecutionEventBroadcast broadcast) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.executions = executions;
        this.outbox = outbox;
        this.completions = completions;
        this.cancellationMonitor = cancellationMonitor;
        this.broadcast = broadcast;
    }

    @Override
    public Mono<StoreOutcome<ControlReceipt>> requestControl(ExecutionOwner owner, ExecutionControlRequest request,
                                                           Supplier<Mono<Void>> authorization) {
        Objects.requireNonNull(authorization, "authorization");
        return transactions.required(() -> executions.lockInvocation(owner, request.invocationId()).flatMap(fact ->
                        Mono.defer(authorization).then(control(owner, fact, request))))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, error ->
                        Mono.just(StoreOutcome.rejected(error.code == OWNER_MISMATCH ? NOT_FOUND : error.code)));
    }

    private Mono<StoreOutcome<ControlReceipt>> control(ExecutionOwner owner, ExecutionFact fact, ExecutionControlRequest request) {
        String operation = key("control", request.command().name(), request.commandKey());
        String invocationKey = key(fact.executionId());
        String digest = key(key(owner.tenantId(), owner.workspaceId(), owner.subjectId()), fact.executionId(), request.command().name());
        return database.sql("""
                        SELECT digest, result_snapshot FROM arte_ai_operation
                        WHERE invocation_key = :id AND operation_key = :operation FOR UPDATE
                        """).bind("id", invocationKey).bind("operation", operation).map((row, metadata) -> {
                    require(digest.equals(row.get("digest", String.class)), IDEMPOTENCY_CONFLICT);
                    return StoreOutcome.replayed(codec.decode(row.get("result_snapshot", String.class), ControlReceipt.class));
                }).one().switchIfEmpty(Mono.defer(() -> executions.databaseTime().flatMap(now -> {
                    var invocation = fact.invocation();
                    var outcome = request.command() != ControlReceipt.Command.CANCEL ? ControlReceipt.Outcome.UNSUPPORTED
                            : invocation.state().terminal() ? ControlReceipt.Outcome.ALREADY_TERMINAL : ControlReceipt.Outcome.ACCEPTED;
                    var receipt = new ControlReceipt(request.commandId(), fact.executionId(), request.command(), outcome, now);
                    return executions.appendEvent(owner, fact, invocation.activeAttemptId(), new ExecutionPayload.Control(receipt), "control", Mono.just(now))
                            .then(writeReceipt(fact, invocationKey, operation, digest, receipt))
                            .then(outcome == ControlReceipt.Outcome.ACCEPTED ? cancel(owner, fact, invocationKey, digest, receipt) : Mono.empty())
                            .thenReturn(StoreOutcome.applied(receipt));
                })));
    }

    private Mono<Void> cancel(ExecutionOwner owner, ExecutionFact fact, String invocationKey, String digest, ControlReceipt receipt) {
        return database.sql("SELECT operation_key FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :cancel FOR UPDATE")
                .bind("id", invocationKey).bind("cancel", CANCEL).mapValue(String.class).one().hasElement()
                .flatMap(marked -> marked ? Mono.empty() : writeReceipt(fact, invocationKey, CANCEL, digest, receipt)
                        .then(cancelBeforeDispatch(owner, fact)).then(wakeAfterCommit(owner, fact.executionId())));
    }

    private Mono<Void> wakeAfterCommit(ExecutionOwner owner, String id) {
        if (cancellationMonitor == null) return Mono.empty();
        return TransactionSynchronizationManager.forCurrentTransaction().doOnNext(manager ->
                manager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public Mono<Void> afterCommit() {
                        return Mono.fromRunnable(() -> cancellationMonitor.committed(owner, id, broadcast));
                    }
                })).then();
    }

    private Mono<Void> cancelBeforeDispatch(ExecutionOwner owner, ExecutionFact fact) {
        var invocation = fact.invocation();
        var attempt = invocation.activeAttemptId() == null ? Mono.<Optional<Attempt>>just(Optional.empty())
                : executions.lockAttempt(invocation.activeAttemptId()).map(value -> {
                    require(fact.executionId().equals(value.invocationId()) && invocation.activeAttemptId().equals(value.attemptId()), INVALID_STATE);
                    return Optional.of(value);
                }).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)));
        return attempt.flatMap(active -> {
            var previous = active.orElse(null);
            if (previous != null && previous.dispatch() != Attempt.Dispatch.NOT_STARTED && !R2dbcExecutionOutboxStore.safelyRejected(previous)) {
                return Mono.empty();
            }
            return executions.databaseTime().flatMap(now -> {
                var error = new ExecutionError("INVOCATION_CANCELLED", ExecutionError.Phase.INVOCATION, false, ExecutionError.SideEffect.NONE,
                        ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
                long fence = previous == null ? fact.nextFence() : Math.incrementExact(fact.nextFence());
                var cancelled = new Invocation(invocation.request(), invocation.requestDigest(), invocation.conversation(), invocation.contextSnapshotId(),
                        invocation.replacesInvocationId(), Invocation.State.CANCELLED, Math.incrementExact(invocation.version()),
                        invocation.activeAttemptId(), null, error, invocation.acceptedAt(), now);
                var terminal = new ExecutionPayload.Terminal(cancelled.state(), null, error);
                var afterControl = new ExecutionFact(cancelled, Math.incrementExact(fact.nextSequence()), fact.writtenBytes(), fact.nextAttempt(), fence);
                return (previous == null ? Mono.<Void>empty() : executions.saveAttempt(new Attempt(previous.attemptId(), previous.invocationId(),
                        previous.attemptNumber(), previous.workerId(), fence, previous.leaseExpiresAt(), Math.incrementExact(previous.version()),
                        Attempt.State.CANCELLED, previous.dispatch(), previous.remoteRequestId(), previous.budgetReservationId(), previous.usage(),
                        error, previous.createdAt(), now)))
                        .then(completions.closePendingApproval(owner, invocation, cancelled.state(), now))
                        .then(executions.saveInvocation(cancelled, fence))
                        .then(outbox.updateQueue(fact.executionId(), true))
                        .then(executions.appendEvent(owner, afterControl, cancelled.activeAttemptId(), terminal, "terminal", Mono.just(now)))
                        .then(executions.releaseUnblockedConversation(cancelled))
                        .then(executions.releaseUnsentMedia(owner, cancelled, previous, now));
            });
        });
    }

    private Mono<Void> writeReceipt(ExecutionFact fact, String id, String operation, String digest, ControlReceipt receipt) {
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count, result_snapshot)
                        VALUES (:id, :operation, :digest, :sequence, 1, :receipt)
                        """).bind("id", id).bind("operation", operation).bind("digest", digest)
                .bind("sequence", Math.incrementExact(fact.nextSequence())).bind("receipt", codec.encode(receipt)));
    }
}
