package com.arte.app.platform.ai;

import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.BudgetSettlement;
import com.arte.ainew.pojo.budget.Reconciliation;
import com.arte.ainew.pojo.conversation.ConversationPage;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.spi.auth.BudgetReconciliationAccess;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ReconciliationStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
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
import java.util.Optional;
import java.util.function.Supplier;

import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 使用 R2DBC 读取待核对调用、核验原账单及原子保存结算和审计。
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
    private final ObjectProvider<R2dbcBudgetReviewAuthorization> reviewAuthorization;

    public R2dbcReconciliationStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                    R2dbcBudgetSettlementService budgets, MybatisExecutionPersistence legacy,
                                    ObjectProvider<R2dbcBudgetReviewAuthorization> reviewAuthorization) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.budgets = budgets;
        this.legacy = legacy;
        this.reviewAuthorization = reviewAuthorization;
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
        return confirmTransaction(() -> {
            require(command.owner().subjectId().equals(command.reviewer().subjectId()), OWNER_MISMATCH);
            return budgets.lockInvocation(command.owner(), command.invocationId()).flatMap(fact ->
                    activeAttempt(fact.invocation()).flatMap(attempt -> confirm(command, fact, attempt, "self:ai:budget:admin")));
        });
    }

    @Override
    public Mono<StoreOutcome<Reconciliation.Receipt>> confirmReconciliation(Reconciliation.Confirm command, BudgetReconciliationAccess.Permit permit) {
        var authorization = reviewAuthorization.getIfAvailable();
        var actor = permit.actorContext();
        if (authorization == null || actor.isEmpty()) return legacyTransaction(() -> legacy.confirmReconciliation(command, permit));
        var context = actor.get();
        return confirmTransaction(() -> {
            require(permit.allowsConfirmation(), INVALID_STATE);
            require(permit.account().owner().equals(command.owner()) && permit.account().budgetRef().equals(command.budgetRef())
                    && context.authorization().principal().equals(command.reviewer()), OWNER_MISMATCH);
            return authorization.lockScope(permit, context).flatMap(scope -> budgets.lockInvocation(command.owner(), command.invocationId())
                    .flatMap(fact -> activeAttempt(fact.invocation()).flatMap(attempt ->
                            authorization.requireCurrent(permit, context, scope, true)
                                    .flatMap(authority -> confirm(command, fact, attempt, authority))
                                    .flatMap(result -> result.code() == APPLIED
                                            ? authorization.audit(permit, context, result.value()).thenReturn(result) : Mono.just(result)))));
        });
    }

    private Mono<StoreOutcome<Reconciliation.Receipt>> confirmTransaction(
            Supplier<Mono<StoreOutcome<Reconciliation.Receipt>>> work) {
        return transactions.required(work)
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<Optional<Attempt>> activeAttempt(Invocation invocation) {
        return invocation.activeAttemptId() == null ? Mono.just(Optional.empty())
                : budgets.lockAttempt(invocation.activeAttemptId()).singleOptional();
    }

    private Mono<StoreOutcome<Reconciliation.Receipt>> confirm(Reconciliation.Confirm command,
                                                               R2dbcBudgetSettlementService.ExecutionFact fact,
                                                               Optional<Attempt> active, String authority) {
        var invocation = fact.invocation();
        String operation = key("manual-bill", command.key());
        String digest = key(command.budgetRef(), command.invocationId(), Long.toString(command.invocationVersion()), command.reservationId(),
                Long.toString(command.reservationVersion()), command.charge().toString(), command.evidenceRef(), command.note(),
                Boolean.toString(command.executionEnded()));
        return database.sql("""
                        SELECT digest, result_snapshot FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :operation
                        """).bind("id", key(command.invocationId())).bind("operation", operation).map((row, metadata) -> {
                    require(digest.equals(row.get("digest", String.class)), IDEMPOTENCY_CONFLICT);
                    return StoreOutcome.replayed(codec.decode(row.get("result_snapshot", String.class), Reconciliation.Receipt.class));
                }).one().switchIfEmpty(Mono.defer(() -> {
                    require(invocation.version() == command.invocationVersion(), VERSION_CONFLICT);
                    require((invocation.request().kind() == CapabilityDescriptor.Kind.GENERATION
                            || invocation.request().kind() == CapabilityDescriptor.Kind.TOOL)
                            && invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
                    return budgets.reservation(command.owner(), command.reservationId())
                            .filter(reservation -> reservation.invocationId().equals(command.invocationId())
                                    && reservation.attemptId().equals(invocation.activeAttemptId())
                                    && reservation.budgetRef().equals(command.budgetRef())
                                    && reservation.budgetRef().equals(invocation.request().context().budgetRef()))
                            .switchIfEmpty(Mono.error(() -> rejected(OWNER_MISMATCH)))
                            .flatMap(reservation -> {
                                var attempt = active.orElseThrow(() -> rejected(INVALID_STATE));
                                require(reservation.reservationId().equals(attempt.budgetReservationId())
                                        && fact.executionId().equals(attempt.invocationId()) && invocation.activeAttemptId().equals(attempt.attemptId()), INVALID_STATE);
                                return settleAndRecord(command, fact, attempt, authority, operation, digest);
                            });
                }));
    }

    private Mono<StoreOutcome<Reconciliation.Receipt>> settleAndRecord(Reconciliation.Confirm command,
            R2dbcBudgetSettlementService.ExecutionFact fact, Attempt attempt, String authority, String operation, String digest) {
        return budgets.databaseTime().flatMap(now -> {
            var bill = new BudgetSettlement("manual-" + key(command.key()), command.reservationId(), BudgetSettlement.State.SETTLED,
                    attempt.usage(), command.charge(), now);
            return budgets.settle(new BudgetCommands.Settle(command.owner(), command.reservationVersion(), bill,
                            BudgetCommands.Evidence.MANUAL_PROVIDER_BILL, command.evidenceRef())).flatMap(settled -> {
                        require(settled.successful(), settled.code());
                        require(settled.code() == APPLIED, INVALID_STATE);
                        return resolveGeneration(command, fact, attempt).flatMap(confirmed -> budgets.databaseTime().flatMap(at -> {
                            var receipt = new Reconciliation.Receipt(command.key(), command.invocationId(), command.reservationId(),
                                    command.budgetRef(), command.charge(), command.evidenceRef(), command.note(), command.reviewer(), command.traceId(),
                                    confirmed.state(), confirmed.version(), settled.value().version(), at, command.owner(), authority);
                            int eventCount = confirmed.version() == fact.invocation().version() ? 1 : 2;
                            return writeOne(database.sql("""
                                            INSERT INTO arte_ai_operation (invocation_key, operation_key, digest, first_sequence,
                                                event_count, result_snapshot, evidence_ref)
                                            VALUES (:id, :operation, :digest, :sequence, :count, :snapshot, :evidence)
                                            """).bind("id", key(command.invocationId())).bind("operation", operation).bind("digest", digest)
                                    .bind("sequence", Math.incrementExact(fact.nextSequence())).bind("count", eventCount)
                                    .bind("snapshot", codec.encode(receipt)).bind("evidence", command.evidenceRef()))
                                    .thenReturn(StoreOutcome.applied(receipt));
                        }));
                    });
        });
    }

    private Mono<Invocation> resolveGeneration(Reconciliation.Confirm command, R2dbcBudgetSettlementService.ExecutionFact fact, Attempt attempt) {
        var invocation = fact.invocation();
        if (invocation.state() != Invocation.State.UNKNOWN || invocation.request().kind() != CapabilityDescriptor.Kind.GENERATION)
            return Mono.just(invocation);
        String invocationKey = key(fact.executionId());
        String cancel = key("control-cancel-requested", "v1");
        var stopped = invocation.userStoppedGeneration()
                ? database.sql("SELECT operation_key FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :cancel")
                .bind("id", invocationKey).bind("cancel", cancel).mapValue(String.class).one().hasElement()
                : Mono.just(false);
        return stopped.flatMap(cancelled -> budgets.databaseTime().flatMap(now -> {
            var state = cancelled ? Invocation.State.CANCELLED : Invocation.State.FAILED;
            var error = new ExecutionError(cancelled ? "INVOCATION_CANCELLED" : "GENERATION_RECONCILED", invocation.error().phase(), false,
                    command.charge().amount().signum() > 0 ? ExecutionError.SideEffect.CONFIRMED : invocation.error().sideEffect(),
                    ExecutionError.Certainty.KNOWN, command.traceId());
            var resolved = new Invocation(invocation.request(), invocation.requestDigest(), invocation.conversation(), invocation.contextSnapshotId(),
                    invocation.replacesInvocationId(), state, Math.incrementExact(invocation.version()), attempt.attemptId(),
                    invocation.result(), error, invocation.acceptedAt(), now);
            long fence = Math.incrementExact(fact.nextFence());
            var stoppedAttempt = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(), fence,
                    attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()), Attempt.State.valueOf(state.name()), attempt.dispatch(),
                    attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(), error, attempt.createdAt(), now);
            var afterBudget = new R2dbcBudgetSettlementService.ExecutionFact(resolved, Math.incrementExact(fact.nextSequence()),
                    fact.writtenBytes(), fact.nextAttempt(), fence);
            Mono<Void> release = invocation.conversation() == null || invocation.request().context().parentExecutionId() != null
                    ? Mono.empty() : database.sql("""
                            UPDATE arte_ai_conversation SET active_invocation = NULL WHERE id_key = :id
                              AND active_invocation = :execution AND active_kind = 'INVOCATION'
                            """).bind("id", key(invocation.conversation().conversationId())).bind("execution", invocationKey).then();
            return budgets.saveAttempt(stoppedAttempt).then(budgets.saveInvocation(resolved, fence))
                    .then(budgets.appendEvent(command.owner(), afterBudget, attempt.attemptId(),
                            new ExecutionPayload.Terminal(state, invocation.result(), error), "terminal", Mono.just(now)))
                    .then(release).thenReturn(resolved);
        }));
    }

    @Override
    public Mono<ConversationPage<Reconciliation.Pending>> pendingReconciliations(BudgetReconciliationAccess.Permit permit, long current, long size) {
        return withReadPermit(permit, () -> pendingReconciliations(permit.account().owner(), permit.account().budgetRef(), current, size),
                () -> legacy.pendingReconciliations(permit, current, size));
    }

    @Override
    public Mono<Reconciliation.Receipt> reconciliationReceipt(BudgetReconciliationAccess.Permit permit, String invocationId, String receiptKey) {
        return withReadPermit(permit, () -> reconciliationReceipt(permit.account().owner(), invocationId, receiptKey)
                        .filter(receipt -> permit.account().budgetRef().equals(receipt.budgetRef())),
                () -> legacy.reconciliationReceipt(permit, invocationId, receiptKey));
    }

    private <T> Mono<T> withReadPermit(BudgetReconciliationAccess.Permit permit, Supplier<Mono<T>> authorized, Supplier<Mono<T>> fallback) {
        var authorization = reviewAuthorization.getIfAvailable();
        Optional<ExecutionContext> actor = permit.actorContext();
        if (authorization == null || actor.isEmpty()) return legacyTransaction(fallback);
        var context = actor.get();
        return transactions.required(() -> authorization.lockScope(permit, context)
                .flatMap(scope -> authorization.requireCurrent(permit, context, scope, false)).then(Mono.defer(authorized)));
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
