package com.arte.app.platform.ai;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.budget.BudgetSettlement;
import com.arte.ainew.pojo.budget.Reconciliation;
import com.arte.ainew.pojo.conversation.ConversationPage;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.spi.auth.BudgetReconciliationAccess;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ReconciliationStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 通过同库响应式快照读取本人账户的待核对调用及耐久回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 18:53 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class R2dbcReconciliationStore implements ReconciliationStore {
    private static final String PENDING = """
            FROM arte_ai_reservation r JOIN arte_ai_account a ON a.id_key = r.account_key
            JOIN arte_ai_invocation i ON i.id_key = r.invocation_key
            WHERE r.account_key = :account AND a.owner_key = :owner AND i.owner_key = :owner
              AND JSON_UNQUOTE(JSON_EXTRACT(r.workspace_snapshot, '$.body.state')) IN ('RESERVED', 'PENDING_RECONCILIATION')
              AND JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.request.kind')) IN ('GENERATION', 'TOOL')
              AND JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.state'))
                IN ('UNKNOWN', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED')
            """;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcBudgetSettlementService budgets;
    private final ReconciliationStore legacy;

    public R2dbcReconciliationStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                    R2dbcBudgetSettlementService budgets, MybatisExecutionPersistence legacy) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.budgets = budgets;
        this.legacy = legacy;
    }

    @Override
    public Mono<ConversationPage<Reconciliation.Pending>> pendingReconciliations(ExecutionOwner owner, String budgetRef, long current, long size) {
        Objects.requireNonNull(owner);
        ContractChecks.id(budgetRef, "budgetRef");
        ContractChecks.range(current, "current", 1, Long.MAX_VALUE);
        ContractChecks.range(size, "size", 1, 100);
        long offset;
        try {
            offset = Math.multiplyExact(current - 1, size);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Pagination offset exceeds range", overflow);
        }
        return read(() -> budgets.account(owner, budgetRef)
                .switchIfEmpty(Mono.error(() -> AdmissionException.fromStoreRejection(StoreOutcome.Code.OWNER_MISMATCH)))
                .then(pendingRows(owner, budgetRef, offset, size))
                .flatMap(rows -> pendingSince(rows).flatMap(since ->
                        scope(database.sql("SELECT COUNT(*) " + PENDING), owner, budgetRef).mapValue(Long.class).one()
                                .map(total -> new ConversationPage<>(current, size, total, rows.stream()
                                        .map(row -> row.result(since)).toList())))));
    }

    private Mono<List<PendingRow>> pendingRows(ExecutionOwner owner, String budgetRef, long offset, long size) {
        return scope(database.sql("""
                        SELECT r.workspace_snapshot AS reservation, i.workspace_snapshot AS invocation,
                            (SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key = r.attempt_key) AS attempt
                        """ + PENDING + " ORDER BY r.id_key LIMIT :size OFFSET :offset"), owner, budgetRef)
                .bind("size", size).bind("offset", offset).map((row, metadata) -> {
                    var reservation = codec.decode(row.get("reservation", String.class), BudgetReservation.class);
                    var invocation = codec.decode(row.get("invocation", String.class), Invocation.class);
                    var derivedOwner = ExecutionOwners.from(invocation.request().context());
                    String text = row.get("attempt", String.class);
                    var attempt = text == null ? null : codec.decode(text, Attempt.class);
                    if (!owner.equals(derivedOwner) || !budgetRef.equals(reservation.budgetRef())
                            || !invocation.request().context().executionId().equals(reservation.invocationId())
                            || attempt != null && (!attempt.invocationId().equals(reservation.invocationId())
                            || !attempt.attemptId().equals(reservation.attemptId()))) {
                        throw new IllegalStateException("Inconsistent budget reconciliation facts");
                    }
                    return new PendingRow(reservation, invocation, attempt);
                }).all().collectList();
    }

    private Mono<Map<String, Instant>> pendingSince(List<PendingRow> rows) {
        if (rows.isEmpty()) return Mono.just(Map.of());
        var reservations = rows.stream().map(row -> key(row.reservation().reservationId())).toList();
        return database.sql("""
                        SELECT workspace_snapshot FROM arte_ai_settlement
                        WHERE evidence_kind = 'UNKNOWN_COST' AND reservation_key IN (:reservations)
                        """).bind("reservations", reservations).mapValue(String.class).all()
                .map(text -> codec.decode(text, BudgetSettlement.class))
                .filter(settlement -> settlement.state() == BudgetSettlement.State.PENDING_RECONCILIATION)
                .collect(HashMap<String, Instant>::new, (values, settlement) ->
                        values.merge(settlement.reservationId(), settlement.recordedAt(),
                                (left, right) -> left.isBefore(right) ? left : right))
                .map(Map::copyOf);
    }

    @Override
    public Mono<Reconciliation.Receipt> reconciliationReceipt(ExecutionOwner owner, String invocationId, String receiptKey) {
        Objects.requireNonNull(owner);
        ContractChecks.id(invocationId, "invocationId");
        ContractChecks.id(receiptKey, "receiptKey");
        return read(() -> database.sql("""
                        SELECT i.workspace_snapshot AS invocation, o.result_snapshot AS receipt FROM arte_ai_invocation i
                        JOIN arte_ai_operation o ON o.invocation_key = i.id_key
                        WHERE i.id_key = :id AND i.owner_key = :owner AND o.operation_key = :operation
                        """).bind("id", key(invocationId)).bind("owner", ownerKey(owner)).bind("operation", key("manual-bill", receiptKey))
                .map((row, metadata) -> {
                    var invocation = codec.decode(row.get("invocation", String.class), Invocation.class);
                    var receipt = codec.decode(row.get("receipt", String.class), Reconciliation.Receipt.class);
                    if (!ExecutionOwners.from(invocation.request().context()).equals(owner)
                            || !invocation.request().context().executionId().equals(invocationId)
                            || !receipt.invocationId().equals(invocationId) || !receipt.key().equals(receiptKey)
                            || receipt.targetOwner() != null && !receipt.targetOwner().equals(owner)) {
                        throw new IllegalStateException("Inconsistent reconciliation receipt");
                    }
                    return receipt;
                }).one());
    }

    @Override
    public Mono<StoreOutcome<Reconciliation.Receipt>> confirmReconciliation(Reconciliation.Confirm command) {
        return legacyTransaction(() -> legacy.confirmReconciliation(command));
    }

    @Override
    public Mono<StoreOutcome<Reconciliation.Receipt>> confirmReconciliation(Reconciliation.Confirm command, BudgetReconciliationAccess.Permit permit) {
        return legacyTransaction(() -> legacy.confirmReconciliation(command, permit));
    }

    @Override
    public Mono<ConversationPage<Reconciliation.Pending>> pendingReconciliations(BudgetReconciliationAccess.Permit permit, long current, long size) {
        return legacyTransaction(() -> legacy.pendingReconciliations(permit, current, size));
    }

    @Override
    public Mono<Reconciliation.Receipt> reconciliationReceipt(BudgetReconciliationAccess.Permit permit, String invocationId, String receiptKey) {
        return legacyTransaction(() -> legacy.reconciliationReceipt(permit, invocationId, receiptKey));
    }

    private <T> Mono<T> read(Supplier<Mono<T>> work) {
        return transactions.isTransactionActive().flatMap(active -> active ? Mono.defer(work) : transactions.readOnly(work));
    }

    private <T> Mono<T> legacyTransaction(Supplier<Mono<T>> work) {
        return transactions.isTransactionActive().flatMap(active -> active
                ? Mono.error(new IllegalStateException("Legacy reconciliation requires its own transaction boundary"))
                : Mono.defer(work));
    }

    private static DatabaseClient.GenericExecuteSpec scope(DatabaseClient.GenericExecuteSpec statement, ExecutionOwner owner, String budgetRef) {
        return statement.bind("owner", ownerKey(owner)).bind("account", key(budgetRef));
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 当前只读快照内的预留、调用及可选 Attempt。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:53 ✾
     */
    private record PendingRow(BudgetReservation reservation, Invocation invocation, Attempt attempt) {
        Reconciliation.Pending result(Map<String, Instant> pendingSince) {
            return new Reconciliation.Pending(reservation.invocationId(),
                    invocation.conversation() == null ? null : invocation.conversation().conversationId(),
                    invocation.state(), invocation.version(), reservation.reservationId(), reservation.version(), reservation.budgetRef(),
                    reservation.reserved(), attempt == null ? null : attempt.remoteRequestId(), invocation.acceptedAt(),
                    pendingSince.getOrDefault(reservation.reservationId(), invocation.updatedAt()));
        }
    }
}
