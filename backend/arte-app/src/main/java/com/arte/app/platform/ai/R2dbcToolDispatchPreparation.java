package com.arte.app.platform.ai;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.execution.Usage;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolChatBudget;
import com.arte.ainew.pojo.tool.ToolChatBudgetPlan;
import com.arte.ainew.pojo.tool.ToolChatCommands;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.pojo.tool.ToolChatStep;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolChatRunDigests;
import com.arte.ainew.spi.persistence.DispatchPreparationStore;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 在同一响应式事务内准备工具的执行尝试、调用账户与父 Run 报价预留以及派发标记。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 18:21 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcToolDispatchPreparation implements DispatchPreparationStore {
    private static final String CANCEL_REQUEST_KEY = key("control-cancel-requested", "v1");

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcBudgetSettlementService budgets;
    private final NewAiExecutionProperties properties;

    public R2dbcToolDispatchPreparation(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                        R2dbcExecutionOutboxStore outbox, R2dbcBudgetSettlementService budgets,
                                        NewAiExecutionProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.outbox = outbox;
        this.budgets = budgets;
        this.properties = properties;
    }

    @Override
    public Mono<StoreOutcome<PreparedDispatch>> prepareDispatch(Command command) {
        var expected = command.invocation();
        return transactions.required(() -> budgets.lockInvocation(expected.owner(), expected.invocationId())
                        .flatMap(fact -> prepare(command, fact)))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class,
                        failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<PreparedDispatch>> prepare(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        var invocation = fact.invocation();
        require(invocation.version() == command.invocation().expectedVersion(), VERSION_CONFLICT);
        require(invocation.request().kind() == CapabilityDescriptor.Kind.TOOL, INVALID_STATE);
        return validateClaim(command).then(Mono.defer(() -> lockRun(command, invocation)))
                .flatMap(balances -> prepare(command, fact, balances));
    }

    private Mono<StoreOutcome<PreparedDispatch>> prepare(Command command, R2dbcBudgetSettlementService.ExecutionFact fact,
                                                        List<ToolChatBudget> runBalances) {
        var invocation = fact.invocation();
        var billing = command.billingPlan();
        boolean free = billing instanceof Free;
        String budgetRef = invocation.request().context().budgetRef();
        return Mono.defer(() -> {
                    if (free) {
                        require(budgetRef == null, INVALID_STATE);
                        return Mono.empty();
                    }
                    require(budgetRef != null, NOT_FOUND);
                    return requirePaidQuote(command, fact);
                })
                .then(Mono.defer(() -> verifyStart(command, fact)))
                .flatMap(at -> createAttempt(command, fact, at))
                .flatMap(running -> {
                    if (free) return markDispatch(command, running, null);
                    var attempt = running.attempt();
                    var guard = ExecutionCommands.Guard.from(command.invocation().owner(), running.fact().invocation(), attempt);
                    var reserve = new BudgetCommands.Reserve(guard, key(attempt.attemptId(), "reservation"), command.amount(),
                            command.rate(), command.retention());
                    return budgets.lockAccount(command.invocation().owner(), budgetRef, NOT_FOUND)
                            .flatMap(account -> budgets.databaseTime().flatMap(now -> {
                                require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                                require(invocation.request().options().deadline().isAfter(now), INVALID_STATE);
                                return budgets.reserveLocked(reserve, running.fact(), attempt, account, runBalances);
                            }))
                            .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure ->
                                    failure.code == INSUFFICIENT_BUDGET ? Mono.empty() : Mono.error(failure))
                            .flatMap(reservation -> database.sql("SELECT workspace_snapshot FROM arte_ai_attempt WHERE id_key = :id")
                                    .bind("id", key(attempt.attemptId())).mapValue(String.class).one()
                                    .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                                    .map(snapshot -> codec.decode(snapshot, Attempt.class))
                                    .flatMap(held -> markDispatch(command, new StartedAttempt(running.fact(), held), reservation)))
                            .switchIfEmpty(Mono.defer(() -> validateClaim(command).then(budgets.databaseTime()).map(now -> {
                                require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                                return StoreOutcome.applied(new PreparedDispatch(running.fact().invocation(), attempt, false));
                            })));
                });
    }

    private Mono<List<ToolChatBudget>> lockRun(Command command, Invocation invocation) {
        var child = invocation.request().context();
        String parent = child.parentExecutionId();
        if (parent == null) return Mono.just(List.of());
        String runKey = key(parent);
        return database.sql("""
                        SELECT run_key, owner_key, submission_digest, input_digest, input_snapshot, state_digest, state_snapshot,
                            version, deadline FROM arte_ai_tool_chat_run WHERE run_key = :key FOR UPDATE
                        """).bind("key", runKey).map((row, metadata) -> {
                    var run = budgets.decode(row.get("state_snapshot", String.class), row.get("state_digest", String.class), ToolChatRun.class);
                    var snapshot = budgets.decode(row.get("input_snapshot", String.class), row.get("input_digest", String.class), ToolChatRunSnapshot.class);
                    require(runKey.equals(row.get("run_key", String.class)) && ownerKey(run.owner()).equals(row.get("owner_key", String.class))
                            && ToolChatRunDigests.submission(snapshot).equals(row.get("submission_digest", String.class))
                            && run.runId().equals(parent) && run.version() == row.get("version", Long.class)
                            && snapshot.context().executionId().equals(parent) && run.owner().equals(ExecutionOwners.from(child))
                            && run.owner().equals(ExecutionOwners.from(snapshot.context())), OWNER_MISMATCH);
                    require(snapshot.budgetPlan() != null && snapshot.context().deadline().toEpochMilli() == row.get("deadline", Long.class)
                            && !run.state().terminal() && run.state() != ToolChatRun.State.PENDING_RECONCILIATION
                            && child.traceId().equals(snapshot.context().traceId()) && Objects.equals(child.releaseRef(), snapshot.context().releaseRef())
                            && !child.deadline().isAfter(snapshot.context().deadline())
                            && snapshot.context().authorization().scopes().containsAll(child.authorization().scopes())
                            && run.checkpoint().children().contains(child.executionId()), INVALID_STATE);
                    return new ParentRun(run, snapshot);
                }).one().switchIfEmpty(Mono.error(() -> rejected(NOT_FOUND)))
                .flatMap(parentRun -> database.sql("""
                                SELECT command_key FROM arte_ai_tool_chat_run_command WHERE run_key = :run AND command_key = :cancel
                                """).bind("run", runKey).bind("cancel", ToolChatCommands.CANCEL_MARKER).mapValue(String.class)
                        .one().hasElement().flatMap(cancelled -> budgets.databaseTime().flatMap(now -> {
                            require(!cancelled && parentRun.snapshot().context().deadline().isAfter(now), INVALID_STATE);
                            return verifyRunStep(command, invocation, parentRun);
                        })).then(budgets.lockRunBudget(parent))
                        .doOnNext(balances -> {
                            require(balances.stream().map(ToolChatBudget::limit).toList().equals(parentRun.snapshot().budgetPlan().limits()), INVALID_STATE);
                            require(balances.stream().noneMatch(ToolChatBudget::blocked), INVALID_STATE);
                        }));
    }

    private Mono<Void> verifyRunStep(Command command, Invocation invocation, ParentRun parent) {
        var input = invocation.request();
        var root = parent.run();
        String executionId = input.context().executionId();
        return database.sql("SELECT child_key, run_key, payload_digest, snapshot FROM arte_ai_tool_chat_run_step WHERE child_key = :key")
                .bind("key", key(executionId)).map((row, metadata) -> {
                    require(key(root.runId()).equals(row.get("run_key", String.class))
                            && key(executionId).equals(row.get("child_key", String.class)), INVALID_STATE);
                    return budgets.decode(row.get("snapshot", String.class), row.get("payload_digest", String.class), ToolChatStep.class);
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .doOnNext(step -> {
                    require(step.runId().equals(root.runId()) && step.childExecutionId().equals(executionId)
                            && step.roundIndex() == root.checkpoint().roundIndex()
                            && (root.checkpoint().phase() == ToolChatRun.Phase.WAITING_TOOLS || root.checkpoint().phase() == ToolChatRun.Phase.WAITING_APPROVAL)
                            && step.input() instanceof ToolChatStep.Tool && input.input() instanceof ToolInvocation, INVALID_STATE);
                    ToolChatBudgetPlan.Selection selection;
                    try {
                        selection = parent.snapshot().budgetPlan().selection(input.binding());
                    } catch (IllegalArgumentException missing) {
                        throw rejected(INVALID_STATE);
                    }
                    require(selection.capability().equals(input.capability()) && selection.kind() == input.kind()
                            && selection.mode() == command.billingPlan().mode()
                            && Objects.equals(selection.budgetRef(), input.context().budgetRef()), INVALID_STATE);
                    if (command.billingPlan() instanceof Charge charge) {
                        require(selection.toolPrice() != null && selection.rate().equals(charge.rate())
                                && selection.toolPrice().perCall().equals(charge.amount()), INVALID_STATE);
                    }
                    var call = ((ToolChatStep.Tool) step.input()).call();
                    var actual = (ToolInvocation) input.input();
                    require(call.callId().equals(actual.callId()) && call.tool().equals(actual.tool())
                            && call.arguments().equals(actual.arguments()), INVALID_STATE);
                }).then();
    }

    private Mono<Void> requirePaidQuote(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        return toolSnapshot(command, fact).flatMap(snapshot -> {
            var price = snapshot.binding().tool().tool().price();
            require(price != null && price.rate().equals(command.rate()) && price.perCall().equals(command.amount()), INVALID_STATE);
            String rateKey = key(price.rate().toString());
            return database.sql("""
                            INSERT INTO arte_ai_tool_price_guard (rate_key, blocked) VALUES (:rate, FALSE)
                            ON DUPLICATE KEY UPDATE rate_key = rate_key
                            """).bind("rate", rateKey).then()
                    .then(database.sql("SELECT blocked FROM arte_ai_tool_price_guard WHERE rate_key = :rate FOR UPDATE")
                            .bind("rate", rateKey).mapValue(Boolean.class).one())
                    .doOnNext(blocked -> require(!blocked, INVALID_STATE)).then();
        });
    }

    private Mono<ToolExecutionSnapshot> toolSnapshot(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        return database.sql("""
                        SELECT payload_digest, snapshot, request_digest, submission_digest, binding_key, idempotency_key
                        FROM arte_ai_tool_execution_snapshot WHERE invocation_key = :id AND owner_key = :owner
                        """).bind("id", key(fact.executionId())).bind("owner", ownerKey(command.invocation().owner()))
                .map((row, metadata) -> {
                    String encoded = row.get("snapshot", String.class);
                    require(CanonicalJson.sha256(encoded).equals(row.get("payload_digest", String.class)), INVALID_STATE);
                    var snapshot = codec.decode(encoded, ToolExecutionSnapshot.class);
                    require(snapshot.request().equals(fact.invocation().request())
                            && snapshot.requestDigest().equals(fact.invocation().requestDigest())
                            && snapshot.requestDigest().equals(row.get("request_digest", String.class))
                            && snapshot.submissionDigest().equals(row.get("submission_digest", String.class))
                            && key(snapshot.input().bindingId()).equals(row.get("binding_key", String.class))
                            && key(snapshot.request().context().idempotencyKey()).equals(row.get("idempotency_key", String.class)), INVALID_STATE);
                    return snapshot;
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)));
    }

    private Mono<Void> requireApproval(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        return database.sql("""
                        SELECT owner_key, approval_key, state, version_no, expires_at, payload_digest, snapshot
                        FROM arte_ai_tool_approval WHERE invocation_key = :id FOR UPDATE
                        """).bind("id", key(fact.executionId())).map((row, metadata) -> {
                    String encoded = row.get("snapshot", String.class);
                    require(CanonicalJson.sha256(encoded).equals(row.get("payload_digest", String.class)), INVALID_STATE);
                    var approval = codec.decode(encoded, ToolApproval.class);
                    require(approval.state() == ToolApproval.State.APPROVED && approval.invocationId().equals(fact.executionId())
                            && approval.owner().equals(command.invocation().owner())
                            && ownerKey(approval.owner()).equals(row.get("owner_key", String.class))
                            && key(approval.approvalId()).equals(row.get("approval_key", String.class))
                            && approval.state().name().equals(row.get("state", String.class))
                            && approval.version() == row.get("version_no", Long.class)
                            && approval.plan().expiresAt().toEpochMilli() == row.get("expires_at", Long.class), INVALID_STATE);
                    return approval;
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(approval -> toolSnapshot(command, fact).doOnNext(snapshot -> {
                    require(approval.subjectDigest().equals(ToolApproval.digest(snapshot, approval.plan())), INVALID_STATE);
                    approval.plan().requireMatches(snapshot);
                })).then();
    }

    private Mono<Instant> verifyStart(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        var invocation = fact.invocation();
        require(invocation.activeAttemptId() == null && !invocation.state().terminal()
                && invocation.state() != Invocation.State.WAITING_APPROVAL, INVALID_STATE);
        var approval = invocation.state() == Invocation.State.QUEUED ? requireApproval(command, fact) : Mono.<Void>empty();
        return approval.then(requireQueueDeadline(fact))
                .then(database.sql("""
                        SELECT operation_key FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :cancel
                        """).bind("id", key(fact.executionId())).bind("cancel", CANCEL_REQUEST_KEY).mapValue(String.class).one().hasElement())
                .flatMap(cancelled -> budgets.databaseTime().map(now -> {
                    require(!cancelled && invocation.request().options().deadline().isAfter(now), INVALID_STATE);
                    return now;
                }));
    }

    private Mono<Void> requireQueueDeadline(R2dbcBudgetSettlementService.ExecutionFact fact) {
        if (!properties.scheduling().enabled()) return Mono.empty();
        return database.sql("SELECT queue_deadline FROM arte_ai_outbox WHERE message_key = :id")
                .bind("id", key(fact.executionId(), "DISPATCH", "0")).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(deadline -> budgets.databaseTime().doOnNext(now -> require(deadline > now.toEpochMilli(), INVALID_STATE))).then();
    }

    private Mono<StartedAttempt> createAttempt(Command command, R2dbcBudgetSettlementService.ExecutionFact fact, Instant at) {
        int number = Math.incrementExact(fact.nextAttempt());
        long fence = Math.incrementExact(fact.nextFence());
        var before = fact.invocation();
        require(number <= before.request().options().maxAttempts(), INVALID_STATE);
        var attempt = new Attempt(command.attemptId(), fact.executionId(), number, command.claim().workerId(), fence,
                at.plus(command.attemptLease()), 0, Attempt.State.CREATED, Attempt.Dispatch.NOT_STARTED, null, null,
                Usage.unknown(), null, at, at);
        var running = new Invocation(before.request(), before.requestDigest(), before.conversation(), before.contextSnapshotId(),
                before.replacesInvocationId(), Invocation.State.RUNNING, Math.incrementExact(before.version()),
                attempt.attemptId(), null, null, before.acceptedAt(), at);
        String invocationKey = key(fact.executionId());
        return database.sql("""
                        INSERT INTO arte_ai_lock (lock_key) VALUES (:key) ON DUPLICATE KEY UPDATE lock_key = lock_key
                        """).bind("key", key("attempt-id", attempt.attemptId())).then()
                .then(writeOne(database.sql("""
                        INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                        VALUES (:id, :invocation, :number, 'EXECUTE', :snapshot)
                        """).bind("id", key(attempt.attemptId())).bind("invocation", invocationKey).bind("number", number)
                        .bind("snapshot", codec.encode(attempt))).onErrorMap(DuplicateKeyException.class, failure -> rejected(IDEMPOTENCY_CONFLICT)))
                .then(writeOne(database.sql("""
                        UPDATE arte_ai_invocation SET next_attempt = :number, next_fence = :fence, workspace_snapshot = :snapshot
                        WHERE id_key = :id
                        """).bind("id", invocationKey).bind("number", number).bind("fence", fence).bind("snapshot", codec.encode(running))))
                .then(budgets.appendEvent(command.invocation().owner(), fact, attempt.attemptId(),
                        new ExecutionPayload.Status(Invocation.State.RUNNING), "status", Mono.just(at)))
                .then(startQueue(fact.executionId(), invocationKey))
                .thenReturn(new StartedAttempt(new R2dbcBudgetSettlementService.ExecutionFact(running, Math.incrementExact(fact.nextSequence()),
                        fact.writtenBytes(), number, fence), attempt));
    }

    private Mono<Void> startQueue(String executionId, String invocationKey) {
        if (!properties.scheduling().enabled()) return Mono.empty();
        return database.sql("""
                        SELECT work_class, space_key, subject_key, queue_reserved FROM arte_ai_outbox WHERE message_key = :id
                        """).bind("id", key(executionId, "DISPATCH", "0")).map((row, metadata) ->
                        row.get("queue_reserved", Integer.class) == 0 ? List.<String>of() : List.of(
                                key("queue-count", "global"), key("queue-count", "class", row.get("work_class", String.class)),
                                key("queue-count", "space", row.get("space_key", String.class)),
                                key("queue-count", "subject", row.get("subject_key", String.class))))
                .one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(keys -> {
                    if (keys.isEmpty()) return Mono.empty();
                    return database.sql("""
                                    SELECT reservations FROM arte_ai_queue_capacity WHERE counter_key IN (:keys)
                                    ORDER BY counter_key FOR UPDATE
                                    """).bind("keys", keys).mapValue(Long.class).all().collectList()
                            .flatMap(counts -> {
                                require(counts.size() == keys.size() && counts.stream().allMatch(count -> count > 0), INVALID_STATE);
                                return database.sql("""
                                                UPDATE arte_ai_queue_capacity SET reservations = reservations - 1
                                                WHERE reservations > 0 AND counter_key IN (:keys)
                                                """).bind("keys", keys).fetch().rowsUpdated()
                                        .doOnNext(updated -> require(updated == keys.size(), INVALID_STATE)).then();
                            });
                }).then(database.sql("""
                        UPDATE arte_ai_outbox SET queue_pending = 0, queue_reserved = 0 WHERE invocation_key = :id AND kind = 'DISPATCH'
                        """).bind("id", invocationKey).then());
    }

    private Mono<StoreOutcome<PreparedDispatch>> markDispatch(Command command, StartedAttempt running,
                                                             BudgetReservation reservation) {
        return validateClaim(command).then(budgets.databaseTime()).flatMap(now -> {
            var invocation = running.fact().invocation();
            var attempt = running.attempt();
            require(attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
            require(invocation.request().options().deadline().isAfter(now), INVALID_STATE);
            if (reservation != null) require(reservation.expiresAt().isAfter(now), INSUFFICIENT_BUDGET);
            var dispatched = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                    attempt.fencingToken(), attempt.leaseExpiresAt(), Math.incrementExact(attempt.version()), Attempt.State.RUNNING,
                    Attempt.Dispatch.MAY_HAVE_EXECUTED, key(attempt.attemptId(), "remote-request"), attempt.budgetReservationId(),
                    attempt.usage(), null, attempt.createdAt(), now);
            return writeOne(database.sql("UPDATE arte_ai_attempt SET workspace_snapshot = :snapshot WHERE id_key = :id")
                    .bind("id", key(attempt.attemptId())).bind("snapshot", codec.encode(dispatched)))
                    .thenReturn(StoreOutcome.applied(new PreparedDispatch(invocation, dispatched, true, command.billingPlan().mode())));
        });
    }

    private Mono<Void> validateClaim(Command command) {
        return outbox.validateClaim(command.claim()).doOnNext(outcome -> require(outcome.successful(), outcome.code())).then();
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 同一写事务内新建的运行状态及执行尝试。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:21 ✾
     */
    private record StartedAttempt(R2dbcBudgetSettlementService.ExecutionFact fact, Attempt attempt) {
    }

    /**
     * 在子调用派发事务内锁定的父 Run 状态与原始执行计划。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:40 ✾
     */
    private record ParentRun(ToolChatRun run, ToolChatRunSnapshot snapshot) {
    }
}
