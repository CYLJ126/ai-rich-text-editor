package com.arte.app.platform.ai;

import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.application.conversation.ConversationExecutionPolicy;
import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.BudgetReservation;
import com.arte.ai.pojo.budget.BudgetSettlement;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.tool.ToolCharge;
import com.arte.ai.pojo.tool.ToolChatBudget;
import com.arte.ai.pojo.tool.ToolChatBudgetAllocation;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.ToolBillingStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Supplier;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.ai.serialization.CanonicalJson.sha256;

/**
 * 通过 R2DBC 读取预算快照，预留费用并原子结算账本及耐久事件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 16:32 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcBudgetSettlementService implements BudgetService, ToolBillingStore {
    private static final Logger log = LoggerFactory.getLogger(R2dbcBudgetSettlementService.class);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final LocalExecutionEventNotifier notifier;
    public R2dbcBudgetSettlementService(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                        LocalExecutionEventNotifier notifier) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.notifier = notifier;
    }

    @Override
    public Mono<StoreOutcome<BudgetReservation>> reserve(BudgetCommands.Reserve command) {
        var expected = command.guard().invocation();
        return transactions.required(() -> lockInvocation(expected.owner(), expected.invocationId())
                        .flatMap(fact -> reserve(command, fact)))
                .onErrorResume(Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<BudgetReservation>> reserve(BudgetCommands.Reserve command, ExecutionFact fact) {
        var guard = command.guard();
        var context = fact.invocation().request().context();
        require(context.parentExecutionId() == null, INVALID_STATE);
        require(context.budgetRef() != null, NOT_FOUND);
        return lockAccount(guard.invocation().owner(), context.budgetRef(), NOT_FOUND)
                .flatMap(account -> lockAttemptWithPurpose(guard.attemptId())
                        .switchIfEmpty(Mono.defer(() -> Mono.error(rejected(
                                fact.invocation().version() == guard.invocation().expectedVersion() ? NOT_FOUND : VERSION_CONFLICT))))
                        .flatMap(locked -> reserve(command, fact, account, locked)));
    }

    private Mono<StoreOutcome<BudgetReservation>> reserve(BudgetCommands.Reserve command, ExecutionFact fact,
                                                          BudgetCommands.Account account, LockedAttempt locked) {
        var guard = command.guard();
        var attempt = locked.attempt();
        // 已关联的历史预留仍可重放，包括失去租约或后续进入终态的 Attempt。
        if (attempt.invocationId().equals(fact.executionId()) && attempt.budgetReservationId() != null) {
            require(attempt.attemptId().equals(guard.attemptId()), INVALID_STATE);
            return snapshot("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key = :id FOR UPDATE",
                            key(attempt.budgetReservationId()), BudgetReservation.class)
                    .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                    .map(previous -> {
                        require(previous.attemptId().equals(attempt.attemptId()) && previous.invocationId().equals(fact.executionId())
                                && previous.budgetRef().equals(account.budgetRef()), INVALID_STATE);
                        require(previous.reservationId().equals(command.reservationId()) && previous.reserved().equals(command.amount())
                                && previous.rateVersion().equals(command.rateVersion())
                                && Duration.between(previous.reservedAt(), previous.expiresAt()).equals(command.retention()), IDEMPOTENCY_CONFLICT);
                        return StoreOutcome.replayed(previous);
                    });
        }
        require(fact.invocation().version() == guard.invocation().expectedVersion(), VERSION_CONFLICT);
        require(attempt.invocationId().equals(fact.executionId()), NOT_FOUND);
        require(attempt.attemptId().equals(fact.invocation().activeAttemptId()) && attempt.attemptId().equals(guard.attemptId()), LEASE_LOST);
        require(attempt.version() == guard.expectedAttemptVersion(), VERSION_CONFLICT);
        require(attempt.workerId().equals(guard.workerId()) && attempt.fencingToken() == guard.fencingToken(), LEASE_LOST);
        return databaseTime().flatMap(now -> {
            require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
            require(!fact.invocation().state().terminal() && "EXECUTE".equals(locked.purpose())
                    && attempt.dispatch() == Attempt.Dispatch.NOT_STARTED
                    && (attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING)
                    && fact.invocation().request().options().deadline().isAfter(now), INVALID_STATE);
            return reserveLocked(command, fact, attempt, account, List.of()).map(StoreOutcome::applied);
        });
    }

    Mono<BudgetReservation> reserveLocked(BudgetCommands.Reserve command, ExecutionFact fact, Attempt attempt,
                                          BudgetCommands.Account account, List<ToolChatBudget> runBudgets) {
        require(account.limit().currency().equals(command.amount().currency()), CURRENCY_MISMATCH);
        require(account.rateVersion().equals(command.rateVersion()), RATE_MISMATCH);
        ToolChatBudget balance = null;
        if (!runBudgets.isEmpty()) {
            balance = runBudgets.stream().filter(value -> value.limit().currency().equals(command.amount().currency()))
                    .findFirst().orElseThrow(() -> rejected(CURRENCY_MISMATCH));
            require(balance.available().compareTo(command.amount().amount()) >= 0, INSUFFICIENT_BUDGET);
        }
        require(account.available().compareTo(command.amount().amount()) >= 0, INSUFFICIENT_BUDGET);
        var runBalance = balance;
        return database.sql("""
                        INSERT INTO arte_ai_lock (lock_key) VALUES (:key)
                        ON DUPLICATE KEY UPDATE lock_key = lock_key
                        """).bind("key", key("reservation-id", command.reservationId())).then()
                .then(databaseTime())
                .flatMap(reservedAt -> writeReservation(command, fact, account, attempt, runBalance, reservedAt));
    }

    private Mono<BudgetReservation> writeReservation(BudgetCommands.Reserve command, ExecutionFact fact,
                                                      BudgetCommands.Account account, Attempt attempt, ToolChatBudget balance, Instant reservedAt) {
        var reservation = new BudgetReservation(command.reservationId(), account.budgetRef(), fact.executionId(), attempt.attemptId(),
                command.amount(), command.rateVersion(), BudgetReservation.State.RESERVED, 0, reservedAt, reservedAt.plus(command.retention()));
        var updatedAccount = new BudgetCommands.Account(account.budgetRef(), account.owner(), account.limit(),
                new Money(account.held().amount().add(command.amount().amount()), account.held().currency()),
                account.charged(), account.rateVersion(), Math.incrementExact(account.version()));
        var updatedAttempt = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                attempt.fencingToken(), attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()), attempt.state(), attempt.dispatch(),
                attempt.remoteRequestId(), reservation.reservationId(), attempt.usage(), attempt.error(), attempt.createdAt(), reservedAt);
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_reservation (id_key, account_key, invocation_key, attempt_key, workspace_snapshot)
                        VALUES (:id, :account, :invocation, :attempt, :snapshot)
                        """).bind("id", key(reservation.reservationId())).bind("account", key(account.budgetRef()))
                .bind("invocation", key(fact.executionId())).bind("attempt", key(attempt.attemptId())).bind("snapshot", codec.encode(reservation)))
                .onErrorMap(DuplicateKeyException.class, failure -> rejected(IDEMPOTENCY_CONFLICT))
                .then(Mono.defer(() -> balance == null ? Mono.empty() : reserveRunBalance(balance, fact, attempt, reservation)))
                .then(saveAccount(updatedAccount))
                .then(saveAttempt(updatedAttempt))
                .then(appendBudgetEvent(account.owner(), fact, reservation, updatedAccount.version(), Mono.just(reservedAt)))
                .thenReturn(reservation);
    }

    @Override
    public Mono<BudgetCommands.Account> account(ExecutionOwner owner, String budgetRef) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(budgetRef, "budgetRef");
        return read(() -> snapshot("SELECT workspace_snapshot FROM arte_ai_account WHERE id_key = :id", key(budgetRef), BudgetCommands.Account.class)
                .filter(account -> account.owner().equals(owner) && account.budgetRef().equals(budgetRef)));
    }

    @Override
    public Mono<BudgetReservation> reservation(ExecutionOwner owner, String reservationId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(reservationId, "reservationId");
        return read(() -> ownedReservation(owner, reservationId));
    }

    @Override
    public Mono<BudgetSettlement> finalSettlement(ExecutionOwner owner, String reservationId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(reservationId, "reservationId");
        return read(() -> ownedReservation(owner, reservationId)
                .filter(reservation -> reservation.state() == BudgetReservation.State.SETTLED || reservation.state() == BudgetReservation.State.RELEASED)
                .flatMap(reservation -> database.sql("SELECT workspace_snapshot FROM arte_ai_settlement WHERE reservation_key = :id")
                        .bind("id", key(reservationId)).mapValue(String.class).all()
                        .map(bytes -> codec.decode(bytes, BudgetSettlement.class))
                        .filter(settlement -> settlement.state() != BudgetSettlement.State.PENDING_RECONCILIATION).next()
                        .switchIfEmpty(Mono.error(() -> new NoSuchElementException("Final budget settlement is missing")))));
    }

    private Mono<BudgetReservation> ownedReservation(ExecutionOwner owner, String id) {
        return snapshot("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key = :id", key(id), BudgetReservation.class)
                .filter(reservation -> reservation.reservationId().equals(id))
                .flatMap(reservation -> snapshot("SELECT workspace_snapshot FROM arte_ai_invocation WHERE id_key = :id",
                                key(reservation.invocationId()), Invocation.class)
                        .filter(invocation -> invocation.request().context().executionId().equals(reservation.invocationId())
                                && ExecutionOwners.from(invocation.request().context()).equals(owner))
                        .map(invocation -> reservation));
    }

    private <T> Mono<T> read(Supplier<Mono<T>> work) {
        return transactions.isTransactionActive().flatMap(active -> active ? Mono.defer(work) : transactions.readOnly(work));
    }

    @Override
    public Mono<StoreOutcome<BudgetReservation>> settle(BudgetCommands.Settle command) {
        String reservationKey = key(command.settlement().reservationId());
        return transactions.required(() -> snapshot("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key = :id",
                        reservationKey, BudgetReservation.class).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                .flatMap(pointer -> lockInvocation(command.owner(), pointer.invocationId()).flatMap(invocation ->
                        lockRunBudget(invocation.invocation().request().context().parentExecutionId()).flatMap(runBudget ->
                                lockPriceGuard(invocation, pointer).then(lockAccount(command.owner(), pointer.budgetRef(), OWNER_MISMATCH))
                                        .flatMap(account -> snapshot("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key = :id FOR UPDATE",
                                                        reservationKey, BudgetReservation.class).switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                                                .flatMap(reservation -> settle(command, invocation, runBudget, account, reservation)))))))
                .onErrorResume(Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    Mono<ExecutionFact> lockInvocation(ExecutionOwner owner, String executionId) {
        return lockInvocation(executionId).doOnNext(fact ->
                require(ExecutionOwners.from(fact.invocation().request().context()).equals(owner), OWNER_MISMATCH));
    }

    Mono<ExecutionFact> lockInvocation(String executionId) {
        return database.sql("""
                        SELECT owner_key, workspace_snapshot, next_sequence, written_bytes, next_attempt, next_fence
                        FROM arte_ai_invocation WHERE id_key = :id FOR UPDATE
                        """)
                .bind("id", key(executionId)).map((row, metadata) -> {
                    var invocation = codec.decode(row.get("workspace_snapshot", String.class), Invocation.class);
                    var owner = ExecutionOwners.from(invocation.request().context());
                    require(key(owner.tenantId(), owner.workspaceId(), owner.subjectId()).equals(row.get("owner_key", String.class)), OWNER_MISMATCH);
                    require(invocation.request().context().executionId().equals(executionId), INVALID_STATE);
                    return new ExecutionFact(invocation, row.get("next_sequence", Long.class), row.get("written_bytes", Long.class),
                            row.get("next_attempt", Integer.class), row.get("next_fence", Long.class));
                }).one().switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)));
    }

    Mono<Attempt> lockAttempt(String attemptId) {
        return snapshot("SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE", key(attemptId), Attempt.class);
    }

    Mono<LockedAttempt> lockAttemptWithPurpose(String attemptId) {
        return database.sql("SELECT workspace_snapshot, purpose FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE")
                .bind("id", key(attemptId))
                .map((row, metadata) -> new LockedAttempt(
                        codec.decode(row.get("workspace_snapshot", String.class), Attempt.class), row.get("purpose", String.class)))
                .one();
    }

    Mono<Void> saveAttempt(Attempt attempt) {
        return writeOne(database.sql("UPDATE arte_ai_attempt SET workspace_snapshot = :snapshot WHERE id_key = :id")
                .bind("id", key(attempt.attemptId())).bind("snapshot", codec.encode(attempt)));
    }

    Mono<Void> saveInvocation(Invocation invocation, long fence) {
        return writeOne(database.sql("""
                        UPDATE arte_ai_invocation SET next_fence = :fence, workspace_snapshot = :snapshot WHERE id_key = :id
                        """).bind("id", key(invocation.request().context().executionId()))
                .bind("fence", fence).bind("snapshot", codec.encode(invocation)));
    }

    Mono<Void> releaseConversationOccupancy(Invocation invocation) {
        if (invocation.conversation() == null || invocation.request().context().parentExecutionId() != null) return Mono.empty();
        return database.sql("""
                        UPDATE arte_ai_conversation SET active_invocation = NULL WHERE id_key = :id
                          AND active_invocation = :execution AND active_kind = 'INVOCATION'
                        """).bind("id", key(invocation.conversation().conversationId()))
                .bind("execution", key(invocation.request().context().executionId())).then();
    }

    Mono<Void> releaseUnblockedConversation(Invocation completed) {
        var link = completed.conversation();
        if (link == null || completed.request().context().parentExecutionId() != null) return Mono.empty();
        if (completed.request().kind() == CapabilityDescriptor.Kind.MEDIA) {
            return database.sql("""
                            UPDATE arte_ai_conversation c SET active_media_invocation = NULL
                            WHERE c.id_key = :conversation AND c.owner_key = :owner AND c.active_media_invocation = :id
                            AND EXISTS (SELECT 1 FROM arte_ai_turn t WHERE t.id_key = :turn
                              AND t.conversation_key = c.id_key AND t.turn_kind = 'MEDIA')
                            """).bind("conversation", key(link.conversationId())).bind("id", key(completed.request().context().executionId()))
                    .bind("owner", mediaOwnerKey(ExecutionOwners.from(completed.request().context()))).bind("turn", key(link.turnId())).then();
        }
        if (completed.state() != Invocation.State.UNKNOWN) return releaseConversationOccupancy(completed);
        if (!completed.ordinaryTextRequest()) return Mono.empty();
        return snapshot("SELECT workspace_snapshot FROM arte_ai_conversation WHERE id_key = :id FOR UPDATE", key(link.conversationId()), Conversation.class)
                .flatMap(conversation -> snapshot("SELECT workspace_snapshot FROM arte_ai_turn WHERE id_key = :id", key(link.turnId()), Turn.class)
                        .filter(turn -> !ConversationExecutionPolicy.blocksConversation(completed, conversation, turn))
                        .flatMap(turn -> releaseConversationOccupancy(completed)));
    }

    private static String mediaOwnerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    Mono<Void> releaseUnsentMedia(ExecutionOwner owner, Invocation invocation, Attempt prior, Instant now) {
        if (invocation.request().kind() != CapabilityDescriptor.Kind.MEDIA || prior == null || prior.budgetReservationId() == null
                || prior.dispatch() != Attempt.Dispatch.NOT_STARTED) {
            return Mono.empty();
        }
        return reservation(owner, prior.budgetReservationId()).filter(value -> value.state() == BudgetReservation.State.RESERVED)
                .flatMap(value -> settle(new BudgetCommands.Settle(owner, value.version(),
                        new BudgetSettlement(key(prior.attemptId(), "image-settlement"), value.reservationId(),
                                BudgetSettlement.State.RELEASED, Usage.unknown(), new Money(java.math.BigDecimal.ZERO, value.reserved().currency()), now),
                        BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED, "image-attempt:" + prior.attemptId())))
                .doOnNext(value -> require(value.successful(), value.code())).then();
    }

    Mono<BudgetCommands.Account> lockAccount(ExecutionOwner owner, String budgetRef, StoreOutcome.Code missing) {
        return snapshot("SELECT workspace_snapshot FROM arte_ai_account WHERE id_key = :id FOR UPDATE", key(budgetRef), BudgetCommands.Account.class)
                .switchIfEmpty(Mono.error(() -> rejected(missing)))
                .filter(account -> account.owner().equals(owner) && account.budgetRef().equals(budgetRef))
                .switchIfEmpty(Mono.error(() -> rejected(OWNER_MISMATCH)));
    }

    @Override
    public Mono<Boolean> toolPriceBlocked(DefinitionRef rate) {
        return transactions.required(() -> database.sql("""
                        SELECT blocked FROM arte_ai_tool_price_guard WHERE rate_key = :rate FOR UPDATE
                        """).bind("rate", key(rate.toString())).mapValue(Boolean.class).one().defaultIfEmpty(false));
    }

    @Override
    public Mono<Void> recordToolCharge(ExecutionOwner owner, String invocationId, String attemptId, ToolCharge charge) {
        Objects.requireNonNull(charge);
        String bytes = codec.encode(charge);
        String digest = sha256(bytes);
        String ownerKey = key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        return transactions.required(() -> lockInvocation(owner, invocationId)
                .doOnNext(fact -> require(fact.paidTool() && fact.invocation().request().context().budgetRef() != null, INVALID_STATE))
                .then(lockAttempt(attemptId)).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(attempt -> {
                    require(attemptId.equals(attempt.attemptId()) && invocationId.equals(attempt.invocationId())
                            && attempt.budgetReservationId() != null, INVALID_STATE);
                    return snapshot("SELECT workspace_snapshot FROM arte_ai_reservation WHERE id_key = :id",
                            key(attempt.budgetReservationId()), BudgetReservation.class).switchIfEmpty(Mono.error(() -> rejected(CURRENCY_MISMATCH)))
                            .doOnNext(reservation -> {
                                require(attempt.budgetReservationId().equals(reservation.reservationId())
                                        && invocationId.equals(reservation.invocationId()) && attemptId.equals(reservation.attemptId()), INVALID_STATE);
                                require(charge.amount().currency().equals(reservation.reserved().currency()), CURRENCY_MISMATCH);
                            });
                }).then(database.sql("""
                        SELECT owner_key, invocation_key, payload_digest FROM arte_ai_tool_bill WHERE attempt_key = :attempt
                        """).bind("attempt", key(attemptId)).map((row, metadata) -> {
                            require(ownerKey.equals(row.get("owner_key", String.class))
                                    && key(invocationId).equals(row.get("invocation_key", String.class)), INVALID_STATE);
                            require(digest.equals(row.get("payload_digest", String.class)), IDEMPOTENCY_CONFLICT);
                            return true;
                        }).one().switchIfEmpty(Mono.defer(() -> writeOne(database.sql("""
                                INSERT INTO arte_ai_tool_bill (owner_key, invocation_key, attempt_key, payload_digest, charge_snapshot)
                                VALUES (:owner, :invocation, :attempt, :digest, :snapshot)
                                """).bind("owner", ownerKey).bind("invocation", key(invocationId)).bind("attempt", key(attemptId))
                                .bind("digest", digest).bind("snapshot", bytes)).thenReturn(true)))).then());
    }

    @Override
    public Mono<ToolCharge> toolCharge(ExecutionOwner owner, String invocationId, String attemptId) {
        return read(() -> database.sql("""
                        SELECT payload_digest, charge_snapshot FROM arte_ai_tool_bill
                        WHERE attempt_key = :attempt AND invocation_key = :invocation AND owner_key = :owner
                        """).bind("attempt", key(attemptId)).bind("invocation", key(invocationId))
                .bind("owner", key(owner.tenantId(), owner.workspaceId(), owner.subjectId())).map((row, metadata) -> {
                    String bytes = row.get("charge_snapshot", String.class);
                    if (!sha256(bytes).equals(row.get("payload_digest", String.class)))
                        throw new IllegalStateException("Tool bill checksum mismatch");
                    return codec.decode(bytes, ToolCharge.class);
                }).one());
    }

    Mono<BudgetCommands.Account> reviewAccount(String budgetRef) {
        return reviewAccount(budgetRef, false);
    }

    Mono<BudgetCommands.Account> reviewAccount(String budgetRef, boolean lock) {
        return snapshot("SELECT workspace_snapshot FROM arte_ai_account WHERE id_key = :id" + (lock ? " FOR UPDATE" : ""),
                key(budgetRef), BudgetCommands.Account.class)
                .filter(account -> account.budgetRef().equals(budgetRef));
    }

    private Mono<Void> lockPriceGuard(ExecutionFact fact, BudgetReservation pointer) {
        if (!fact.paidTool()) return Mono.empty();
        return database.sql("""
                        INSERT INTO arte_ai_tool_price_guard (rate_key, blocked) VALUES (:rate, FALSE)
                        ON DUPLICATE KEY UPDATE rate_key = rate_key
                        """).bind("rate", key(pointer.rateVersion().toString())).then();
    }

    private Mono<StoreOutcome<BudgetReservation>> settle(BudgetCommands.Settle command, ExecutionFact fact, List<ToolChatBudget> runBudget,
                                                         BudgetCommands.Account account, BudgetReservation reservation) {
        var settlement = command.settlement();
        String reported = codec.encode(settlement);
        String digest = key(reported, command.evidence().name(), Objects.toString(command.evidenceRef(), ""));
        require(settlement.reservationId().equals(reservation.reservationId()) && fact.executionId().equals(reservation.invocationId())
                && account.budgetRef().equals(reservation.budgetRef()), INVALID_STATE);
        return database.sql("""
                        SELECT digest, result_snapshot FROM arte_ai_settlement
                        WHERE reservation_key = :reservation AND settlement_key = :settlement FOR UPDATE
                        """).bind("reservation", key(reservation.reservationId())).bind("settlement", key(settlement.settlementKey()))
                .map((row, metadata) -> {
                    require(digest.equals(row.get("digest", String.class)), IDEMPOTENCY_CONFLICT);
                    return StoreOutcome.replayed(codec.decode(row.get("result_snapshot", String.class), BudgetReservation.class));
                }).one().switchIfEmpty(Mono.defer(() -> {
                    require(reservation.version() == command.expectedReservationVersion(), VERSION_CONFLICT);
                    boolean media = fact.invocation().request().kind() == CapabilityDescriptor.Kind.MEDIA;
                    boolean revision = media && command.evidence() == BudgetCommands.Evidence.MANUAL_PROVIDER_BILL
                            && reservation.state() == BudgetReservation.State.SETTLED && settlement.state() == BudgetSettlement.State.SETTLED;
                    require(reservation.state() == BudgetReservation.State.RESERVED
                            || reservation.state() == BudgetReservation.State.PENDING_RECONCILIATION || revision, INVALID_STATE);
                    require(settlement.charge() == null || settlement.charge().currency().equals(reservation.reserved().currency()), CURRENCY_MISMATCH);
                    if (settlement.charge() != null && (fact.invocation().request().kind() == CapabilityDescriptor.Kind.MEDIA
                            || fact.invocation().request().input() instanceof com.arte.ai.pojo.generation.GenerationRequest generation
                            && generation.vision() != null)) {
                        com.arte.ai.pojo.execution.ExecutionOptions.SpendLimit limit = fact.invocation().request().options().spendLimit();
                        require(limit != null && settlement.charge().amount().compareTo(limit.maximum().amount()) <= 0
                                && settlement.charge().amount().compareTo(reservation.reserved().amount()) <= 0, INSUFFICIENT_BUDGET);
                    }
                    if (revision) {
                        return reviseMediaSettlement(command, fact, account, reservation, reported, digest);
                    }
                    return verifyEvidence(command, fact, reservation)
                            .then(Mono.defer(() -> apply(command, fact, runBudget, account, reservation, reported, digest)));
                }));
    }

    private Mono<StoreOutcome<BudgetReservation>> reviseMediaSettlement(BudgetCommands.Settle command, ExecutionFact fact,
                                                                        BudgetCommands.Account account, BudgetReservation previous, String reported, String digest) {
        BudgetSettlement settlement = command.settlement();
        return database.sql("""
                        SELECT 1 FROM arte_ai_settlement WHERE reservation_key = :reservation AND evidence_ref = :evidence
                        """).bind("reservation", key(previous.reservationId())).bind("evidence", command.evidenceRef()).mapValue(Integer.class)
                .first().hasElement().doOnNext(seen -> require(!seen, IDEMPOTENCY_CONFLICT))
                .then(database.sql("""
                        SELECT workspace_snapshot FROM arte_ai_settlement WHERE reservation_key = :reservation
                            AND CAST(JSON_UNQUOTE(JSON_EXTRACT(result_snapshot, '$.body.version')) AS SIGNED) = :version FOR UPDATE
                        """).bind("reservation", key(previous.reservationId())).bind("version", previous.version()).mapValue(String.class).one())
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).map(value -> codec.decode(value, BudgetSettlement.class))
                .flatMap(prior -> {
                    require(prior.state() == BudgetSettlement.State.SETTLED && prior.charge() != null, INVALID_STATE);
                    java.math.BigDecimal revised = account.charged().amount().subtract(prior.charge().amount()).add(settlement.charge().amount());
                    long version = Math.incrementExact(account.version());
                    BudgetCommands.Account updated = new BudgetCommands.Account(account.budgetRef(), account.owner(), account.limit(), account.held(),
                            new Money(revised, account.charged().currency()), account.rateVersion(), version);
                    BudgetReservation reservation = new BudgetReservation(previous.reservationId(), previous.budgetRef(), previous.invocationId(),
                            previous.attemptId(), previous.reserved(), previous.rateVersion(), previous.state(), Math.incrementExact(previous.version()),
                            previous.reservedAt(), previous.expiresAt());
                    return saveAccount(updated).then(writeOne(database.sql("UPDATE arte_ai_reservation SET workspace_snapshot = :snapshot WHERE id_key = :id")
                                    .bind("id", key(previous.reservationId())).bind("snapshot", codec.encode(reservation))))
                            .then(insertSettlement(command, reservation, reported, digest))
                            .then(appendBudgetEvent(command.owner(), fact, reservation, version, databaseTime()))
                            .thenReturn(StoreOutcome.applied(reservation));
                });
    }

    private Mono<Void> verifyEvidence(BudgetCommands.Settle command, ExecutionFact fact, BudgetReservation reservation) {
        var evidence = command.evidence();
        if (evidence != BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED && evidence != BudgetCommands.Evidence.PROVEN_NO_EXECUTION) return Mono.empty();
        return snapshot("SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE", key(reservation.attemptId()), Attempt.class)
                .filter(attempt -> attempt.invocationId().equals(reservation.invocationId()) && attempt.attemptId().equals(reservation.attemptId()))
                .filter(attempt -> evidence == BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED
                        ? attempt.dispatch() == Attempt.Dispatch.NOT_STARTED
                        : safelyRejected(attempt) && fact.writtenBytes() == 0 && command.settlement().charge().amount().signum() == 0)
                .switchIfEmpty(Mono.error(() -> rejected(RECONCILIATION_REQUIRED))).then();
    }

    private static boolean safelyRejected(Attempt attempt) {
        return (attempt.state() == Attempt.State.FAILED || attempt.state() == Attempt.State.INTERRUPTED
                || attempt.state() == Attempt.State.CANCELLED || attempt.state() == Attempt.State.TIMED_OUT)
                && attempt.error() != null && attempt.error().certainty() == ExecutionError.Certainty.KNOWN
                && attempt.error().sideEffect() == ExecutionError.SideEffect.NONE;
    }

    private Mono<StoreOutcome<BudgetReservation>> apply(BudgetCommands.Settle command, ExecutionFact fact, List<ToolChatBudget> runBudget,
                                                        BudgetCommands.Account account, BudgetReservation previous, String reported, String digest) {
        var settlement = command.settlement();
        var state = BudgetReservation.State.valueOf(settlement.state().name());
        boolean finished = state != BudgetReservation.State.PENDING_RECONCILIATION;
        long accountVersion = finished ? Math.incrementExact(account.version()) : account.version();
        var reservation = new BudgetReservation(previous.reservationId(), previous.budgetRef(), previous.invocationId(),
                previous.attemptId(), previous.reserved(), previous.rateVersion(), state, Math.incrementExact(previous.version()),
                previous.reservedAt(), previous.expiresAt());
        return settleRunBudget(runBudget, previous, settlement, reservation)
                .then(Mono.defer(() -> blockPriceIfExceeded(command, fact, previous)))
                .then(Mono.defer(() -> finished ? saveAccount(account, previous, settlement, accountVersion) : Mono.empty()))
                .then(writeOne(database.sql("UPDATE arte_ai_reservation SET workspace_snapshot = :snapshot WHERE id_key = :id")
                        .bind("id", key(reservation.reservationId())).bind("snapshot", codec.encode(reservation))))
                .then(insertSettlement(command, reservation, reported, digest))
                .then(appendBudgetEvent(command.owner(), fact, reservation, accountVersion, databaseTime()))
                .thenReturn(StoreOutcome.applied(reservation));
    }

    private Mono<Void> saveAccount(BudgetCommands.Account account, BudgetReservation reservation, BudgetSettlement settlement, long version) {
        require(account.held().amount().compareTo(reservation.reserved().amount()) >= 0, INVALID_STATE);
        var updated = new BudgetCommands.Account(account.budgetRef(), account.owner(), account.limit(),
                new Money(account.held().amount().subtract(reservation.reserved().amount()), account.held().currency()),
                new Money(account.charged().amount().add(settlement.charge().amount()), account.charged().currency()), account.rateVersion(), version);
        return saveAccount(updated);
    }

    private Mono<Void> saveAccount(BudgetCommands.Account account) {
        return writeOne(database.sql("UPDATE arte_ai_account SET workspace_snapshot = :snapshot WHERE id_key = :id")
                .bind("id", key(account.budgetRef())).bind("snapshot", codec.encode(account)));
    }

    private Mono<Void> blockPriceIfExceeded(BudgetCommands.Settle command, ExecutionFact fact, BudgetReservation previous) {
        var charge = command.settlement().charge();
        if (!fact.paidTool() || charge == null || charge.amount().compareTo(previous.reserved().amount()) <= 0) return Mono.empty();
        var update = database.sql("UPDATE arte_ai_tool_price_guard SET blocked = TRUE, evidence_ref = :evidence WHERE rate_key = :rate")
                .bind("rate", key(previous.rateVersion().toString()));
        return (command.evidenceRef() == null ? update.bindNull("evidence", String.class) : update.bind("evidence", command.evidenceRef())).then();
    }

    private Mono<Void> insertSettlement(BudgetCommands.Settle command, BudgetReservation reservation, String reported, String digest) {
        var insert = database.sql("""
                        INSERT INTO arte_ai_settlement (reservation_key, settlement_key, digest, workspace_snapshot, result_snapshot, evidence_kind, evidence_ref)
                        VALUES (:reservation, :settlement, :digest, :reported, :result, :evidence, :reference)
                        """).bind("reservation", key(reservation.reservationId())).bind("settlement", key(command.settlement().settlementKey()))
                .bind("digest", digest).bind("reported", reported).bind("result", codec.encode(reservation)).bind("evidence", command.evidence().name());
        return writeOne(command.evidenceRef() == null ? insert.bindNull("reference", String.class) : insert.bind("reference", command.evidenceRef()));
    }

    Mono<List<ToolChatBudget>> lockRunBudget(String runId) {
        if (runId == null) return Mono.just(List.of());
        return runBudgets(runId, true).doOnNext(rows -> require(!rows.isEmpty(), INVALID_STATE));
    }

    Mono<List<ToolChatBudget>> runBudgets(String runId, boolean lock) {
        return database.sql("SELECT run_key, currency, version, digest, snapshot FROM arte_ai_tool_chat_budget WHERE run_key = :id ORDER BY currency"
                        + (lock ? " FOR UPDATE" : ""))
                .bind("id", key(runId)).map((row, metadata) -> {
                    var budget = decode(row.get("snapshot", String.class), row.get("digest", String.class), ToolChatBudget.class);
                    if (!runId.equals(budget.runId()) || !key(runId).equals(row.get("run_key", String.class))
                            || budget.version() != row.get("version", Long.class)
                            || !budget.limit().currency().getCurrencyCode().equals(row.get("currency", String.class))) {
                        throw new IllegalStateException("Run budget index mismatch");
                    }
                    return budget;
                }).all().collectList();
    }

    private Mono<Void> reserveRunBalance(ToolChatBudget balance, ExecutionFact fact, Attempt attempt, BudgetReservation reservation) {
        var allocation = new ToolChatBudgetAllocation(balance.runId(), reservation.invocationId(), attempt.attemptId(),
                attempt.attemptNumber(), fact.paidTool() ? "TOOL" : "MODEL", reservation.budgetRef(), reservation.rateVersion(),
                reservation.reservationId(), reservation.reserved(), BudgetReservation.State.RESERVED, null, 0);
        String encoded = codec.encode(allocation);
        var held = new Money(balance.held().amount().add(reservation.reserved().amount()), balance.held().currency());
        var updated = new ToolChatBudget(balance.runId(), balance.limit(), balance.charged(), held, balance.blocked(),
                Math.incrementExact(balance.version()));
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_tool_chat_budget_allocation (run_key, invocation_key, attempt_key, attempt_number,
                            charge_kind, reservation_key, digest, snapshot)
                        VALUES (:run, :invocation, :attempt, :number, :kind, :reservation, :digest, :snapshot)
                        """).bind("run", key(balance.runId())).bind("invocation", key(fact.executionId())).bind("attempt", key(attempt.attemptId()))
                .bind("number", attempt.attemptNumber()).bind("kind", allocation.chargeKind()).bind("reservation", key(reservation.reservationId()))
                .bind("digest", CanonicalJson.sha256(encoded)).bind("snapshot", encoded))
                .then(saveRunBalance(balance, updated));
    }

    private Mono<Void> settleRunBudget(List<ToolChatBudget> balances, BudgetReservation previous, BudgetSettlement settlement, BudgetReservation result) {
        if (balances.isEmpty()) return Mono.empty();
        String run = balances.getFirst().runId();
        return database.sql("SELECT * FROM arte_ai_tool_chat_budget_allocation WHERE reservation_key = :id FOR UPDATE")
                .bind("id", key(previous.reservationId())).map((row, metadata) -> {
                    var allocation = decode(row.get("snapshot", String.class), row.get("digest", String.class), ToolChatBudgetAllocation.class);
                    require(allocation.runId().equals(run) && key(run).equals(row.get("run_key", String.class))
                            && allocation.invocationId().equals(previous.invocationId()) && allocation.attemptId().equals(previous.attemptId())
                            && key(allocation.invocationId()).equals(row.get("invocation_key", String.class))
                            && key(allocation.attemptId()).equals(row.get("attempt_key", String.class))
                            && allocation.attemptNumber() == row.get("attempt_number", Integer.class)
                            && allocation.chargeKind().equals(row.get("charge_kind", String.class))
                            && key(allocation.reservationId()).equals(row.get("reservation_key", String.class))
                            && allocation.reservationId().equals(previous.reservationId()) && allocation.quote().equals(previous.reserved())
                            && allocation.budgetRef().equals(previous.budgetRef()) && allocation.rate().equals(previous.rateVersion())
                            && allocation.state() == previous.state() && allocation.version() == previous.version(), INVALID_STATE);
                    return allocation;
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(allocation -> {
                    var balance = balances.stream().filter(row -> row.limit().currency().equals(allocation.quote().currency())).findFirst().orElseThrow();
                    boolean finished = result.state() != BudgetReservation.State.PENDING_RECONCILIATION;
                    var synced = new ToolChatBudgetAllocation(run, allocation.invocationId(), allocation.attemptId(), allocation.attemptNumber(),
                            allocation.chargeKind(), allocation.budgetRef(), allocation.rate(), allocation.reservationId(), allocation.quote(),
                            result.state(), finished ? settlement.charge() : null, result.version());
                    String encoded = codec.encode(synced);
                    return (finished ? settleRunBalance(balance, allocation.quote(), settlement.charge()) : Mono.<Void>empty())
                            .then(writeOne(database.sql("""
                                    UPDATE arte_ai_tool_chat_budget_allocation SET digest = :digest, snapshot = :snapshot
                                    WHERE reservation_key = :reservation AND run_key = :run AND attempt_key = :attempt
                                    """).bind("run", key(run)).bind("reservation", key(allocation.reservationId())).bind("attempt", key(allocation.attemptId()))
                                    .bind("digest", CanonicalJson.sha256(encoded)).bind("snapshot", encoded)));
                });
    }

    private Mono<Void> settleRunBalance(ToolChatBudget balance, Money quote, Money charge) {
        require(balance.held().amount().compareTo(quote.amount()) >= 0, INVALID_STATE);
        var currency = balance.limit().currency();
        var held = new Money(balance.held().amount().subtract(quote.amount()), currency);
        var charged = new Money(balance.charged().amount().add(charge.amount()), currency);
        boolean blocked = balance.blocked() || charge.amount().compareTo(quote.amount()) > 0
                || charged.amount().add(held.amount()).compareTo(balance.limit().amount()) > 0;
        var updated = new ToolChatBudget(balance.runId(), balance.limit(), charged, held, blocked, Math.incrementExact(balance.version()));
        return saveRunBalance(balance, updated);
    }

    private Mono<Void> saveRunBalance(ToolChatBudget balance, ToolChatBudget updated) {
        String encoded = codec.encode(updated);
        return writeOne(database.sql("""
                        UPDATE arte_ai_tool_chat_budget SET version = :version, digest = :digest, snapshot = :snapshot
                        WHERE run_key = :run AND currency = :currency AND version = :expected
                        """).bind("version", updated.version()).bind("digest", CanonicalJson.sha256(encoded)).bind("snapshot", encoded)
                .bind("run", key(balance.runId())).bind("currency", balance.limit().currency().getCurrencyCode()).bind("expected", balance.version()));
    }

    Mono<Instant> databaseTime() {
        return database.sql("SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000")
                .mapValue(Long.class).one().map(Instant::ofEpochMilli);
    }

    private Mono<Void> appendBudgetEvent(ExecutionOwner owner, ExecutionFact fact, BudgetReservation reservation, long accountVersion,
                                         Mono<Instant> eventTime) {
        var payload = new ExecutionPayload.BudgetChanged(InvocationBudgetState.valueOf(reservation.state().name()), reservation.version(), accountVersion);
        return appendEvent(owner, fact, reservation.attemptId(), payload, "budget-changed", eventTime);
    }

    Mono<Void> appendEvent(ExecutionOwner owner, ExecutionFact fact, String attemptId, ExecutionPayload payload, String type,
                           Mono<Instant> eventTime) {
        long sequence = Math.incrementExact(fact.nextSequence());
        return eventTime.flatMap(now -> {
            var event = new ExecutionEvent<>(1, fact.executionId(), attemptId, sequence, payload.eventKind(), now, type, 1, payload);
            return persistEvent(owner, event, codec.encode(event));
        });
    }

    Mono<Void> persistEvent(ExecutionOwner owner, ExecutionEvent<?> event, String encoded) {
        String invocationKey = key(event.executionId());
        long sequence = event.sequence();
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_event (invocation_key, sequence_no, workspace_snapshot) VALUES (:id, :sequence, :snapshot)
                        """).bind("id", invocationKey).bind("sequence", sequence).bind("snapshot", encoded))
                .then(writeOne(database.sql("""
                        UPDATE arte_ai_invocation SET next_sequence = :sequence WHERE id_key = :id AND next_sequence = :expected
                        """).bind("id", invocationKey).bind("sequence", sequence).bind("expected", sequence - 1)))
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_outbox (message_key, invocation_key, invocation_id, owner_tenant, owner_workspace,
                            owner_subject, kind, sequence_no, worker_id, token, lease_until, delivered)
                        VALUES (:key, :invocation, :execution, :tenant, :workspace, :subject, 'EVENT', :sequence, NULL, 0, 0, 0)
                        """).bind("key", key(event.executionId(), "EVENT", Long.toString(sequence))).bind("invocation", invocationKey)
                        .bind("execution", event.executionId()).bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId())
                        .bind("subject", owner.subjectId()).bind("sequence", sequence)))
                .then(TransactionSynchronizationManager.forCurrentTransaction().doOnNext(synchronization ->
                        synchronization.registerSynchronization(new TransactionSynchronization() {
                            @Override
                            public Mono<Void> afterCommit() {
                                return Mono.<Void>fromRunnable(notifier::wakePublisher).onErrorResume(failure -> {
                                    log.warn("Budget event wakeup failed; outbox scan will recover, errorType={}", failure.getClass().getName());
                                    return Mono.empty();
                                });
                            }
                        })).then());
    }

    private <T> Mono<T> snapshot(String sql, String id, Class<T> type) {
        return database.sql(sql).bind("id", id).mapValue(String.class).one().map(value -> codec.decode(value, type));
    }

    <T> T decode(String bytes, String digest, Class<T> type) {
        if (!CanonicalJson.sha256(bytes).equals(digest)) throw new IllegalStateException("Run budget checksum mismatch");
        return codec.decode(bytes, type);
    }

    static Mono<Void> writeOne(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> rejected(VERSION_CONFLICT))).then();
    }

    static void require(boolean condition, StoreOutcome.Code code) {
        if (!condition) throw rejected(code);
    }

    static Rejected rejected(StoreOutcome.Code code) {
        return new Rejected(code);
    }

    /**
     * 预留写入所锁定的执行尝试及其租约用途。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:18 ✾
     */
    record LockedAttempt(Attempt attempt, String purpose) {
    }

    /**
     * 已在写事务中锁定的调用、事件序号和输出字节数。
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:32 ✾
     */
    record ExecutionFact(Invocation invocation, long nextSequence, long writtenBytes, int nextAttempt, long nextFence) {
        String executionId() { return invocation.request().context().executionId(); }
        boolean paidTool() { return invocation.request().kind() == CapabilityDescriptor.Kind.TOOL; }
    }

    /**
     * 在事务回滚后转换为既有的业务拒绝结果。
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 16:32 ✾
     */
    static final class Rejected extends RuntimeException {
        final StoreOutcome.Code code;

        private Rejected(StoreOutcome.Code code) {
            super(code.name());
            this.code = code;
        }
    }
}
