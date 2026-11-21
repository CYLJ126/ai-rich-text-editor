package com.arte.app.platform.ai;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.budget.BudgetSettlement;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolCharge;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.ainew.pojo.tool.ToolObservation;
import com.arte.ainew.pojo.tool.ToolObservationMetadata;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolObservationStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.ainew.serialization.CanonicalJson.sha256;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toMap;

/**
 * 响应式扫描工具执行投影，并在同一只读快照批量复核调用、尝试、审批和账本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 15:26 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcToolObservationStore implements ToolObservationStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;

    public R2dbcToolObservationStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
    }

    @Override
    public Mono<Scan> scan(ExecutionOwner owner, ToolObservation.Query query, Position after, int limit) {
        ContractChecks.range(limit, "scan limit", 1, ToolObservation.STATISTICS_SCAN_LIMIT);
        String ownerKey = ownerKey(owner);
        String binding = query.bindingId() == null ? "" : " AND binding_key = :binding";
        String cursor = after == null ? "" : " AND (accepted_at < :after OR (accepted_at = :after AND invocation_key < :key))";
        var statement = database.sql("""
                        SELECT invocation_key, accepted_at, observation, observation_digest FROM arte_ai_tool_execution_snapshot
                        WHERE owner_key = :owner AND accepted_at >= :from AND accepted_at < :until
                        """ + binding + cursor + " ORDER BY accepted_at DESC, invocation_key DESC LIMIT :limit")
                .bind("owner", ownerKey).bind("from", query.from().toEpochMilli()).bind("until", query.until().toEpochMilli())
                .bind("limit", limit + 1);
        if (query.bindingId() != null) statement = statement.bind("binding", key(query.bindingId()));
        if (after != null) statement = statement.bind("after", after.acceptedAt()).bind("key", after.key());
        var rows = statement.map((row, metadata) -> new Projection(row.get("invocation_key", String.class), row.get("accepted_at", Long.class),
                row.get("observation", String.class), row.get("observation_digest", String.class))).all();
        return transactions.readOnly(() -> rows.collectList().flatMap(candidates -> database.sql("""
                        SELECT invocation_key FROM arte_ai_tool_execution_snapshot WHERE owner_key = :owner AND accepted_at = 0 LIMIT 1
                        """).bind("owner", ownerKey).mapValue(String.class).one().hasElement()
                .map(incomplete -> new Scan(candidates.stream().limit(limit).map(R2dbcToolObservationStore::candidate).toList(),
                        candidates.size() > limit, incomplete))));
    }

    private static Candidate candidate(Projection row) {
        String payload = row.payload();
        require(payload != null && sha256(payload).equals(row.digest()));
        ToolObservationMetadata metadata;
        try {
            metadata = ToolObservationMetadata.decode(payload);
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("Tool observation projection is invalid", invalid);
        }
        require(key(metadata.invocationId()).equals(row.invocationKey()));
        return new Candidate(row.invocationKey(), row.acceptedAt(), metadata);
    }

    @Override
    public Mono<List<Entry>> load(ExecutionOwner owner, List<Candidate> candidates) {
        var requested = List.copyOf(candidates);
        ContractChecks.range(requested.size(), "observation batch", 1, 20);
        List<String> ids = requested.stream().map(Candidate::key).toList();
        return transactions.readOnly(() -> invocations(owner, ids).flatMap(invocations -> attempts(owner, ids)
                .flatMap(attempts -> ledger(owner, ids, attempts).flatMap(ledger -> approvals(owner, ids).map(approvals -> {
                    require(attempts.stream().allMatch(a -> invocations.containsKey(a.invocationId()))
                            && approvals.keySet().stream().allMatch(invocations::containsKey));
                    var attemptGroups = attempts.stream().collect(groupingBy(Attempt::invocationId));
                    return requested.stream().map(candidate -> entry(candidate, invocations, attemptGroups, ledger, approvals)).toList();
                })))));
    }

    private Mono<Map<String, Invocation>> invocations(ExecutionOwner owner, List<String> ids) {
        return database.sql("""
                SELECT id_key, workspace_snapshot FROM arte_ai_invocation WHERE owner_key = :owner AND id_key IN (:ids)
                """).bind("owner", ownerKey(owner)).bind("ids", ids).map((row, metadata) -> {
            var invocation = codec.decode(row.get("workspace_snapshot", String.class), Invocation.class);
            var context = invocation.request().context();
            require(key(context.executionId()).equals(row.get("id_key", String.class)) && ExecutionOwners.from(context).equals(owner)
                    && invocation.request().kind() == CapabilityDescriptor.Kind.TOOL);
            return invocation;
        }).all().collectList().map(values -> values.stream().collect(toMap(value -> value.request().context().executionId(), Function.identity())));
    }

    private Mono<List<Attempt>> attempts(ExecutionOwner owner, List<String> ids) {
        return database.sql("""
                SELECT a.id_key, a.invocation_key, a.workspace_snapshot FROM arte_ai_attempt a
                JOIN arte_ai_invocation i ON i.id_key = a.invocation_key
                WHERE i.owner_key = :owner AND a.invocation_key IN (:ids) ORDER BY a.invocation_key, a.attempt_number LIMIT 201
                """).bind("owner", ownerKey(owner)).bind("ids", ids).map((row, metadata) -> {
            var attempt = codec.decode(row.get("workspace_snapshot", String.class), Attempt.class);
            require(key(attempt.attemptId()).equals(row.get("id_key", String.class))
                    && key(attempt.invocationId()).equals(row.get("invocation_key", String.class)));
            return attempt;
        }).all().collectList().doOnNext(values -> require(values.size() <= ids.size() * 10));
    }

    private Mono<Map<String, ToolApproval>> approvals(ExecutionOwner owner, List<String> ids) {
        return database.sql("""
                SELECT invocation_key, snapshot FROM arte_ai_tool_approval WHERE owner_key = :owner AND invocation_key IN (:ids)
                """).bind("owner", ownerKey(owner)).bind("ids", ids).map((row, metadata) -> {
            var approval = codec.decode(row.get("snapshot", String.class), ToolApproval.class);
            require(approval.owner().equals(owner) && key(approval.invocationId()).equals(row.get("invocation_key", String.class)));
            return approval;
        }).all().collectList().map(values -> values.stream().collect(toMap(ToolApproval::invocationId, Function.identity())));
    }

    private Mono<Ledger> ledger(ExecutionOwner owner, List<String> ids, List<Attempt> attempts) {
        var reservationKeys = attempts.stream().map(Attempt::budgetReservationId).filter(Objects::nonNull).distinct()
                .map(value -> key(value)).toList();
        if (reservationKeys.isEmpty()) return Mono.just(new Ledger(Map.of(), Map.of(), Map.of()));
        return reservations(reservationKeys).flatMap(reservations -> settlements(reservationKeys, reservations)
                .flatMap(settlements -> bills(owner, ids, attempts).map(bills -> new Ledger(reservations, settlements, bills))));
    }

    private Mono<Map<String, BudgetReservation>> reservations(List<String> ids) {
        return database.sql("""
                SELECT id_key, invocation_key, attempt_key, workspace_snapshot FROM arte_ai_reservation WHERE id_key IN (:ids)
                """).bind("ids", ids).map((row, metadata) -> {
            var value = codec.decode(row.get("workspace_snapshot", String.class), BudgetReservation.class);
            require(key(value.reservationId()).equals(row.get("id_key", String.class))
                    && key(value.invocationId()).equals(row.get("invocation_key", String.class))
                    && key(value.attemptId()).equals(row.get("attempt_key", String.class)));
            return value;
        }).all().collectList().map(values -> values.stream().collect(toMap(BudgetReservation::reservationId, Function.identity())));
    }

    private Mono<Map<String, BudgetSettlement>> settlements(List<String> ids, Map<String, BudgetReservation> reservations) {
        return database.sql("""
                SELECT reservation_key, workspace_snapshot FROM arte_ai_settlement WHERE reservation_key IN (:ids) LIMIT 2001
                """).bind("ids", ids).map((row, metadata) -> {
            var settlement = codec.decode(row.get("workspace_snapshot", String.class), BudgetSettlement.class);
            require(reservations.containsKey(settlement.reservationId())
                    && key(settlement.reservationId()).equals(row.get("reservation_key", String.class)));
            return settlement;
        }).all().collectList().map(values -> {
            require(values.size() <= 2000);
            var result = new HashMap<String, BudgetSettlement>();
            for (var value : values) {
                if (value.state() == BudgetSettlement.State.PENDING_RECONCILIATION) continue;
                var prior = result.putIfAbsent(value.reservationId(), value);
                require(prior == null || prior.state() == value.state() && prior.charge().equals(value.charge()));
            }
            return Map.copyOf(result);
        });
    }

    private Mono<Map<String, ToolCharge>> bills(ExecutionOwner owner, List<String> ids, List<Attempt> attempts) {
        var byKey = attempts.stream().collect(toMap(attempt -> key(attempt.attemptId()), Function.identity()));
        return database.sql("""
                SELECT invocation_key, attempt_key, payload_digest, charge_snapshot FROM arte_ai_tool_bill
                WHERE owner_key = :owner AND invocation_key IN (:ids)
                """).bind("owner", ownerKey(owner)).bind("ids", ids).map((row, metadata) -> {
            var attempt = byKey.get(row.get("attempt_key", String.class));
            String payload = row.get("charge_snapshot", String.class);
            require(attempt != null && key(attempt.invocationId()).equals(row.get("invocation_key", String.class))
                    && sha256(payload).equals(row.get("payload_digest", String.class)));
            return Map.entry(attempt.attemptId(), codec.decode(payload, ToolCharge.class));
        }).all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private static Entry entry(Candidate candidate, Map<String, Invocation> invocations, Map<String, List<Attempt>> attempts,
                               Ledger ledger, Map<String, ToolApproval> approvals) {
        var metadata = candidate.metadata();
        String id = metadata.invocationId();
        var invocation = invocations.get(id);
        require(invocation != null);
        var input = (ToolInvocation) invocation.request().input();
        require(input.tool().id().equals(metadata.toolId()) && input.tool().version().equals(metadata.toolVersion())
                && invocation.request().binding().id().equals(metadata.bindingId()) && invocation.acceptedAt().toEpochMilli() == candidate.acceptedAt()
                && ("CHARGE".equals(metadata.billingMode()) == (invocation.request().context().budgetRef() != null)));
        var actual = attempts.getOrDefault(id, List.of());
        require(actual.size() <= 10 && (invocation.activeAttemptId() == null
                || actual.stream().anyMatch(attempt -> attempt.attemptId().equals(invocation.activeAttemptId()))));
        var reservations = new HashMap<String, BudgetReservation>();
        var charges = new HashMap<String, ToolCharge>();
        var settlements = new HashMap<String, BudgetSettlement>();
        for (var attempt : actual) {
            var reservationId = attempt.budgetReservationId();
            if (reservationId != null) {
                var reservation = Objects.requireNonNull(ledger.reservations().get(reservationId), "Tool reservation missing");
                require(reservation.invocationId().equals(id) && reservation.attemptId().equals(attempt.attemptId()));
                reservations.put(reservationId, reservation);
                var settlement = ledger.settlements().get(reservationId);
                if (settlement != null) settlements.put(reservationId, settlement);
            }
            var charge = ledger.charges().get(attempt.attemptId());
            if (charge != null) charges.put(attempt.attemptId(), charge);
        }
        return new Entry(candidate, invocation, List.copyOf(actual), Map.copyOf(reservations), Map.copyOf(charges),
                Map.copyOf(settlements), approvals.get(id));
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Tool observation integrity mismatch");
    }

    /**
     * 用于分页扫描的小型投影，只校验本页实际返回的行。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 15:26 ✾
     */
    private record Projection(String invocationKey, long acceptedAt, String payload, String digest) {}

    /**
     * 同一数据库快照中的工具预算预留、结算及账单。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 15:26 ✾
     */
    private record Ledger(Map<String, BudgetReservation> reservations, Map<String, BudgetSettlement> settlements,
                          Map<String, ToolCharge> charges) {}
}
