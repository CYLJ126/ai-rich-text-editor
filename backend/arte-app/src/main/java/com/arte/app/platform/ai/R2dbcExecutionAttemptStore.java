package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.pojo.budget.BudgetReservation;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.execution.ExecutionCommands.*;
import com.arte.ai.spi.persistence.ExecutionAttemptStore;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.*;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;

import static com.arte.ai.pojo.execution.ExecutionCommands.validLease;
import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 模型和工具共享的尝试分配、序号、fencing 及耐久运行状态写入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 21:30 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcExecutionAttemptStore implements ExecutionAttemptStore, ExecutionAttemptStore.ReactiveDispatch,
        ExecutionAttemptStore.GenerationSendFence {
    private static final String CANCEL_REQUEST_KEY = key("control-cancel-requested", "v1");

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcBudgetSettlementService budgets;
    private final AiExecutionProperties properties;

    public R2dbcExecutionAttemptStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                     R2dbcExecutionOutboxStore outbox, R2dbcBudgetSettlementService budgets, AiExecutionProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.outbox = outbox;
        this.budgets = budgets;
        this.properties = properties;
    }

    @Override
    public Mono<Void> requireGenerationSend(OutboxMessage message, Attempt attempt) {
        // 一条主库读语句查看同一时点的领取、尝试和取消状态。返回后再进入 HTTP 传输。
        var owner = message.owner();
        return database.sql("""
                SELECT i.workspace_snapshot AS invocation_snapshot, a.workspace_snapshot AS attempt_snapshot,
                       c.operation_key AS cancel_operation, t.now_ms
                FROM arte_ai_outbox o
                JOIN arte_ai_invocation i ON i.id_key = o.invocation_key
                JOIN arte_ai_attempt a ON a.invocation_key = i.id_key AND a.id_key = :attempt
                LEFT JOIN arte_ai_operation c ON c.invocation_key = i.id_key AND c.operation_key = :cancel
                LEFT JOIN arte_ai_scheduling_permit p ON p.message_key = o.message_key
                CROSS JOIN (SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000 AS now_ms) t
                WHERE o.message_key = :message AND o.invocation_key = :invocation AND i.owner_key = :owner
                  AND o.kind = 'DISPATCH' AND o.sequence_no = :sequence AND o.work_class = :workClass
                  AND o.worker_id = :worker AND o.token = :token AND o.delivered = 0 AND o.finished = 0 AND o.lease_until > t.now_ms
                  AND a.purpose = 'EXECUTE'
                  AND (:classified = 0 OR (p.token = o.token AND p.work_class = o.work_class AND p.lease_until > t.now_ms))
                """)
                .bind("attempt", key(attempt.attemptId())).bind("cancel", CANCEL_REQUEST_KEY)
                .bind("message", message.messageId()).bind("invocation", key(message.invocationId()))
                .bind("owner", key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                .bind("sequence", message.eventSequence()).bind("workClass", message.workClass().name())
                .bind("worker", message.workerId()).bind("token", message.fencingToken())
                .bind("classified", properties.scheduling().enabled() ? 1 : 0)
                .map((row, metadata) -> {
                    var invocation = codec.decode(row.get("invocation_snapshot", String.class), Invocation.class);
                    var current = codec.decode(row.get("attempt_snapshot", String.class), Attempt.class);
                    var now = Instant.ofEpochMilli(row.get("now_ms", Long.class));
                    if (!message.invocationId().equals(current.invocationId())
                            || !message.invocationId().equals(invocation.request().context().executionId())
                            || !owner.equals(ExecutionOwners.from(invocation.request().context()))
                            || !attempt.attemptId().equals(current.attemptId()) || !attempt.attemptId().equals(invocation.activeAttemptId())
                            || !attempt.workerId().equals(current.workerId()) || !message.workerId().equals(current.workerId())
                            || attempt.fencingToken() != current.fencingToken() || !current.leaseExpiresAt().isAfter(now)) {
                        throw GenerationException.beforeSend("AI_LEASE_LOST");
                    }
                    if (row.get("cancel_operation", String.class) != null || invocation.state() == Invocation.State.CANCELLED) {
                        throw GenerationException.beforeSend("INVOCATION_CANCELLED");
                    }
                    if (invocation.state() != Invocation.State.RUNNING || current.state() != Attempt.State.RUNNING
                            || current.dispatch() != Attempt.Dispatch.MAY_HAVE_EXECUTED) {
                        throw GenerationException.beforeSend("AI_LEASE_LOST");
                    }
                    if (!invocation.request().options().deadline().isAfter(now)) {
                        throw GenerationException.beforeSend("INVOCATION_TIMED_OUT");
                    }
                    return Boolean.TRUE;
                }).one().switchIfEmpty(Mono.error(() -> GenerationException.beforeSend("AI_LEASE_LOST"))).then();
    }

    @Override
    public Mono<StoreOutcome<Attempt>> createAttempt(CreateAttempt command) {
        return transactions.required(() -> budgets.lockInvocation(command.invocation().owner(), command.invocation().invocationId())
                        .flatMap(fact -> {
                            require(fact.invocation().request().context().parentExecutionId() == null, INVALID_STATE);
                            return verifyGeneration(command, fact).flatMap(at -> start(command, fact, at));
                        }))
                .map(started -> StoreOutcome.applied(started.attempt()))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    /**
     * 当前资格先于执行状态加锁。只有标记写入的事务提交后，调用方才可开始外发。
     */
    @Override
    public Mono<StoreOutcome<Attempt>> markGenerationDispatch(Dispatch command, Supplier<Mono<Void>> authorization) {
        Objects.requireNonNull(authorization, "authorization");
        var guard = command.guard();
        var target = guard.invocation();
        return transactions.required(() -> Mono.defer(authorization)
                        .then(budgets.lockInvocation(target.owner(), target.invocationId()).flatMap(fact -> {
                            var request = fact.invocation().request();
                            require((request.kind() == CapabilityDescriptor.Kind.GENERATION || request.kind() == CapabilityDescriptor.Kind.MEDIA)
                                    && request.context().parentExecutionId() == null, INVALID_STATE);
                            require(fact.invocation().version() == target.expectedVersion(), VERSION_CONFLICT);
                            return budgets.lockAttemptWithPurpose(guard.attemptId())
                                    .switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                                    .doOnNext(locked -> requireGuardedAttempt(fact, guard, locked.attempt()))
                                    .flatMap(locked -> markGenerationDispatchLocked(command, fact, locked));
                        }))).map(StoreOutcome::applied)
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<Attempt> markGenerationDispatchLocked(Dispatch command, ExecutionFact fact, LockedAttempt locked) {
        var attempt = locked.attempt();
        var request = fact.invocation().request();
        var cancelled = database.sql("""
                SELECT operation_key FROM arte_ai_operation
                WHERE invocation_key = :id AND operation_key = :cancel FOR UPDATE
                """).bind("id", key(fact.executionId())).bind("cancel", CANCEL_REQUEST_KEY).mapValue(String.class).one().hasElement();
        var reservation = request.context().budgetRef() == null || attempt.budgetReservationId() == null
                ? Mono.<BudgetReservation>empty() : database.sql("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key = :id FOR UPDATE")
                        .bind("id", key(attempt.budgetReservationId())).mapValue(String.class).one()
                        .map(data -> codec.decode(data, BudgetReservation.class));
        Mono<Void> queueCheck = request.kind() == CapabilityDescriptor.Kind.MEDIA ? requireMediaQueueDeadline(fact) : Mono.empty();
        return queueCheck.then(cancelled.flatMap(cancelRequested ->
                reservation.singleOptional().flatMap(held -> budgets.databaseTime().flatMap(now -> {
                    require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                    require(!cancelRequested && !fact.invocation().state().terminal() && request.options().deadline().isAfter(now), INVALID_STATE);
                    require("EXECUTE".equals(locked.purpose()) && attempt.dispatch() == Attempt.Dispatch.NOT_STARTED && running(attempt), INVALID_STATE);
                    if (request.context().budgetRef() != null) {
                        var value = held.orElseThrow(() -> rejected(INSUFFICIENT_BUDGET));
                        require(value.reservationId().equals(attempt.budgetReservationId())
                                && value.attemptId().equals(attempt.attemptId()) && value.invocationId().equals(fact.executionId())
                                && value.budgetRef().equals(request.context().budgetRef()), INVALID_STATE);
                        require(value.state() == BudgetReservation.State.RESERVED && value.expiresAt().isAfter(now), INSUFFICIENT_BUDGET);
                    }
                    var dispatched = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                            attempt.fencingToken(), attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()), Attempt.State.RUNNING,
                            Attempt.Dispatch.MAY_HAVE_EXECUTED, command.remoteRequestId(), attempt.budgetReservationId(),
                            attempt.usage(), null, attempt.createdAt(), now);
                    return budgets.saveAttempt(dispatched).thenReturn(dispatched);
                }))));
    }

    @Override
    public Mono<StoreOutcome<Attempt>> renewLease(Guard guard, Duration lease) {
        validLease(lease);
        var target = guard.invocation();
        return transactions.required(() -> budgets.lockInvocation(target.owner(), target.invocationId()).flatMap(fact -> {
                    var invocation = fact.invocation();
                    return guardedAttempt(fact, guard).flatMap(attempt -> {
                        return budgets.databaseTime().flatMap(now -> {
                            require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                            require(!invocation.state().terminal() || invocation.state() == Invocation.State.UNKNOWN, INVALID_STATE);
                            var renewed = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                                    attempt.fencingToken(), now.plus(lease), Math.incrementExact(attempt.version()), attempt.state(), attempt.dispatch(),
                                    attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(), attempt.error(), attempt.createdAt(), now);
                            return budgets.saveAttempt(renewed).thenReturn(StoreOutcome.applied(renewed));
                        });
                    });
                })).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    @Override
    public Mono<StoreOutcome<Invocation>> queue(Version target) {
        return transactions.required(() -> budgets.lockInvocation(target.owner(), target.invocationId()).flatMap(fact -> {
                    var current = fact.invocation();
                    require(current.version() == target.expectedVersion(), VERSION_CONFLICT);
                    require(!current.state().terminal(), INVALID_STATE);
                    if (current.state() == Invocation.State.QUEUED) return Mono.just(StoreOutcome.replayed(current));
                    require(current.activeAttemptId() == null, INVALID_STATE);
                    return budgets.databaseTime().flatMap(now -> saveQueued(fact, target.owner(), fact.nextFence(), now)).map(StoreOutcome::applied);
                })).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    @Override
    public Mono<Instant> retryNotBefore(ExecutionOwner owner, String invocationId, String attemptId) {
        return database.sql("""
                        SELECT i.workspace_snapshot AS invocation, o.result_snapshot AS schedule
                        FROM arte_ai_invocation i JOIN arte_ai_operation o ON o.invocation_key = i.id_key
                        WHERE i.id_key = :id AND i.owner_key = :owner AND o.operation_key = :operation
                        """).bind("id", key(invocationId)).bind("owner", key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                .bind("operation", key("retry-schedule", attemptId)).map((row, metadata) -> {
                    var invocation = codec.decode(row.get("invocation", String.class), Invocation.class);
                    var schedule = codec.decode(row.get("schedule", String.class), RetrySchedule.class);
                    if (!owner.equals(ExecutionOwners.from(invocation.request().context())) || !schedule.attemptId().equals(attemptId)
                            || !invocation.request().context().executionId().equals(invocationId))
                        throw new IllegalStateException("Invalid retry schedule identity");
                    return schedule.notBefore();
                }).one();
    }

    @Override
    public Mono<StoreOutcome<Invocation>> queueRetry(FailAttempt command, Duration backoff) {
        validateBackoff(backoff);
        var guard = command.guard();
        var target = guard.invocation();
        return transactions.required(() -> budgets.lockInvocation(target.owner(), target.invocationId()).flatMap(fact ->
                        guardedAttempt(fact, guard).flatMap(attempt -> budgets.databaseTime().flatMap(now -> {
                            require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                            require(!fact.invocation().state().terminal() && running(attempt), INVALID_STATE);
                            return database.sql("SELECT purpose FROM arte_ai_attempt WHERE id_key = :attempt")
                                    .bind("attempt", key(attempt.attemptId())).mapValue(String.class).one()
                                    .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(purpose -> {
                                        require("EXECUTE".equals(purpose), INVALID_STATE);
                                        var error = command.error();
                                        require(error.retryable() && error.certainty() == ExecutionError.Certainty.KNOWN
                                                && error.sideEffect() == ExecutionError.SideEffect.NONE, RECONCILIATION_REQUIRED);
                                        require(fact.writtenBytes() == 0, RECONCILIATION_REQUIRED);
                                        return retryAllowed(fact, attempt, now).then(Mono.defer(() -> saveRetry(fact, target.owner(),
                                                failedAttempt(attempt, command.state(), command.usage(), error, attempt.fencingToken(), now),
                                                fact.nextFence(), backoff, now)));
                                    });
                        }))))
                .map(StoreOutcome::applied)
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    @Override
    public Mono<StoreOutcome<Invocation>> queueExpiredRetry(Version target, Duration backoff) {
        validateBackoff(backoff);
        return transactions.required(() -> budgets.lockInvocation(target.owner(), target.invocationId()).flatMap(fact -> {
                    var invocation = fact.invocation();
                    require(invocation.version() == target.expectedVersion(), VERSION_CONFLICT);
                    require(!invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
                    return budgets.lockAttempt(invocation.activeAttemptId()).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                            .flatMap(attempt -> budgets.databaseTime().flatMap(now -> {
                                require(attempt.invocationId().equals(fact.executionId()) && attempt.attemptId().equals(invocation.activeAttemptId()), NOT_FOUND);
                                require(!attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                                require(attempt.dispatch() == Attempt.Dispatch.NOT_STARTED && running(attempt), RECONCILIATION_REQUIRED);
                                var error = new ExecutionError("WORKER_LEASE_EXPIRED", ExecutionError.Phase.DISPATCH, true,
                                        ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
                                long fence = Math.incrementExact(fact.nextFence());
                                return retryAllowed(fact, attempt, now).then(Mono.defer(() -> saveRetry(fact, target.owner(),
                                        failedAttempt(attempt, Attempt.State.INTERRUPTED, attempt.usage(), error, fence, now), fence, backoff, now)));
                            }));
                })).map(StoreOutcome::applied)
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    Mono<Attempt> guardedAttempt(ExecutionFact fact, Guard guard) {
        require(fact.invocation().version() == guard.invocation().expectedVersion(), VERSION_CONFLICT);
        return budgets.lockAttempt(guard.attemptId()).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                .doOnNext(attempt -> requireGuardedAttempt(fact, guard, attempt));
    }

    private static void requireGuardedAttempt(ExecutionFact fact, Guard guard, Attempt attempt) {
        require(attempt.invocationId().equals(fact.executionId()), NOT_FOUND);
        require(guard.attemptId().equals(attempt.attemptId()) && attempt.attemptId().equals(fact.invocation().activeAttemptId()), LEASE_LOST);
        require(attempt.version() == guard.expectedAttemptVersion(), VERSION_CONFLICT);
        require(attempt.workerId().equals(guard.workerId()) && attempt.fencingToken() == guard.fencingToken(), LEASE_LOST);
    }

    private Mono<Void> retryAllowed(ExecutionFact fact, Attempt attempt, Instant now) {
        var options = fact.invocation().request().options();
        require(attempt.attemptNumber() < options.maxAttempts() && options.deadline().isAfter(now), INVALID_STATE);
        return cancelled(fact).doOnNext(cancelled -> require(!cancelled, INVALID_STATE)).then();
    }

    private Mono<Boolean> cancelled(ExecutionFact fact) {
        return database.sql("SELECT operation_key FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :cancel")
                .bind("id", key(fact.executionId())).bind("cancel", CANCEL_REQUEST_KEY).mapValue(String.class).one().hasElement();
    }

    private Mono<Invocation> saveQueued(ExecutionFact fact, ExecutionOwner owner, long fence, Instant now) {
        var current = fact.invocation();
        var queued = new Invocation(current.request(), current.requestDigest(), current.conversation(), current.contextSnapshotId(),
                current.replacesInvocationId(), Invocation.State.QUEUED, Math.incrementExact(current.version()),
                current.activeAttemptId(), null, null, current.acceptedAt(), now);
        return budgets.saveInvocation(queued, fence)
                .then(budgets.appendEvent(owner, fact, current.activeAttemptId(), new ExecutionPayload.Status(Invocation.State.QUEUED),
                        "status", Mono.just(now))).thenReturn(queued);
    }

    private Mono<Invocation> saveRetry(ExecutionFact fact, ExecutionOwner owner, Attempt attempt, long fence, Duration backoff, Instant now) {
        String schedule = codec.encode(new RetrySchedule(attempt.attemptId(), now.plus(backoff)));
        return budgets.saveAttempt(attempt).then(saveQueued(fact, owner, fence, now)).flatMap(queued -> outbox.requeue(fact.executionId())
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence, event_count, result_snapshot)
                        VALUES (:id, :operation, :digest, :sequence, 0, :schedule)
                        """).bind("id", key(fact.executionId())).bind("operation", key("retry-schedule", attempt.attemptId()))
                        .bind("digest", key(schedule)).bind("sequence", Math.incrementExact(fact.nextSequence())).bind("schedule", schedule)))
                .thenReturn(queued));
    }

    private static Attempt failedAttempt(Attempt attempt, Attempt.State state, Usage usage, ExecutionError error, long fence, Instant now) {
        return new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(), fence,
                attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()), state, attempt.dispatch(), attempt.remoteRequestId(),
                attempt.budgetReservationId(), usage, error, attempt.createdAt(), now);
    }

    private static boolean running(Attempt attempt) {
        return attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING;
    }

    private static void validateBackoff(Duration backoff) {
        ContractChecks.require(backoff != null && !backoff.isNegative() && backoff.compareTo(Duration.ofMinutes(1)) <= 0, "Invalid retry backoff");
    }

    Mono<Instant> verifyGeneration(CreateAttempt command, ExecutionFact fact) {
        var invocation = fact.invocation();
        boolean media = invocation.request().kind() == CapabilityDescriptor.Kind.MEDIA;
        require((invocation.request().kind() == CapabilityDescriptor.Kind.GENERATION || media)
                && !invocation.state().terminal() && invocation.state() != Invocation.State.WAITING_APPROVAL, INVALID_STATE);
        require(invocation.version() == command.invocation().expectedVersion(), VERSION_CONFLICT);
        return (media ? requireMediaQueueDeadline(fact) : requireQueueDeadline(fact)).then(cancelled(fact))
                .flatMap(cancelled -> {
                    require(!cancelled, INVALID_STATE);
                    return verifyPrevious(fact).then(budgets.databaseTime());
                }).doOnNext(now -> require(invocation.request().options().deadline().isAfter(now), INVALID_STATE));
    }

    Mono<Void> requireQueueDeadline(ExecutionFact fact) {
        if (!properties.scheduling().enabled()) return Mono.empty();
        return requireMediaQueueDeadline(fact);
    }

    private Mono<Void> requireMediaQueueDeadline(ExecutionFact fact) {
        return database.sql("SELECT queue_deadline FROM arte_ai_outbox WHERE message_key = :id")
                .bind("id", key(fact.executionId(), "DISPATCH", "0")).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(deadline -> budgets.databaseTime().doOnNext(now -> require(deadline > now.toEpochMilli(), INVALID_STATE))).then();
    }

    Mono<Attempt> resumeMedia(com.arte.ai.pojo.execution.OutboxMessage work, Duration lease) {
        return transactions.required(() -> outbox.requireClaim(work).then(budgets.lockInvocation(work.owner(), work.invocationId()))
                .flatMap(fact -> {
                    Invocation invocation = fact.invocation();
                    require(invocation.request().kind() == CapabilityDescriptor.Kind.MEDIA
                            && invocation.state() == Invocation.State.RUNNING && invocation.activeAttemptId() != null, INVALID_STATE);
                    return budgets.lockAttempt(invocation.activeAttemptId()).flatMap(old -> budgets.databaseTime().flatMap(now -> {
                        long fence = Math.incrementExact(fact.nextFence());
                        Attempt fresh = new Attempt(old.attemptId(), old.invocationId(), old.attemptNumber(), work.workerId(), fence,
                                now.plus(lease), Math.incrementExact(old.version()), old.state(), old.dispatch(), old.remoteRequestId(),
                                old.budgetReservationId(), old.usage(), old.error(), old.createdAt(), now);
                        return budgets.saveInvocation(invocation, fence).then(budgets.saveAttempt(fresh)).thenReturn(fresh);
                    }));
                }));
    }

    private Mono<Void> verifyPrevious(ExecutionFact fact) {
        var invocation = fact.invocation();
        if (invocation.activeAttemptId() == null) return Mono.empty();
        return budgets.lockAttempt(invocation.activeAttemptId()).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(previous -> {
            require(fact.executionId().equals(previous.invocationId()) && invocation.activeAttemptId().equals(previous.attemptId())
                    && (previous.state() == Attempt.State.FAILED || previous.state() == Attempt.State.TIMED_OUT
                    || previous.state() == Attempt.State.INTERRUPTED), INVALID_STATE);
            var error = previous.error();
            require(error != null && error.retryable() && error.certainty() == ExecutionError.Certainty.KNOWN
                    && (previous.dispatch() == Attempt.Dispatch.NOT_STARTED || error.sideEffect() == ExecutionError.SideEffect.NONE),
                    RECONCILIATION_REQUIRED);
            if (invocation.state() != Invocation.State.QUEUED) return Mono.empty();
            require(error.sideEffect() == ExecutionError.SideEffect.NONE && fact.writtenBytes() == 0, RECONCILIATION_REQUIRED);
            if (previous.budgetReservationId() == null) return Mono.empty();
            return database.sql("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key = :id FOR UPDATE")
                    .bind("id", key(previous.budgetReservationId())).mapValue(String.class).one()
                    .switchIfEmpty(Mono.error(() -> rejected(RECONCILIATION_REQUIRED)))
                    .map(payload -> codec.decode(payload, BudgetReservation.class)).doOnNext(reservation ->
                            require(reservation.state() == BudgetReservation.State.RELEASED && reservation.attemptId().equals(previous.attemptId())
                                    && reservation.invocationId().equals(fact.executionId()), RECONCILIATION_REQUIRED)).then();
        });
    }

    Mono<StartedAttempt> start(CreateAttempt command, ExecutionFact fact, Instant at) {
        int number = Math.incrementExact(fact.nextAttempt());
        long fence = Math.incrementExact(fact.nextFence());
        var before = fact.invocation();
        require(number <= before.request().options().maxAttempts(), INVALID_STATE);
        var attempt = new Attempt(command.attemptId(), fact.executionId(), number, command.workerId(), fence,
                at.plus(command.lease()), 0, Attempt.State.CREATED, Attempt.Dispatch.NOT_STARTED, null, null,
                Usage.unknown(), null, at, at);
        var running = new Invocation(before.request(), before.requestDigest(), before.conversation(), before.contextSnapshotId(),
                before.replacesInvocationId(), Invocation.State.RUNNING, Math.incrementExact(before.version()),
                attempt.attemptId(), null, null, before.acceptedAt(), at);
        String invocationKey = key(fact.executionId());
        return transactions.requireWritable().then(database.sql("""
                        INSERT INTO arte_ai_lock (lock_key) VALUES (:key) ON DUPLICATE KEY UPDATE lock_key = lock_key
                        """).bind("key", key("attempt-id", attempt.attemptId())).then())
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                        VALUES (:id, :invocation, :number, 'EXECUTE', :snapshot)
                        """).bind("id", key(attempt.attemptId())).bind("invocation", invocationKey).bind("number", number)
                        .bind("snapshot", codec.encode(attempt))).onErrorMap(DuplicateKeyException.class, failure -> rejected(IDEMPOTENCY_CONFLICT)))
                .then(writeOne(database.sql("""
                        UPDATE arte_ai_invocation SET next_attempt = :number, next_fence = :fence, workspace_snapshot = :snapshot
                        WHERE id_key = :id
                        """).bind("id", invocationKey).bind("number", number).bind("fence", fence).bind("snapshot", codec.encode(running))))
                .then(budgets.appendEvent(command.invocation().owner(), fact, attempt.attemptId(),
                        new ExecutionPayload.Status(Invocation.State.RUNNING), "status", Mono.just(at)))
                .then(outbox.updateQueue(fact.executionId(), false))
                .thenReturn(new StartedAttempt(new ExecutionFact(running, Math.incrementExact(fact.nextSequence()),
                        fact.writtenBytes(), number, fence), attempt));
    }

    /**
     * 同一事务内刚创建的尝试及更新后的调用事实。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:30 ✾
     */
    record StartedAttempt(ExecutionFact fact, Attempt attempt) {
    }
}
