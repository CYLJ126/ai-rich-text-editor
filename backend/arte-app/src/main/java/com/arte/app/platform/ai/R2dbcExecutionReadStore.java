package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionReadStore;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 在同一个 R2DBC 只读快照内读取归属范围内的执行、尝试及预算预留。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:22 ✾
 */
@Primary
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class R2dbcExecutionReadStore implements ExecutionReadStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;

    public R2dbcExecutionReadStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
    }

    @Override
    public Mono<List<Snapshot>> snapshots(ExecutionOwner owner, List<String> invocationIds) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.require(!invocationIds.isEmpty() && invocationIds.size() <= 20, "Batch requires 1 to 20 invocation IDs");
        List<String> requested = List.copyOf(invocationIds);
        requested.forEach(id -> ContractChecks.id(id, "invocationId"));
        List<String> keys = requested.stream().distinct().map(CanonicalJson::key).toList();
        String ownerKey = CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        return transactions.readOnly(() -> database.sql("""
                        SELECT workspace_snapshot FROM arte_ai_invocation
                        WHERE owner_key = :owner AND id_key IN (:ids)
                        """)
                .bind("owner", ownerKey).bind("ids", keys).mapValue(String.class).all()
                .map(json -> codec.decode(json, Invocation.class)).collectList()
                .flatMap(invocations -> attempts(invocations).flatMap(attempts ->
                        reservations(attempts).map(reservations -> invocations.stream().map(invocation -> {
                            Attempt attempt = invocation.activeAttemptId() == null ? null : attempts.get(invocation.activeAttemptId());
                            BudgetReservation reservation = attempt == null || attempt.budgetReservationId() == null
                                    ? null : reservations.get(attempt.budgetReservationId());
                            return Snapshot.restore(owner, requested, invocation, attempt, reservation);
                        }).toList()))));
    }

    private Mono<Map<String, Attempt>> attempts(List<Invocation> invocations) {
        List<String> keys = invocations.stream().map(Invocation::activeAttemptId).filter(Objects::nonNull)
                .distinct().map(CanonicalJson::key).toList();
        if (keys.isEmpty()) return Mono.just(Map.of());
        return database.sql("SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key IN (:ids)")
                .bind("ids", keys).mapValue(String.class).all().map(json -> codec.decode(json, Attempt.class))
                .collectMap(Attempt::attemptId);
    }

    private Mono<Map<String, BudgetReservation>> reservations(Map<String, Attempt> attempts) {
        List<String> keys = attempts.values().stream().map(Attempt::budgetReservationId).filter(Objects::nonNull)
                .distinct().map(CanonicalJson::key).toList();
        if (keys.isEmpty()) return Mono.just(Map.of());
        return database.sql("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key IN (:ids)")
                .bind("ids", keys).mapValue(String.class).all().map(json -> codec.decode(json, BudgetReservation.class))
                .collectMap(BudgetReservation::reservationId);
    }
}
