package com.arte.app.platform.ai;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.config.NewAiExecutionProperties.DispatchLimits;
import com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ainew.pojo.execution.OutboxMessage;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.spi.persistence.DispatchLimitStore;
import com.arte.ainew.spi.persistence.ExecutionOutboxStore;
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
import java.util.List;
import java.util.Objects;
import java.util.function.LongFunction;

import static com.arte.ainew.pojo.execution.ExecutionCommands.validLease;
import static com.arte.ainew.pojo.execution.OutboxMessage.Kind.DISPATCH;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.LEASE_LOST;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;

/**
 * 使用 R2DBC 领取和确认事件通知及普通派发消息，并管理普通派发的限流许可。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:59 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcExecutionOutboxStore implements ExecutionOutboxStore, DispatchLimitStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final MybatisExecutionPersistence dispatch;
    private final boolean classifiedDispatch;

    public R2dbcExecutionOutboxStore(DatabaseClient database, PublicTransactionRunner transactions,
                                     MybatisExecutionPersistence dispatch, NewAiExecutionProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.dispatch = dispatch;
        this.classifiedDispatch = properties.scheduling().enabled();
    }

    @Override
    public Mono<List<OutboxMessage>> claim(OutboxMessage.Kind kind, String workerId, Duration lease, int limit) {
        Objects.requireNonNull(kind, "kind");
        if (usesClassifiedDispatch(kind)) return dispatch.claim(kind, workerId, lease, limit);
        ContractChecks.id(workerId, "workerId");
        validLease(lease);
        ContractChecks.range(limit, "limit", 1, 256);
        return transactions.required(() -> lockKey(ContentDigests.key("outbox", kind.name()))
                .then(databaseTime()).flatMap(now -> {
                    long expiry = Math.addExact(now, lease.toMillis());
                    return database.sql("""
                                    SELECT message_key, invocation_id, owner_tenant, owner_workspace, owner_subject, sequence_no, token
                                    FROM arte_ai_outbox WHERE kind = :kind AND delivered = 0 AND lease_until <= :now
                                    ORDER BY lease_until, message_key LIMIT :limit FOR UPDATE
                                    """).bind("kind", kind.name()).bind("now", now).bind("limit", limit)
                            .map((row, metadata) -> new OutboxMessage(row.get("message_key", String.class),
                                    row.get("invocation_id", String.class), owner(row), kind, row.get("sequence_no", Long.class),
                                    workerId, Math.incrementExact(row.get("token", Long.class)), Instant.ofEpochMilli(expiry)))
                            .all().collectList()
                            .flatMap(messages -> Flux.fromIterable(messages)
                                    .concatMap(message -> saveClaim(message, workerId, expiry))
                                    .then(Mono.fromSupplier(() -> List.copyOf(messages))));
                }));
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> validateClaim(OutboxMessage message) {
        Objects.requireNonNull(message, "message");
        if (usesClassifiedDispatch(message.kind())) return dispatch.validateClaim(message);
        return withClaim(message, false, now -> Mono.just(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> renewClaim(OutboxMessage message, Duration lease) {
        Objects.requireNonNull(message, "message");
        if (usesClassifiedDispatch(message.kind())) return dispatch.renewClaim(message, lease);
        validLease(lease);
        return withClaim(message, false, now -> {
            long expiry = Math.addExact(now, lease.toMillis());
            var renewed = new OutboxMessage(message.messageId(), message.executionId(), message.owner(), message.kind(),
                    message.eventSequence(), message.workerId(), message.fencingToken(), Instant.ofEpochMilli(expiry), message.workClass());
            Mono<Void> saved = saveClaim(message, message.workerId(), expiry);
            if (message.kind() == DISPATCH) {
                saved = saved.then(database.sql("""
                        UPDATE arte_ai_dispatch_permit SET lease_until = :expiry WHERE message_key = :key AND token = :token
                        """).bind("expiry", expiry).bind("key", message.messageId()).bind("token", message.fencingToken()).then());
            }
            return saved.thenReturn(StoreOutcome.applied(renewed));
        });
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> defer(OutboxMessage message, Duration delay) {
        Objects.requireNonNull(message, "message");
        if (usesClassifiedDispatch(message.kind())) return dispatch.defer(message, delay);
        Objects.requireNonNull(delay, "delay");
        ContractChecks.require(!delay.isNegative() && delay.compareTo(Duration.ofHours(1)) <= 0, "Invalid dispatch delay");
        return withClaim(message, false, now -> saveClaim(message, null, Math.addExact(now, delay.toMillis()))
                .thenReturn(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> acknowledge(OutboxMessage message) {
        Objects.requireNonNull(message, "message");
        if (usesClassifiedDispatch(message.kind())) return dispatch.acknowledge(message);
        return withClaim(message, true, now -> database.sql("UPDATE arte_ai_outbox SET delivered = 1 WHERE message_key = :key")
                .bind("key", message.messageId()).then().thenReturn(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<Decision> acquireDispatchPermit(OutboxMessage message, String modelKey, DispatchLimits limits) {
        if (message.kind() != DISPATCH) return Mono.error(AdmissionException.fromStoreRejection(INVALID_STATE));
        if (classifiedDispatch) return dispatch.acquireDispatchPermit(message, modelKey, limits);
        String tenant = ContentDigests.key(message.owner().tenantId());
        String user = ContentDigests.key(message.owner().tenantId(), message.owner().subjectId());
        String model = ContentDigests.key(modelKey);
        var limitsByDimension = List.of(
                new Dimension("global", "global", limits.globalConcurrency(), limits.globalRequests()),
                new Dimension("tenant", tenant, limits.tenantConcurrency(), limits.tenantRequests()),
                new Dimension("user", user, limits.userConcurrency(), limits.userRequests()),
                new Dimension("model", model, limits.modelConcurrency(), limits.modelRequests()));
        return transactions.required(() -> lockKey(ContentDigests.key("dispatch-limits", "global"))
                .then(lockClaim(message)).switchIfEmpty(Mono.error(() -> AdmissionException.fromStoreRejection(NOT_FOUND)))
                .flatMap(claim -> databaseTime().flatMap(now -> {
                    if (!claim.matches(message) || claim.delivered() || claim.expiresAt() <= now) {
                        return Mono.error(AdmissionException.fromStoreRejection(LEASE_LOST));
                    }
                    return database.sql("DELETE FROM arte_ai_dispatch_permit WHERE lease_until <= :now").bind("now", now).then()
                            .then(database.sql("SELECT token FROM arte_ai_dispatch_permit WHERE message_key = :key")
                                    .bind("key", message.messageId()).mapValue(Long.class).one())
                            .flatMap(token -> token == message.fencingToken() ? Mono.just(new Decision(true, Duration.ZERO))
                                    : Mono.error(AdmissionException.fromStoreRejection(LEASE_LOST)))
                            .switchIfEmpty(Mono.defer(() -> Flux.fromIterable(limitsByDimension)
                                    .concatMap(dimension -> checkLimit(dimension, now, limits.window().toMillis())).collectList()
                                    .flatMap(windows -> savePermit(message, claim, tenant, user, model, windows))));
                })));
    }

    @Override
    public Mono<Void> releaseDispatchPermit(OutboxMessage message) {
        if (usesClassifiedDispatch(message.kind())) return dispatch.releaseDispatchPermit(message);
        return transactions.required(() -> database.sql("DELETE FROM arte_ai_dispatch_permit WHERE message_key = :key AND token = :token")
                .bind("key", message.messageId()).bind("token", message.fencingToken()).then());
    }

    private Mono<Window> checkLimit(Dimension dimension, long now, long length) {
        var active = database.sql("SELECT COUNT(*) FROM arte_ai_dispatch_permit WHERE lease_until > :now"
                        + (dimension.name().equals("global") ? "" : " AND " + dimension.name() + "_key = :scope"))
                .bind("now", now);
        if (!dimension.name().equals("global")) active = active.bind("scope", dimension.scope());
        String key = ContentDigests.key("dispatch-rate", dimension.name(), dimension.scope());
        return active.mapValue(Long.class).one().flatMap(count -> {
            long concurrencyDelay = count >= dimension.concurrency() ? 250 : 0;
            return database.sql("SELECT starts_at, requests FROM arte_ai_dispatch_rate WHERE bucket_key = :key")
                    .bind("key", key).map((row, metadata) -> {
                        long startsAt = row.get("starts_at", Long.class);
                        if (startsAt + length <= now) return new Window(key, now, 0, concurrencyDelay);
                        int requests = row.get("requests", Integer.class);
                        long delay = requests >= dimension.requests() ? Math.max(concurrencyDelay, startsAt + length - now) : concurrencyDelay;
                        return new Window(key, startsAt, requests, delay);
                    }).one().defaultIfEmpty(new Window(key, now, 0, concurrencyDelay));
        });
    }

    private Mono<Decision> savePermit(OutboxMessage message, Claim claim, String tenant, String user, String model, List<Window> windows) {
        long delay = windows.stream().mapToLong(Window::delay).max().orElseThrow();
        if (delay > 0) return Mono.just(new Decision(false, Duration.ofMillis(delay)));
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
        return kind == DISPATCH && classifiedDispatch;
    }

    private Mono<Void> lockKey(String key) {
        return database.sql("INSERT INTO arte_ai_lock(lock_key) VALUES (:key) ON DUPLICATE KEY UPDATE lock_key = lock_key")
                .bind("key", key).then();
    }

    private Mono<StoreOutcome<OutboxMessage>> withClaim(OutboxMessage message, boolean replayAcknowledged,
                                                       LongFunction<Mono<StoreOutcome<OutboxMessage>>> work) {
        return transactions.required(() -> lockClaim(message)
                .<StoreOutcome<OutboxMessage>>flatMap(claim -> {
                    if (!claim.matches(message)) return Mono.just(StoreOutcome.rejected(LEASE_LOST));
                    if (claim.delivered()) {
                        return Mono.just(replayAcknowledged ? StoreOutcome.replayed(message) : StoreOutcome.rejected(LEASE_LOST));
                    }
                    return databaseTime().flatMap(now -> claim.expiresAt() > now
                            ? work.apply(now) : Mono.just(StoreOutcome.rejected(LEASE_LOST)));
                }).defaultIfEmpty(StoreOutcome.rejected(NOT_FOUND)));
    }

    private Mono<Claim> lockClaim(OutboxMessage message) {
        return database.sql("""
                        SELECT invocation_key, owner_tenant, owner_workspace, owner_subject, kind, sequence_no,
                               worker_id, token, lease_until, delivered
                        FROM arte_ai_outbox WHERE message_key = :key FOR UPDATE
                        """).bind("key", message.messageId())
                .map((row, metadata) -> new Claim(row.get("invocation_key", String.class), owner(row),
                        row.get("kind", String.class), row.get("sequence_no", Long.class), row.get("worker_id", String.class),
                        row.get("token", Long.class), row.get("lease_until", Long.class), row.get("delivered", Integer.class) == 1)).one();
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
                         long expiresAt, boolean delivered) {
        boolean matches(OutboxMessage message) {
            return message.workerId().equals(worker) && message.fencingToken() == token
                    && ContentDigests.key(message.executionId()).equals(invocationKey) && message.owner().equals(owner)
                    && message.kind().name().equals(kind) && message.eventSequence() == sequence;
        }
    }

    /**
     * 派发许可使用的既有并发维度与限流桶。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:25 ✾
     */
    private record Dimension(String name, String scope, int concurrency, int requests) {
    }

    /**
     * 在全局限流锁内计算的固定窗口及本次退避时间。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:25 ✾
     */
    private record Window(String key, long startsAt, int requests, long delay) {
    }
}
