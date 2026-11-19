package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ainew.pojo.execution.OutboxMessage;
import com.arte.ainew.pojo.execution.StoreOutcome;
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
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.LEASE_LOST;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;

/**
 * 以 R2DBC 消费执行事件和工具聊天事件的 Outbox，派发许可随派发事务迁移。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:59 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcExecutionOutboxStore implements ExecutionOutboxStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final MybatisExecutionPersistence dispatch;

    public R2dbcExecutionOutboxStore(DatabaseClient database, PublicTransactionRunner transactions,
                                     MybatisExecutionPersistence dispatch) {
        this.database = database;
        this.transactions = transactions;
        this.dispatch = dispatch;
    }

    @Override
    public Mono<List<OutboxMessage>> claim(OutboxMessage.Kind kind, String workerId, Duration lease, int limit) {
        Objects.requireNonNull(kind, "kind");
        if (kind == DISPATCH) return dispatch.claim(kind, workerId, lease, limit);
        ContractChecks.id(workerId, "workerId");
        validLease(lease);
        ContractChecks.range(limit, "limit", 1, 256);
        return transactions.required(() -> database.sql("""
                        INSERT INTO arte_ai_lock(lock_key) VALUES (:key) ON DUPLICATE KEY UPDATE lock_key = lock_key
                        """).bind("key", ContentDigests.key("outbox", kind.name())).then()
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
        if (message.kind() == DISPATCH) return dispatch.validateClaim(message);
        return withClaim(message, false, now -> Mono.just(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> renewClaim(OutboxMessage message, Duration lease) {
        Objects.requireNonNull(message, "message");
        if (message.kind() == DISPATCH) return dispatch.renewClaim(message, lease);
        validLease(lease);
        return withClaim(message, false, now -> {
            long expiry = Math.addExact(now, lease.toMillis());
            var renewed = new OutboxMessage(message.messageId(), message.executionId(), message.owner(), message.kind(),
                    message.eventSequence(), message.workerId(), message.fencingToken(), Instant.ofEpochMilli(expiry), message.workClass());
            return saveClaim(message, message.workerId(), expiry).thenReturn(StoreOutcome.applied(renewed));
        });
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> defer(OutboxMessage message, Duration delay) {
        Objects.requireNonNull(message, "message");
        if (message.kind() == DISPATCH) return dispatch.defer(message, delay);
        Objects.requireNonNull(delay, "delay");
        ContractChecks.require(!delay.isNegative() && delay.compareTo(Duration.ofHours(1)) <= 0, "Invalid dispatch delay");
        return withClaim(message, false, now -> saveClaim(message, null, Math.addExact(now, delay.toMillis()))
                .thenReturn(StoreOutcome.applied(message)));
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> acknowledge(OutboxMessage message) {
        Objects.requireNonNull(message, "message");
        if (message.kind() == DISPATCH) return dispatch.acknowledge(message);
        return withClaim(message, true, now -> database.sql("UPDATE arte_ai_outbox SET delivered = 1 WHERE message_key = :key")
                .bind("key", message.messageId()).then().thenReturn(StoreOutcome.applied(message)));
    }

    private Mono<StoreOutcome<OutboxMessage>> withClaim(OutboxMessage message, boolean replayAcknowledged,
                                                       LongFunction<Mono<StoreOutcome<OutboxMessage>>> work) {
        return transactions.required(() -> database.sql("""
                        SELECT invocation_key, owner_tenant, owner_workspace, owner_subject, kind, sequence_no,
                               worker_id, token, lease_until, delivered
                        FROM arte_ai_outbox WHERE message_key = :key FOR UPDATE
                        """).bind("key", message.messageId())
                .map((row, metadata) -> new Claim(row.get("invocation_key", String.class), owner(row),
                        row.get("kind", String.class), row.get("sequence_no", Long.class), row.get("worker_id", String.class),
                        row.get("token", Long.class), row.get("lease_until", Long.class), row.get("delivered", Integer.class) == 1)).one()
                .<StoreOutcome<OutboxMessage>>flatMap(claim -> {
                    if (!claim.matches(message)) return Mono.just(StoreOutcome.rejected(LEASE_LOST));
                    if (claim.delivered()) {
                        return Mono.just(replayAcknowledged ? StoreOutcome.replayed(message) : StoreOutcome.rejected(LEASE_LOST));
                    }
                    return databaseTime().flatMap(now -> claim.expiresAt() > now
                            ? work.apply(now) : Mono.just(StoreOutcome.rejected(LEASE_LOST)));
                }).defaultIfEmpty(StoreOutcome.rejected(NOT_FOUND)));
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
}
