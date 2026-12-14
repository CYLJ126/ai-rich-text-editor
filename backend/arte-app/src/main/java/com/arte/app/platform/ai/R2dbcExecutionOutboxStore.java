package com.arte.app.platform.ai;

import com.arte.ai.application.execution.DispatchClaimOrder;
import com.arte.ai.application.execution.DispatchSchedulingException;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.config.AiExecutionProperties.DispatchLimits;
import com.arte.ai.config.AiSchedulingProperties;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.execution.OutboxMessage.WorkClass;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.DispatchLimitStore;
import com.arte.ai.spi.persistence.DispatchSchedulingStore;
import com.arte.ai.spi.persistence.ExecutionOutboxStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.LongUnaryOperator;

import static com.arte.ai.application.execution.DispatchSchedulingException.Reason.*;
import static com.arte.ai.pojo.execution.ExecutionCommands.validLease;
import static com.arte.ai.pojo.execution.OutboxMessage.Kind.DISPATCH;
import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;

/**
 * 使用 R2DBC 领取和确认执行消息，管理分类调度和固定窗口限流许可。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:59 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcExecutionOutboxStore implements ExecutionOutboxStore, DispatchLimitStore, DispatchSchedulingStore {
    private static final String DISPATCH_LIMIT_LOCK = ContentDigests.key("dispatch-limits", "global");

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcBudgetSettlementService executions;
    private final AiSchedulingProperties scheduling;
    private final String policyDigest;

    public R2dbcExecutionOutboxStore(DatabaseClient database, PublicTransactionRunner transactions,
                                     R2dbcBudgetSettlementService executions, AiExecutionProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.executions = executions;
        this.scheduling = properties.scheduling();
        this.policyDigest = CanonicalJson.key(scheduling.toString());
    }

    @Override
    public Mono<List<OutboxMessage>> claim(OutboxMessage.Kind kind, String workerId, Duration lease, int limit) {
        Objects.requireNonNull(kind, "kind");
        ContractChecks.id(workerId, "workerId");
        validLease(lease);
        ContractChecks.range(limit, "limit", 1, 256);
        if (usesClassifiedDispatch(kind)) return Mono.error(new IllegalStateException("Classified dispatch requires claimClass"));
        return transactions.required(() -> lockKey(ContentDigests.key("outbox", kind.name()))
                .then(databaseTime()).flatMap(now -> {
                    long expiry = Math.addExact(now, lease.toMillis());
                    return database.sql("""
                                    SELECT message_key, invocation_id, owner_tenant, owner_workspace, owner_subject, sequence_no, token, work_class
                                    FROM arte_ai_outbox WHERE kind = :kind AND delivered = 0 AND lease_until <= :now
                                    ORDER BY lease_until, message_key LIMIT :limit FOR UPDATE
                                    """).bind("kind", kind.name()).bind("now", now).bind("limit", limit)
                            .map((row, metadata) -> new OutboxMessage(row.get("message_key", String.class),
                                    row.get("invocation_id", String.class), owner(row), kind, row.get("sequence_no", Long.class),
                                    workerId, Math.incrementExact(row.get("token", Long.class)), Instant.ofEpochMilli(expiry),
                                    WorkClass.valueOf(row.get("work_class", String.class))))
                            .all().collectList()
                            .flatMap(messages -> Flux.fromIterable(messages)
                                    .concatMap(message -> saveClaim(message, workerId, expiry))
                                    .then(Mono.fromSupplier(() -> List.copyOf(messages))));
                }));
    }

    @Override
    public Mono<List<OutboxMessage>> claimClass(WorkClass type, String workerId, Duration lease, int limit, String nodeManifest) {
        Objects.requireNonNull(type);
        ContractChecks.id(workerId, "workerId");
        validLease(lease);
        ContractChecks.range(limit, "limit", 1, 32);
        if (!scheduling.enabled()) return Mono.error(new DispatchSchedulingException(NODE_NOT_READY));
        if (type == WorkClass.OUTCOME_CHECK) return Mono.just(List.of());
        if ((type == WorkClass.TOOL_SHORT || type == WorkClass.TOOL_LONG)
                && (scheduling.toolManifest() == null || !scheduling.toolManifest().equals(nodeManifest))) {
            return Mono.error(new DispatchSchedulingException(NODE_NOT_READY));
        }
        return transactions.isTransactionActive().flatMap(active -> active
                ? claimClassLocked(type, workerId, lease, limit)
                : poolReadyAndQueueEmpty(type).flatMap(empty -> empty ? Mono.just(List.of())
                        : claimClassLocked(type, workerId, lease, limit)));
    }

    private Mono<Boolean> poolReadyAndQueueEmpty(WorkClass type) {
        // 空扫只跳过本轮领取。池未初始化、策略不匹配或有候选时，仍交给原事务作权威判断。
        return database.sql("""
                SELECT NOT EXISTS (
                    SELECT 1 FROM arte_ai_outbox
                    WHERE kind = 'DISPATCH' AND work_class = :type AND delivered = 0
                      AND lease_until <= TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000
                ) AS queue_empty
                FROM arte_ai_dispatch_pool
                WHERE pool_key = 'default'
                  AND CAST(policy_digest AS BINARY) = CAST(:policy AS BINARY)
                  AND CAST(manifest_digest AS BINARY) = CAST(:manifest AS BINARY)
                """).bind("type", type.name()).bind("policy", policyDigest)
                .bind("manifest", Objects.requireNonNullElse(scheduling.toolManifest(), ""))
                .map((row, metadata) -> row.get("queue_empty", Integer.class) == 1)
                .one().defaultIfEmpty(false);
    }

    private Mono<List<OutboxMessage>> claimClassLocked(WorkClass type, String workerId, Duration lease, int limit) {
        return transactions.required(() -> lockKey(CanonicalJson.key("dispatch-scheduling", "v1")).then(requirePool()).then(databaseTime())
                .flatMap(now -> ready(type, now).flatMap(candidates -> {
                    if (candidates.isEmpty()) return Mono.just(List.of());
                    return database.sql("""
                            SELECT work_class, space_key, provider_key FROM arte_ai_scheduling_permit WHERE lease_until > :now
                            """).bind("now", now).map((row, metadata) -> new DispatchClaimOrder.Permit(row.get("work_class", String.class),
                            row.get("space_key", String.class), row.get("provider_key", String.class))).all().collectList()
                            .flatMap(active -> database.sql("SELECT last_space FROM arte_ai_dispatch_cursor WHERE work_class = :type")
                                    .bind("type", type.name()).mapValue(String.class).one().singleOptional().flatMap(cursor -> {
                                        var order = new DispatchClaimOrder(scheduling, type, candidates, active, cursor.orElse(null));
                                        long expiry = Math.addExact(now, lease.toMillis());
                                        return claimOrdered(order, type, workerId, now, expiry, limit);
                                    }));
                })));
    }

    private Mono<Void> requirePool() {
        String manifest = Objects.requireNonNullElse(scheduling.toolManifest(), "");
        return database.sql("SELECT policy_digest, manifest_digest FROM arte_ai_dispatch_pool WHERE pool_key = 'default' FOR UPDATE")
                .map((row, metadata) -> policyDigest.equals(row.get("policy_digest", String.class))
                        && manifest.equals(row.get("manifest_digest", String.class))).one()
                .switchIfEmpty(Mono.defer(() -> database.sql("""
                        INSERT INTO arte_ai_dispatch_pool (pool_key, policy_digest, manifest_digest) VALUES ('default', :policy, :manifest)
                        """).bind("policy", policyDigest).bind("manifest", manifest).then().thenReturn(true)))
                .flatMap(matches -> matches ? Mono.empty() : Mono.error(new DispatchSchedulingException(NODE_NOT_READY)));
    }

    Mono<Boolean> claimOutcomePermit(String permit, long fence, String space, String provider, long at, long until) {
        if (!scheduling.enabled() || scheduling.toolManifest() == null)
            return Mono.error(new DispatchSchedulingException(NODE_NOT_READY));
        return lockKey(key("dispatch-scheduling", "v1")).then(database.sql("""
                        SELECT policy_digest, manifest_digest FROM arte_ai_dispatch_pool WHERE pool_key = 'default' FOR UPDATE
                        """).map((row, metadata) -> policyDigest.equals(row.get("policy_digest", String.class))
                        && scheduling.toolManifest().equals(row.get("manifest_digest", String.class))).one().defaultIfEmpty(false))
                .flatMap(ready -> ready ? database.sql("""
                                SELECT work_class, space_key, provider_key FROM arte_ai_scheduling_permit
                                WHERE lease_until > :at AND (work_class = 'OUTCOME_CHECK' OR space_key = :space OR provider_key = :provider)
                                FOR SHARE
                                """).bind("at", at).bind("space", space).bind("provider", provider)
                        .map((row, metadata) -> new DispatchClaimOrder.Permit(row.get("work_class", String.class),
                                row.get("space_key", String.class), row.get("provider_key", String.class))).all().collectList()
                        : Mono.error(new DispatchSchedulingException(NODE_NOT_READY)))
                .flatMap(active -> {
                    if (active.stream().filter(p -> "OUTCOME_CHECK".equals(p.workClass())).count() >= scheduling.cluster(WorkClass.OUTCOME_CHECK)
                            || active.stream().filter(p -> space.equals(p.spaceKey())).count() >= scheduling.workspaceConcurrency()
                            || active.stream().filter(p -> provider.equals(p.providerKey())).count() >= scheduling.providerConcurrency()) return Mono.just(false);
                    return database.sql("DELETE FROM arte_ai_scheduling_permit WHERE message_key = :id AND lease_until <= :at")
                            .bind("id", permit).bind("at", at).then()
                            .then(R2dbcBudgetSettlementService.writeOne(database.sql("""
                                    INSERT INTO arte_ai_scheduling_permit (message_key, token, work_class, space_key, provider_key, lease_until)
                                    VALUES (:id, :fence, 'OUTCOME_CHECK', :space, :provider, :until)
                                    """).bind("id", permit).bind("fence", fence).bind("space", space).bind("provider", provider).bind("until", until)))
                            .thenReturn(true);
                });
    }

    Mono<Void> reserveGenerationQueue(Invocation invocation, DispatchPlan plan) {
        if (!scheduling.enabled()) return Mono.empty();
        WorkClass expected = invocation.request().kind() == com.arte.ai.pojo.control.CapabilityDescriptor.Kind.MEDIA
                ? WorkClass.MEDIA : WorkClass.GENERATION;
        if (plan == null || plan.workClass() != expected) {
            return Mono.error(new DispatchSchedulingException(PLAN_REQUIRED));
        }
        return reserveQueue(invocation, plan);
    }

    DispatchPlan toolDispatchPlan(String provider, Duration declaredTimeout) {
        var workClass = declaredTimeout.compareTo(scheduling.shortThreshold()) <= 0 ? WorkClass.TOOL_SHORT : WorkClass.TOOL_LONG;
        return new DispatchPlan(workClass, provider);
    }

    Mono<Void> requireToolSchedulingEnabled() {
        return scheduling.enabled() ? Mono.empty() : Mono.error(new DispatchSchedulingException(NODE_NOT_READY));
    }

    Mono<Void> reserveToolQueue(Invocation invocation, DispatchPlan plan) {
        if (!scheduling.enabled() || scheduling.toolManifest() == null) return Mono.error(new DispatchSchedulingException(NODE_NOT_READY));
        if (plan == null || plan.workClass() != WorkClass.TOOL_SHORT && plan.workClass() != WorkClass.TOOL_LONG)
            return Mono.error(new DispatchSchedulingException(PLAN_REQUIRED));
        return reserveQueue(invocation, plan);
    }

    private Mono<Void> reserveQueue(Invocation invocation, DispatchPlan plan) {
        var owner = ExecutionOwners.from(invocation.request().context());
        var keys = queueKeys(plan.workClass().name(), key(owner.tenantId(), owner.workspaceId()), key(owner.tenantId(), owner.subjectId()));
        var limits = List.of(scheduling.maxQueued(), scheduling.queue(plan.workClass()), scheduling.workspaceQueued(), scheduling.subjectQueued());
        return lockKey(key("dispatch-scheduling", "v1")).then(requirePool())
                .then(database.sql("""
                        SELECT counter_key, reservations FROM arte_ai_queue_capacity WHERE counter_key IN (:keys) ORDER BY counter_key FOR UPDATE
                                """).bind("keys", keys).map((row, metadata) -> Map.entry(row.get("counter_key", String.class), row.get("reservations", Integer.class)))
                        .all().collectMap(Map.Entry::getKey, Map.Entry::getValue))
                .flatMap(counts -> {
                    for (int i = 0; i < keys.size(); i++) {
                        if (counts.getOrDefault(keys.get(i), 0) >= limits.get(i))
                            return Mono.error(new DispatchSchedulingException(QUEUE_FULL));
                    }
                    return Flux.fromIterable(keys.stream().filter(key -> !counts.containsKey(key)).sorted().toList())
                            .concatMap(key -> R2dbcBudgetSettlementService.writeOne(database.sql("""
                                    INSERT INTO arte_ai_queue_capacity(counter_key, reservations) VALUES (:key, 0)
                                    """).bind("key", key))).then()
                            .then(database.sql("""
                                    UPDATE arte_ai_queue_capacity SET reservations = reservations + 1 WHERE counter_key IN (:keys)
                                    """).bind("keys", keys).fetch().rowsUpdated().doOnNext(changed -> {
                                if (changed != keys.size()) throw new IllegalStateException("Queue capacity facts are missing");
                            }).then());
                }).onErrorMap(org.springframework.dao.DataAccessException.class, failure -> new DispatchSchedulingException(UNAVAILABLE, failure));
    }

    Mono<Void> insertGenerationDispatch(Invocation invocation, DispatchPlan plan) {
        long deadline = invocation.request().options().deadline().toEpochMilli();
        if (plan != null && plan.workClass() == WorkClass.MEDIA) {
            deadline = Math.min(deadline, invocation.acceptedAt().plus(Duration.ofMinutes(10)).toEpochMilli());
        }
        return insertDispatch(invocation, plan, invocation.acceptedAt(), deadline);
    }

    Mono<Void> insertToolDispatch(Invocation invocation, DispatchPlan plan, Instant queuedAt) {
        var wait = plan.workClass() == WorkClass.TOOL_SHORT ? scheduling.shortQueueTimeout() : scheduling.longQueueTimeout();
        long deadline = Math.min(invocation.request().options().deadline().toEpochMilli(), Math.addExact(queuedAt.toEpochMilli(), wait.toMillis()));
        return insertDispatch(invocation, plan, queuedAt, deadline);
    }

    private Mono<Void> insertDispatch(Invocation invocation, DispatchPlan plan, Instant queuedAt, long deadline) {
        var request = invocation.request();
        var owner = ExecutionOwners.from(request.context());
        String execution = request.context().executionId();
        String message = key(execution, "DISPATCH", "0");
        Mono<Void> insert = R2dbcBudgetSettlementService.writeOne(database.sql("""
                INSERT INTO arte_ai_outbox (message_key, invocation_key, invocation_id, owner_tenant, owner_workspace,
                    owner_subject, kind, sequence_no, worker_id, token, lease_until, delivered)
                VALUES (:key, :invocation, :execution, :tenant, :workspace, :subject, 'DISPATCH', 0, NULL, 0, 0, 0)
                """).bind("key", message).bind("invocation", key(execution)).bind("execution", execution)
                .bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId()).bind("subject", owner.subjectId()));
        if (!scheduling.enabled()) {
            return plan != null && plan.workClass() == WorkClass.MEDIA
                    ? insert.then(R2dbcBudgetSettlementService.writeOne(database.sql("""
                    UPDATE arte_ai_outbox SET work_class = 'MEDIA', queued_at = :queued, queue_deadline = :deadline
                    WHERE message_key = :id
                    """).bind("id", message).bind("queued", queuedAt.toEpochMilli()).bind("deadline", deadline)))
                    : insert;
        }
        return insert.then(R2dbcBudgetSettlementService.writeOne(database.sql("""
                UPDATE arte_ai_outbox SET work_class = :class, provider_key = :provider, space_key = :space, subject_key = :subject,
                    queued_at = :queued, queue_deadline = :deadline, queue_pending = 1, queue_reserved = 1 WHERE message_key = :id
                """).bind("id", message).bind("class", plan.workClass().name()).bind("provider", key(plan.providerKey()))
                .bind("space", key(owner.tenantId(), owner.workspaceId())).bind("subject", key(owner.tenantId(), owner.subjectId()))
                .bind("queued", queuedAt.toEpochMilli()).bind("deadline", deadline)));
    }

    private static List<String> queueKeys(String type, String space, String subject) {
        return List.of(key("queue-count", "global"), key("queue-count", "class", type),
                key("queue-count", "space", space), key("queue-count", "subject", subject));
    }

    private Mono<List<DispatchClaimOrder.Candidate>> ready(WorkClass type, long now) {
        int limit = scheduling.maxQueued() + scheduling.generationConcurrency() + scheduling.shortConcurrency() + scheduling.longConcurrency() + 256;
        return database.sql("""
                SELECT message_key, invocation_id, owner_tenant, owner_workspace, owner_subject, space_key, provider_key, finished
                FROM arte_ai_outbox WHERE kind = 'DISPATCH' AND work_class = :type AND delivered = 0 AND lease_until <= :now
                ORDER BY queued_at, message_key LIMIT :limit
                """).bind("type", type.name()).bind("now", now).bind("limit", limit).map((row, metadata) ->
                new DispatchClaimOrder.Candidate(row.get("message_key", String.class), row.get("invocation_id", String.class),
                        owner(row), row.get("space_key", String.class), row.get("provider_key", String.class), row.get("finished", Integer.class) == 1))
                .all().collectList();
    }

    private Mono<List<OutboxMessage>> claimOrdered(DispatchClaimOrder order, WorkClass type, String workerId, long now, long expiry, int limit) {
        var claimed = new ArrayList<OutboxMessage>();
        return Mono.defer(() -> {
            var next = order.next();
            if (next == null) return Mono.just(false);
            return claimClassified(next, type, workerId, now, expiry).doOnNext(message -> {
                claimed.add(message);
                order.claimed(next);
            }).thenReturn(true);
        }).repeat().takeUntil(attempted -> !attempted || claimed.size() == limit).then(Mono.defer(() -> {
            if (order.lastClaimedSpace() == null) return Mono.just(List.of());
            return database.sql("""
                    INSERT INTO arte_ai_dispatch_cursor (work_class, last_space) VALUES (:type, :space)
                    ON DUPLICATE KEY UPDATE last_space = :space
                    """).bind("type", type.name()).bind("space", order.lastClaimedSpace()).then().thenReturn(List.copyOf(claimed));
        }));
    }

    private Mono<OutboxMessage> claimClassified(DispatchClaimOrder.Candidate next, WorkClass type, String workerId, long now, long expiry) {
        return lockClaim(next.messageKey()).filter(row -> !row.delivered() && row.expiresAt() <= now).flatMap(row -> {
            long token = Math.incrementExact(row.token());
            var message = new OutboxMessage(next.messageKey(), next.executionId(), next.owner(), DISPATCH, 0, workerId, token,
                    Instant.ofEpochMilli(expiry), type);
            var permit = next.finished() ? Mono.<Void>empty() : database.sql("""
                    INSERT INTO arte_ai_scheduling_permit (message_key, token, work_class, space_key, provider_key, lease_until)
                    VALUES (:key, :token, :type, :space, :provider, :expiry)
                    """).bind("key", message.messageId()).bind("token", token).bind("type", type.name()).bind("space", next.spaceKey())
                    .bind("provider", next.providerKey()).bind("expiry", expiry).then();
            return releaseClassified(message.messageId(), row.token()).then(saveClaim(message, workerId, expiry)).then(permit).thenReturn(message);
        });
    }

    @Override
    public Mono<Integer> expireQueued(int limit) {
        ContractChecks.range(limit, "limit", 1, 256);
        if (!scheduling.enabled()) return Mono.just(0);
        return databaseTime().flatMapMany(now -> database.sql("""
                        SELECT message_key, invocation_id, owner_tenant, owner_workspace, owner_subject FROM arte_ai_outbox
                        WHERE kind = 'DISPATCH' AND delivered = 0 AND queue_pending = 1 AND queue_deadline <= :now
                        ORDER BY queue_deadline, message_key LIMIT :limit
                        """).bind("now", now).bind("limit", limit)
                .map((row, metadata) -> new ExpiringDispatch(row.get("message_key", String.class),
                        row.get("invocation_id", String.class), owner(row))).all().collectList().flatMapMany(Flux::fromIterable))
                .concatMap(candidate -> transactions.required(() -> expireQueued(candidate))
                        .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, rejected -> {
                            if (rejected.code == NOT_FOUND || rejected.code == StoreOutcome.Code.OWNER_MISMATCH) return Mono.empty();
                            return Mono.error(rejected);
                        }).thenReturn(candidate))
                .count().map(Math::toIntExact);
    }

    private Mono<Void> expireQueued(ExpiringDispatch candidate) {
        return executions.lockInvocation(candidate.owner(), candidate.executionId()).flatMap(fact -> {
            var invocation = fact.invocation();
            if (invocation.state().terminal()) return Mono.empty();
            return database.sql("""
                            SELECT queue_deadline, token, work_class FROM arte_ai_outbox WHERE message_key = :id AND invocation_key = :invocation
                              AND kind = 'DISPATCH' AND queue_pending = 1 FOR UPDATE
                            """).bind("id", candidate.messageId()).bind("invocation", key(candidate.executionId()))
                    .map((row, metadata) -> new LockedQueueExpiry(row.get("queue_deadline", Long.class),
                            row.get("token", Long.class), row.get("work_class", String.class)))
                    .one().flatMap(queue -> executions.databaseTime()
                            .filter(now -> queue.deadline() <= now.toEpochMilli()).flatMap(now -> {
                                if (invocation.activeAttemptId() == null) {
                                    var expired = timeOut(candidate.owner(), fact, null, now);
                                    return fact.nextAttempt() == 0 && invocation.request().kind() == CapabilityDescriptor.Kind.GENERATION
                                            && WorkClass.GENERATION.name().equals(queue.workClass())
                                            ? expired.then(releaseClassified(candidate.messageId(), queue.token()))
                                            : expired;
                                }
                                boolean media = invocation.request().kind() == com.arte.ai.pojo.control.CapabilityDescriptor.Kind.MEDIA;
                                if (invocation.state() != Invocation.State.QUEUED && !media) {
                                    return Mono.empty();
                                }
                                return executions.lockAttempt(invocation.activeAttemptId())
                                        .filter(attempt -> attempt.invocationId().equals(candidate.executionId())
                                                && (attempt.dispatch() == Attempt.Dispatch.NOT_STARTED || safelyRejected(attempt)))
                                        .flatMap(attempt -> timeOut(candidate.owner(), fact, attempt, now));
                            }));
        });
    }

    private Mono<Void> timeOut(ExecutionOwner owner, R2dbcBudgetSettlementService.ExecutionFact fact, Attempt attempt, Instant now) {
        var invocation = fact.invocation();
        var error = new ExecutionError("DISPATCH_QUEUE_TIMEOUT", ExecutionError.Phase.DISPATCH, false, ExecutionError.SideEffect.NONE,
                ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
        var completed = new Invocation(invocation.request(), invocation.requestDigest(), invocation.conversation(), invocation.contextSnapshotId(),
                invocation.replacesInvocationId(), Invocation.State.TIMED_OUT, Math.incrementExact(invocation.version()),
                invocation.activeAttemptId(), null, error, invocation.acceptedAt(), now);
        long nextFence = attempt == null ? fact.nextFence() : Math.incrementExact(fact.nextFence());
        Mono<Void> updateAttempt = attempt == null ? Mono.empty() : executions.saveAttempt(new Attempt(attempt.attemptId(), attempt.invocationId(),
                attempt.attemptNumber(), attempt.workerId(), nextFence, attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()),
                Attempt.State.TIMED_OUT, attempt.dispatch(), attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(),
                error, attempt.createdAt(), now));
        return updateAttempt.then(executions.saveInvocation(completed, nextFence))
                .then(updateQueue(fact.executionId(), true))
                .then(executions.appendEvent(owner, fact, invocation.activeAttemptId(),
                        new ExecutionPayload.Terminal(Invocation.State.TIMED_OUT, null, error), "terminal", Mono.just(now)))
                .then(executions.releaseUnblockedConversation(completed))
                .then(executions.releaseUnsentMedia(owner, completed, attempt, now));
    }

    static boolean safelyRejected(Attempt attempt) {
        return (attempt.state() == Attempt.State.FAILED || attempt.state() == Attempt.State.INTERRUPTED
                || attempt.state() == Attempt.State.CANCELLED || attempt.state() == Attempt.State.TIMED_OUT)
                && attempt.error() != null && attempt.error().certainty() == ExecutionError.Certainty.KNOWN
                && attempt.error().sideEffect() == ExecutionError.SideEffect.NONE;
    }

    Mono<Void> requeue(String executionId) {
        if (!scheduling.enabled()) return Mono.empty();
        return database.sql("""
                        UPDATE arte_ai_outbox SET queue_pending = 1
                        WHERE invocation_key = :id AND kind = 'DISPATCH' AND finished = 0
                        """).bind("id", key(executionId)).then();
    }

    Mono<Void> updateQueue(String executionId, boolean finished) {
        if (!scheduling.enabled()) return Mono.empty();
        return database.sql("""
                        SELECT work_class, space_key, subject_key, queue_reserved FROM arte_ai_outbox WHERE message_key = :id FOR UPDATE
                        """).bind("id", key(executionId, "DISPATCH", "0")).map((row, metadata) ->
                        row.get("queue_reserved", Integer.class) == 0 ? List.<String>of() : queueKeys(
                                row.get("work_class", String.class), row.get("space_key", String.class), row.get("subject_key", String.class)))
                .one().flatMap(keys -> {
                    if (keys.isEmpty()) return Mono.empty();
                    return database.sql("""
                                    SELECT reservations FROM arte_ai_queue_capacity WHERE counter_key IN (:keys)
                                    ORDER BY counter_key FOR UPDATE
                                    """).bind("keys", keys).mapValue(Integer.class).all().collectList()
                            .flatMap(counts -> {
                                require(counts.size() == keys.size() && counts.stream().allMatch(count -> count > 0), INVALID_STATE);
                                return database.sql("""
                                                UPDATE arte_ai_queue_capacity SET reservations = reservations - 1
                                                WHERE reservations > 0 AND counter_key IN (:keys)
                                                """).bind("keys", keys).fetch().rowsUpdated()
                                        .doOnNext(updated -> require(updated == keys.size(), INVALID_STATE)).then();
                            });
                }).then(database.sql("""
                        UPDATE arte_ai_outbox SET queue_pending = 0, queue_reserved = 0,
                            finished = CASE WHEN :finished = 1 THEN 1 ELSE finished END
                        WHERE invocation_key = :id AND kind = 'DISPATCH'
                        """).bind("id", key(executionId)).bind("finished", finished ? 1 : 0).then());
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> validateClaim(OutboxMessage message) {
        Objects.requireNonNull(message, "message");
        return withClaim(message, false, (claim, now) -> Mono.just(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> renewClaim(OutboxMessage message, Duration lease) {
        Objects.requireNonNull(message, "message");
        validLease(lease);
        Mono<StoreOutcome<OutboxMessage>> renewal = withClaim(message, false, (claim, now) -> {
            long expiry = Math.addExact(now, lease.toMillis());
            var renewed = new OutboxMessage(message.messageId(), message.executionId(), message.owner(), message.kind(),
                    message.eventSequence(), message.workerId(), message.fencingToken(), Instant.ofEpochMilli(expiry), message.workClass());
            Mono<Void> saved = saveClaim(message, message.workerId(), expiry);
            if (message.kind() == DISPATCH) {
                saved = saved.then(database.sql("""
                        UPDATE arte_ai_dispatch_permit SET lease_until = :expiry WHERE message_key = :key AND token = :token
                        """).bind("expiry", expiry).bind("key", message.messageId()).bind("token", message.fencingToken()).then());
            }
            Mono<Void> write = saved;
            return renewClassified(message, claim, expiry).flatMap(renewedPermit -> renewedPermit
                    ? write.thenReturn(StoreOutcome.applied(renewed)) : Mono.just(StoreOutcome.rejected(LEASE_LOST)));
        });
        // 到期扫描和续期都会改动许可到期索引。先取固定窗口锁，再锁 Outbox 和许可行。
        return message.kind() == DISPATCH ? transactions.required(() -> lockKey(DISPATCH_LIMIT_LOCK).then(renewal)) : renewal;
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> defer(OutboxMessage message, Duration delay) {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(delay, "delay");
        ContractChecks.require(!delay.isNegative() && delay.compareTo(Duration.ofHours(1)) <= 0, "Invalid dispatch delay");
        return defer(message, now -> Math.addExact(now, delay.toMillis()));
    }

    Mono<StoreOutcome<OutboxMessage>> deferUntil(OutboxMessage message, Instant until) {
        // 向上取整至毫秒，避免下一次领取早于 Attempt 租约结束。
        long due = until.plusNanos(999_999).toEpochMilli();
        return defer(message, now -> Math.max(now, due));
    }

    private Mono<StoreOutcome<OutboxMessage>> defer(OutboxMessage message, LongUnaryOperator due) {
        return withClaim(message, false, (claim, now) -> saveClaim(message, null, due.applyAsLong(now))
                .then(releaseClassified(message))
                .thenReturn(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> acknowledge(OutboxMessage message) {
        Objects.requireNonNull(message, "message");
        return withClaim(message, true, (claim, now) -> database.sql("UPDATE arte_ai_outbox SET delivered = 1 WHERE message_key = :key")
                .bind("key", message.messageId()).then().then(releaseClassified(message)).thenReturn(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<Decision> acquireDispatchPermit(OutboxMessage message, String modelKey, DispatchLimits limits) {
        if (message.kind() != DISPATCH) return Mono.error(AdmissionException.fromStoreRejection(INVALID_STATE));
        String tenant = ContentDigests.key(message.owner().tenantId());
        String user = ContentDigests.key(message.owner().tenantId(), message.owner().subjectId());
        String model = ContentDigests.key(modelKey);
        var limitsByDimension = List.of(
                new Dimension("global", "global", limits.globalConcurrency(), limits.globalRequests()),
                new Dimension("tenant", tenant, limits.tenantConcurrency(), limits.tenantRequests()),
                new Dimension("user", user, limits.userConcurrency(), limits.userRequests()),
                new Dimension("model", model, limits.modelConcurrency(), limits.modelRequests()));
        return transactions.required(() -> lockKey(DISPATCH_LIMIT_LOCK)
                .then(lockClaim(message.messageId())).switchIfEmpty(Mono.error(() -> AdmissionException.fromStoreRejection(NOT_FOUND)))
                .flatMap(claim -> databaseTime().flatMap(now -> {
                    if (!claim.matches(message) || claim.delivered() || claim.expiresAt() <= now) {
                        return Mono.error(AdmissionException.fromStoreRejection(LEASE_LOST));
                    }
                    return validClassified(message, claim, now).filter(Boolean::booleanValue)
                            .switchIfEmpty(Mono.error(() -> AdmissionException.fromStoreRejection(LEASE_LOST)))
                            .then(database.sql("DELETE FROM arte_ai_dispatch_permit WHERE lease_until <= :now").bind("now", now).then())
                            .then(database.sql("SELECT token FROM arte_ai_dispatch_permit WHERE message_key = :key")
                                    .bind("key", message.messageId()).mapValue(Long.class).one())
                            .flatMap(token -> token == message.fencingToken() ? Mono.just(new Decision(true, Duration.ZERO))
                                    : Mono.error(AdmissionException.fromStoreRejection(LEASE_LOST)))
                            .switchIfEmpty(Mono.defer(() -> rateBuckets(limitsByDimension).flatMap(buckets ->
                                    activePermits(tenant, user, model, now)
                                            .map(counts -> limitsByDimension.stream().map(dimension -> window(dimension,
                                                    now, limits.window().toMillis(), buckets.get(dimension.bucketKey()),
                                                    counts.get(dimension.name()))).toList())
                                            .flatMap(windows -> savePermit(message, claim, tenant, user, model, windows)))));
                })));
    }

    @Override
    public Mono<Void> releaseDispatchPermit(OutboxMessage message) {
        // 到期扫描从二级索引找行，按消息释放从主键找行，使用同一把锁避免互等。
        return transactions.required(() -> lockKey(DISPATCH_LIMIT_LOCK).then(database.sql("""
                        DELETE FROM arte_ai_dispatch_permit WHERE message_key = :key AND token = :token
                        """).bind("key", message.messageId()).bind("token", message.fencingToken()).then()));
    }

    private Mono<Map<String, RateBucket>> rateBuckets(List<Dimension> dimensions) {
        return database.sql("SELECT bucket_key, starts_at, requests FROM arte_ai_dispatch_rate WHERE bucket_key IN (:keys)")
                .bind("keys", dimensions.stream().map(Dimension::bucketKey).toList())
                .map((row, metadata) -> new RateBucket(row.get("bucket_key", String.class),
                        row.get("starts_at", Long.class), row.get("requests", Integer.class)))
                .all().collectMap(RateBucket::key);
    }

    private Mono<Map<String, Long>> activePermits(String tenant, String user, String model, long now) {
        // 每个子查询使用原来的并发维度索引，各维度共用同一数据库时间。
        return database.sql("""
                SELECT
                  (SELECT COUNT(*) FROM arte_ai_dispatch_permit WHERE lease_until > :now) AS global_active,
                  (SELECT COUNT(*) FROM arte_ai_dispatch_permit WHERE tenant_key = :tenant AND lease_until > :now) AS tenant_active,
                  (SELECT COUNT(*) FROM arte_ai_dispatch_permit WHERE user_key = :user AND lease_until > :now) AS user_active,
                  (SELECT COUNT(*) FROM arte_ai_dispatch_permit WHERE model_key = :model AND lease_until > :now) AS model_active
                """).bind("now", now).bind("tenant", tenant).bind("user", user).bind("model", model)
                .map((row, metadata) -> Map.of("global", row.get("global_active", Long.class),
                        "tenant", row.get("tenant_active", Long.class), "user", row.get("user_active", Long.class),
                        "model", row.get("model_active", Long.class))).one();
    }

    private Window window(Dimension dimension, long now, long length, RateBucket bucket, long active) {
        String key = dimension.bucketKey();
        long concurrencyDelay = active >= dimension.concurrency() ? 250 : 0;
        if (bucket == null || bucket.startsAt() + length <= now) {
            return new Window(key, now, 0, concurrencyDelay, 0);
        }
        long rateBlockedUntil = bucket.requests() >= dimension.requests() ? bucket.startsAt() + length : 0;
        long delay = Math.max(concurrencyDelay, rateBlockedUntil - now);
        return new Window(key, bucket.startsAt(), bucket.requests(), delay, rateBlockedUntil);
    }

    private Mono<Decision> savePermit(OutboxMessage message, Claim claim, String tenant, String user, String model, List<Window> windows) {
        long delay = windows.stream().mapToLong(Window::delay).max().orElseThrow();
        if (delay > 0) {
            long rateBlockedUntil = windows.stream().mapToLong(Window::rateBlockedUntil).max().orElseThrow();
            return Mono.just(new Decision(false, Duration.ofMillis(delay),
                    rateBlockedUntil == 0 ? null : Instant.ofEpochMilli(rateBlockedUntil)));
        }
        return Flux.fromIterable(windows).concatMap(window -> database.sql("""
                        INSERT INTO arte_ai_dispatch_rate (bucket_key, starts_at, requests) VALUES (:key, :start, :requests)
                        ON DUPLICATE KEY UPDATE starts_at = :start, requests = :requests
                        """).bind("key", window.key()).bind("start", window.startsAt()).bind("requests", Math.incrementExact(window.requests())).then())
                .then(database.sql("""
                        INSERT INTO arte_ai_dispatch_permit (message_key, token, tenant_key, user_key, model_key, lease_until)
                        VALUES (:key, :token, :tenant, :user, :model, :expiry)
                        """).bind("key", message.messageId()).bind("token", message.fencingToken()).bind("tenant", tenant)
                        .bind("user", user).bind("model", model).bind("expiry", claim.expiresAt()).then())
                .thenReturn(new Decision(true, Duration.ZERO));
    }

    private boolean usesClassifiedDispatch(OutboxMessage.Kind kind) {
        return kind == DISPATCH && scheduling.enabled();
    }

    Mono<Void> lockKey(String key) {
        return database.sql("INSERT INTO arte_ai_lock(lock_key) VALUES (:key) ON DUPLICATE KEY UPDATE lock_key = lock_key")
                .bind("key", key).then();
    }

    Mono<Void> requireClaim(OutboxMessage message) {
        return lockClaim(message.messageId()).flatMap(claim -> databaseTime().flatMap(now -> {
                    if (!claim.matches(message) || claim.delivered() || claim.expiresAt() <= now) {
                        return Mono.just(false);
                    }
                    return validClassified(message, claim, now);
                })).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> AdmissionException.fromStoreRejection(LEASE_LOST))).then();
    }

    private Mono<StoreOutcome<OutboxMessage>> withClaim(OutboxMessage message, boolean replayAcknowledged,
                                                       BiFunction<Claim, Long, Mono<StoreOutcome<OutboxMessage>>> work) {
        return transactions.required(() -> lockClaim(message.messageId())
                .<StoreOutcome<OutboxMessage>>flatMap(claim -> {
                    if (!claim.matches(message)) return Mono.just(StoreOutcome.rejected(LEASE_LOST));
                    if (claim.delivered()) {
                        return Mono.just(replayAcknowledged ? StoreOutcome.replayed(message) : StoreOutcome.rejected(LEASE_LOST));
                    }
                    return databaseTime().flatMap(now -> claim.expiresAt() <= now ? Mono.just(StoreOutcome.rejected(LEASE_LOST))
                            : validClassified(message, claim, now).flatMap(valid -> valid
                                    ? work.apply(claim, now) : Mono.just(StoreOutcome.rejected(LEASE_LOST))));
                }).defaultIfEmpty(StoreOutcome.rejected(NOT_FOUND)));
    }

    private Mono<Claim> lockClaim(String id) {
        return database.sql("""
                        SELECT invocation_key, owner_tenant, owner_workspace, owner_subject, kind, sequence_no,
                               worker_id, token, lease_until, delivered, work_class, finished
                        FROM arte_ai_outbox WHERE message_key = :key FOR UPDATE
                        """).bind("key", id)
                .map((row, metadata) -> new Claim(row.get("invocation_key", String.class), owner(row),
                        row.get("kind", String.class), row.get("sequence_no", Long.class), row.get("worker_id", String.class),
                        row.get("token", Long.class), row.get("lease_until", Long.class), row.get("delivered", Integer.class) == 1,
                        row.get("work_class", String.class), row.get("finished", Integer.class) == 1)).one();
    }

    private Mono<Boolean> validClassified(OutboxMessage message, Claim claim, long now) {
        if (!usesClassifiedDispatch(message.kind())) return Mono.just(true);
        if (!message.workClass().name().equals(claim.workClass())) return Mono.just(false);
        if (claim.finished()) return Mono.just(true);
        return database.sql("""
                SELECT message_key, token, work_class, lease_until FROM arte_ai_scheduling_permit WHERE message_key = :key
                """).bind("key", message.messageId()).map((row, metadata) -> message.messageId().equals(row.get("message_key", String.class))
                && message.fencingToken() == row.get("token", Long.class)
                && claim.workClass().equals(row.get("work_class", String.class)) && row.get("lease_until", Long.class) > now)
                .one().defaultIfEmpty(false);
    }

    private Mono<Boolean> renewClassified(OutboxMessage message, Claim claim, long expiry) {
        if (!usesClassifiedDispatch(message.kind())) return Mono.just(true);
        return database.sql("""
                UPDATE arte_ai_scheduling_permit SET lease_until = :expiry WHERE message_key = :key AND token = :token
                """).bind("key", message.messageId()).bind("token", message.fencingToken()).bind("expiry", expiry)
                .fetch().rowsUpdated().map(rows -> rows == 1 || claim.finished());
    }

    private Mono<Void> releaseClassified(OutboxMessage message) {
        return usesClassifiedDispatch(message.kind()) ? releaseClassified(message.messageId(), message.fencingToken()) : Mono.empty();
    }

    private Mono<Void> releaseClassified(String messageKey, long token) {
        return database.sql("DELETE FROM arte_ai_scheduling_permit WHERE message_key = :key AND token = :token")
                .bind("key", messageKey).bind("token", token).then();
    }

    private Mono<Void> saveClaim(OutboxMessage message, String worker, long expiry) {
        var update = database.sql("""
                        UPDATE arte_ai_outbox SET worker_id = :worker, token = :token, lease_until = :expiry WHERE message_key = :key
                        """).bind("token", message.fencingToken()).bind("expiry", expiry).bind("key", message.messageId());
        return (worker == null ? update.bindNull("worker", String.class) : update.bind("worker", worker)).then();
    }

    private Mono<Long> databaseTime() {
        return database.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one();
    }

    private static ExecutionOwner owner(Row row) {
        return new ExecutionOwner(row.get("owner_tenant", String.class), row.get("owner_workspace", String.class),
                row.get("owner_subject", String.class));
    }

    /**
     * 锁定后读取的消息领取身份，用于核验已投递回执及在途租约。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 15:59 ✾
     */
    private record Claim(String invocationKey, ExecutionOwner owner, String kind, long sequence, String worker, long token,
                         long expiresAt, boolean delivered, String workClass, boolean finished) {
        boolean matches(OutboxMessage message) {
            return message.workerId().equals(worker) && message.fencingToken() == token
                    && ContentDigests.key(message.executionId()).equals(invocationKey) && message.owner().equals(owner)
                    && message.kind().name().equals(kind) && message.eventSequence() == sequence;
        }
    }

    /**
     * 一次扫描定位的超时候选，写入前重新锁定调用和派发消息。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:44 ✾
     */
    private record ExpiringDispatch(String messageId, String executionId, ExecutionOwner owner) {
    }

    private record LockedQueueExpiry(long deadline, long token, String workClass) {
    }

    /**
     * 派发许可使用的既有并发维度与限流桶。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:25 ✾
     */
    private record Dimension(String name, String scope, int concurrency, int requests) {
        String bucketKey() {
            return ContentDigests.key("dispatch-rate", name, scope);
        }
    }

    private record RateBucket(String key, long startsAt, int requests) {
    }

    /**
     * 在全局限流锁内计算的固定窗口及本次退避时间。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:25 ✾
     */
    private record Window(String key, long startsAt, int requests, long delay, long rateBlockedUntil) {
    }
}
