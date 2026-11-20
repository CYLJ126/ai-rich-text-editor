package com.arte.app.platform.ai;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.PreparedActionTicketStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static com.arte.ainew.spi.persistence.PreparedActionTicketStore.ownerHash;
import static com.arte.ainew.spi.persistence.PreparedActionTicketStore.operationHash;
import static com.arte.core.enums.ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID;
import static com.arte.core.enums.ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT;

/**
 * 使用 R2DBC 保存动作准备凭证，成对试用的两个凭证同时提交。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 02:51 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-action.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcPreparedActionTicketStore implements PreparedActionTicketStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final Clock clock;

    public R2dbcPreparedActionTicketStore(DatabaseClient database, PublicTransactionRunner transactions,
                                          ExecutionRecordCodec codec, @Qualifier("newAiClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.clock = clock;
    }

    @Override
    public Mono<Void> save(ExecutionOwner owner, Instant expiry, List<Pending> previews) {
        List<Pending> pending = List.copyOf(previews);
        return transactions.required(() -> Flux.fromIterable(pending).concatMap(item -> {
            var now = clock.instant();
            if (!expiry.isAfter(now)) return Mono.error(new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID));
            return database.sql("""
                            DELETE FROM arte_ai_action_preparation WHERE operation_hash IS NULL AND expires_ms <= :now
                            ORDER BY expires_ms, prepare_id LIMIT 32
                            """).bind("now", now.toEpochMilli()).then()
                    .then(database.sql("""
                            INSERT INTO arte_ai_action_preparation (prepare_id, owner_hash, expires_ms, plan_json, snapshot_json)
                            VALUES (:id, :owner, :expires, :plan, :snapshot)
                            """).bind("id", item.snapshot().snapshotId()).bind("owner", ownerHash(owner)).bind("expires", expiry.toEpochMilli())
                            .bind("plan", JSON.writeValueAsString(item.plan())).bind("snapshot", codec.encode(item.snapshot())).fetch().rowsUpdated()
                            .filter(count -> count == 1).switchIfEmpty(Mono.error(new IllegalStateException("Action preparation was not inserted"))));
        }, 1).then());
    }

    @Override
    public Mono<Ticket> find(ExecutionOwner owner, String prepareId) {
        return database.sql("""
                SELECT expires_ms, plan_json, operation_hash, snapshot_json
                FROM arte_ai_action_preparation WHERE prepare_id = :id AND owner_hash = :owner
                """).bind("id", prepareId).bind("owner", ownerHash(owner)).map((row, metadata) -> {
            String encoded = row.get("snapshot_json", String.class);
            return new Ticket(JSON.readValue(row.get("plan_json", String.class), Plan.class), Instant.ofEpochMilli(row.get("expires_ms", Long.class)),
                    row.get("operation_hash", String.class), encoded == null ? null : codec.decode(encoded, ContextSnapshot.class));
        }).one();
    }

    @Override
    public Mono<Void> claim(ExecutionOwner owner, String prepareId, String operationKey) {
        String ownerKey = ownerHash(owner);
        return transactions.requireWritable().then(database.sql("""
                        SELECT expires_ms, operation_hash FROM arte_ai_action_preparation
                        WHERE prepare_id = :id AND owner_hash = :owner FOR UPDATE
                        """).bind("id", prepareId).bind("owner", ownerKey).map((row, metadata) -> {
                    if (row.get("operation_hash", String.class) != null) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
                    if (!Instant.ofEpochMilli(row.get("expires_ms", Long.class)).isAfter(clock.instant())) {
                        throw new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID);
                    }
                    return prepareId;
                }).one().switchIfEmpty(Mono.error(() -> new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID))))
                .then(database.sql("""
                        UPDATE arte_ai_action_preparation SET operation_hash = :operation, snapshot_json = NULL
                        WHERE prepare_id = :id AND owner_hash = :owner AND operation_hash IS NULL
                        """).bind("operation", operationHash(operationKey)).bind("id", prepareId).bind("owner", ownerKey)
                        .fetch().rowsUpdated().filter(count -> count == 1)
                        .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_IDEMPOTENCY_CONFLICT)))).then();
    }
}
