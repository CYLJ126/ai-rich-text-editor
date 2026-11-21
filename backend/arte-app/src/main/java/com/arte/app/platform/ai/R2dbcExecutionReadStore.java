package com.arte.app.platform.ai;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionReadStore;
import com.arte.ainew.spi.persistence.ExecutionLookupStore;
import com.arte.ainew.spi.persistence.ContextSnapshotReader;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolExecutionSnapshotReader;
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
public final class R2dbcExecutionReadStore implements ExecutionReadStore, ExecutionLookupStore, ContextSnapshotReader, ToolExecutionSnapshotReader {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;

    public R2dbcExecutionReadStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
    }

    @Override
    public Mono<Invocation> find(ExecutionOwner owner, String invocationId) {
        return find(owner, invocationId, false);
    }

    @Override
    public Mono<Invocation> lockInvocation(ExecutionOwner owner, String invocationId) {
        return transactions.requireWritable().then(Mono.defer(() -> find(owner, invocationId, true)));
    }

    private Mono<Invocation> find(ExecutionOwner owner, String invocationId, boolean lock) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(invocationId, "invocationId");
        return database.sql("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :invocation AND owner_key = :owner"
                        + (lock ? " FOR UPDATE" : ""))
                .bind("invocation", CanonicalJson.key(invocationId)).bind("owner", ownerKey(owner)).mapValue(String.class).one()
                .map(payload -> currentInvocation(payload, owner, invocationId));
    }

    @Override
    public Mono<ToolExecutionSnapshot> snapshot(ExecutionOwner owner, String invocationId) {
        return toolSnapshot(owner, invocationId, false);
    }

    Mono<ToolExecutionSnapshot> toolSnapshot(ExecutionOwner owner, String invocationId, boolean lock) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(invocationId, "invocationId");
        return database.sql("""
                        SELECT s.binding_key, s.idempotency_key, s.request_digest, s.submission_digest, s.payload_digest, s.snapshot,
                            i.workspace_snapshot AS invocation FROM arte_ai_tool_execution_snapshot s
                        LEFT JOIN arte_ai_invocation i ON i.id_key = s.invocation_key
                        WHERE s.invocation_key = :id AND s.owner_key = :owner
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", CanonicalJson.key(invocationId)).bind("owner", ownerKey(owner)).map((row, metadata) -> {
                    var payload = row.get("snapshot", String.class);
                    if (!CanonicalJson.sha256(payload).equals(row.get("payload_digest", String.class))) {
                        throw new IllegalStateException("Tool snapshot bytes are corrupt");
                    }
                    var snapshot = codec.decode(payload, ToolExecutionSnapshot.class);
                    var invocation = currentInvocation(Objects.requireNonNull(row.get("invocation", String.class),
                            "Tool snapshot invocation is missing"), owner, invocationId);
                    var request = snapshot.request();
                    if (!request.equals(invocation.request()) || !snapshot.requestDigest().equals(invocation.requestDigest())
                            || !CanonicalJson.key(snapshot.input().bindingId()).equals(row.get("binding_key", String.class))
                            || !CanonicalJson.key(request.context().idempotencyKey()).equals(row.get("idempotency_key", String.class))
                            || !snapshot.requestDigest().equals(row.get("request_digest", String.class))
                            || !snapshot.submissionDigest().equals(row.get("submission_digest", String.class))) {
                        throw new IllegalStateException("Tool snapshot metadata mismatch");
                    }
                    return snapshot;
                }).one();
    }

    @Override
    public Mono<Attempt> findAttempt(ExecutionOwner owner, String invocationId, String attemptId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(invocationId, "invocationId");
        ContractChecks.id(attemptId, "attemptId");
        return database.sql("""
                        SELECT i.workspace_snapshot AS invocation, a.workspace_snapshot AS attempt FROM arte_ai_attempt a
                        JOIN arte_ai_invocation i ON i.id_key = a.invocation_key
                        WHERE i.id_key = :invocation AND i.owner_key = :owner AND a.id_key = :attempt
                        """).bind("invocation", CanonicalJson.key(invocationId)).bind("owner", ownerKey(owner))
                .bind("attempt", CanonicalJson.key(attemptId)).map((row, metadata) -> {
                    currentInvocation(row.get("invocation", String.class), owner, invocationId);
                    var attempt = codec.decode(row.get("attempt", String.class), Attempt.class);
                    if (!attempt.invocationId().equals(invocationId) || !attempt.attemptId().equals(attemptId))
                        throw new IllegalStateException("Attempt key or invocation mismatch");
                    return attempt;
                }).one();
    }

    private Invocation currentInvocation(String payload, ExecutionOwner owner, String invocationId) {
        var invocation = codec.decode(payload, Invocation.class);
        var context = invocation.request().context();
        if (!invocationId.equals(context.executionId()) || !owner.equals(ExecutionOwners.from(context)))
            throw new IllegalStateException("Invocation key or ownership mismatch");
        return invocation;
    }

    private static String ownerKey(ExecutionOwner owner) {
        return CanonicalJson.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    @Override
    public Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(invocationId, "invocationId");
        return database.sql("""
                        SELECT i.workspace_snapshot, o.operation_key FROM arte_ai_invocation i
                        LEFT JOIN arte_ai_operation o ON o.invocation_key = i.id_key AND o.operation_key = :cancel
                        WHERE i.id_key = :invocation AND i.owner_key = :owner
                        """).bind("cancel", CanonicalJson.key("control-cancel-requested", "v1"))
                .bind("invocation", CanonicalJson.key(invocationId)).bind("owner", ownerKey(owner)).map((row, metadata) -> {
                    currentInvocation(row.get("workspace_snapshot", String.class), owner, invocationId);
                    return row.get("operation_key", String.class) != null;
                }).one().defaultIfEmpty(false);
    }

    @Override
    public Mono<ContextSnapshot> findSnapshot(ExecutionOwner owner, String snapshotId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(snapshotId, "snapshotId");
        String ownerKey = ownerKey(owner);
        return database.sql("""
                        SELECT payload_digest, workspace_snapshot FROM arte_ai_context_snapshot
                        WHERE id_key = :id AND owner_key = :owner
                        """).bind("id", CanonicalJson.key(ownerKey, snapshotId)).bind("owner", ownerKey).map((row, metadata) -> {
                    String payload = row.get("workspace_snapshot", String.class);
                    if (!CanonicalJson.sha256(payload).equals(row.get("payload_digest", String.class)))
                        throw new IllegalStateException("Context snapshot integrity verification failed");
                    var snapshot = codec.decode(payload, ContextSnapshot.class);
                    if (!snapshotId.equals(snapshot.snapshotId())) throw new IllegalStateException("Snapshot identity mismatch");
                    return snapshot;
                }).one();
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
