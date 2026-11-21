package com.arte.app.platform.ai;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.application.tool.binding.ToolBindingConstraints;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.generation.GenerationRequest;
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
import com.arte.app.platform.ai.R2dbcExecutionAttemptStore.StartedAttempt;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;

/**
 * 在同一响应式事务内准备工具及 Run 子模型的执行尝试、预算预留与派发标记。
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
    private final R2dbcExecutionAttemptStore attempts;

    public R2dbcToolDispatchPreparation(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                        R2dbcExecutionOutboxStore outbox, R2dbcBudgetSettlementService budgets,
                                        NewAiExecutionProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.outbox = outbox;
        this.budgets = budgets;
        this.attempts = new R2dbcExecutionAttemptStore(database, transactions, codec, outbox, budgets, properties);
    }

    @Override
    public Mono<StoreOutcome<PreparedDispatch>> prepareDispatch(Command command) {
        var expected = command.invocation();
        return transactions.required(() -> budgets.lockInvocation(expected.owner(), expected.invocationId())
                        .flatMap(fact -> prepare(command, fact)))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class,
                        failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    @Override
    public Mono<StoreOutcome<PreparedDispatch>> prepareGenerationDispatch(Command command, Supplier<Mono<Void>> authorization) {
        Objects.requireNonNull(authorization, "authorization");
        var expected = command.invocation();
        return transactions.required(() -> Mono.defer(authorization)
                        .then(budgets.lockInvocation(expected.owner(), expected.invocationId()))
                        .flatMap(fact -> {
                            var request = fact.invocation().request();
                            require(fact.invocation().version() == expected.expectedVersion(), VERSION_CONFLICT);
                            require(request.kind() == CapabilityDescriptor.Kind.GENERATION && request.context().parentExecutionId() != null
                                    && command.billingPlan() instanceof Charge, INVALID_STATE);
                            return validateClaim(command).then(Mono.defer(() -> lockRun(fact.invocation(), command.billingPlan(), null)))
                                    .flatMap(balances -> prepare(command, fact, balances));
                        }))
                .onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<PreparedDispatch>> prepare(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        var invocation = fact.invocation();
        require(invocation.version() == command.invocation().expectedVersion(), VERSION_CONFLICT);
        require(invocation.request().kind() == CapabilityDescriptor.Kind.TOOL, INVALID_STATE);
        return validateClaim(command).then(Mono.defer(() -> lockRun(invocation, command.billingPlan(), null)))
                .flatMap(balances -> prepare(command, fact, balances));
    }

    private Mono<StoreOutcome<PreparedDispatch>> prepare(Command command, R2dbcBudgetSettlementService.ExecutionFact fact,
                                                        List<ToolChatBudget> runBalances) {
        var invocation = fact.invocation();
        var billing = command.billingPlan();
        boolean free = billing instanceof Free;
        boolean tool = invocation.request().kind() == CapabilityDescriptor.Kind.TOOL;
        String budgetRef = invocation.request().context().budgetRef();
        var create = new ExecutionCommands.CreateAttempt(command.invocation(), command.attemptId(),
                command.claim().workerId(), command.attemptLease());
        return Mono.defer(() -> {
                    if (free) {
                        require(budgetRef == null, INVALID_STATE);
                        return Mono.empty();
                    }
                    require(budgetRef != null, NOT_FOUND);
                    return tool ? requirePaidQuote(command, fact) : Mono.empty();
                })
                .then(Mono.defer(() -> tool ? verifyStart(command, fact) : attempts.verifyGeneration(create, fact)))
                .flatMap(at -> attempts.start(create, fact, at))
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

    Mono<Void> requireRunAdmission(Invocation invocation, ToolExecutionSnapshot snapshot) {
        var price = snapshot.binding().tool().tool().price();
        BillingPlan billing = price == null ? new Free() : new Charge(price.perCall(), price.rate(), java.time.Duration.ofHours(1));
        return lockRun(invocation, billing, snapshot).then();
    }

    Mono<Void> requireRunGenerationAdmission(Invocation invocation) {
        return lockRun(invocation, null, null).then();
    }

    private Mono<List<ToolChatBudget>> lockRun(Invocation invocation, BillingPlan billing, ToolExecutionSnapshot admission) {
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
                                SELECT command_key FROM arte_ai_tool_chat_run_command WHERE run_key = :run AND command_key = :cancel FOR UPDATE
                                """).bind("run", runKey).bind("cancel", ToolChatCommands.CANCEL_MARKER).mapValue(String.class)
                        .one().hasElement().flatMap(cancelled -> budgets.databaseTime().flatMap(now -> {
                            require(!cancelled && parentRun.snapshot().context().deadline().isAfter(now), INVALID_STATE);
                            return verifyRunStep(billing, invocation, parentRun);
                        })).then(budgets.lockRunBudget(parent))
                        .doOnNext(balances -> {
                            require(balances.stream().map(ToolChatBudget::limit).toList().equals(parentRun.snapshot().budgetPlan().limits()), INVALID_STATE);
                            require(balances.stream().noneMatch(ToolChatBudget::blocked), INVALID_STATE);
                            if (admission != null) requireFixedRunTool(parentRun.snapshot(), admission);
                        }));
    }

    private void requireFixedRunTool(ToolChatRunSnapshot root, ToolExecutionSnapshot child) {
        var entry = root.tools().tool(child.request().input().tool());
        require(entry.binding().equals(child.binding())
                && ToolBindingConstraints.intersect(entry.policy(), child.policy()).equals(child.policy())
                && child.schemas().contains(entry.inputSchema()), INVALID_STATE);
    }

    private Mono<Void> verifyRunStep(BillingPlan billing, Invocation invocation, ParentRun parent) {
        var input = invocation.request();
        var root = parent.run();
        String executionId = input.context().executionId();
        return database.sql("SELECT child_key, run_key, payload_digest, snapshot FROM arte_ai_tool_chat_run_step WHERE child_key = :key FOR UPDATE")
                .bind("key", key(executionId)).map((row, metadata) -> {
                    require(key(root.runId()).equals(row.get("run_key", String.class))
                            && key(executionId).equals(row.get("child_key", String.class)), INVALID_STATE);
                    return budgets.decode(row.get("snapshot", String.class), row.get("payload_digest", String.class), ToolChatStep.class);
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .doOnNext(step -> {
                    require(step.runId().equals(root.runId()) && step.childExecutionId().equals(executionId)
                            && step.roundIndex() == root.checkpoint().roundIndex(), INVALID_STATE);
                    ToolChatBudgetPlan.Selection selection;
                    try {
                        selection = parent.snapshot().budgetPlan().selection(input.binding());
                    } catch (IllegalArgumentException missing) {
                        throw rejected(INVALID_STATE);
                    }
                    var mode = billing == null ? BillingMode.CHARGE : billing.mode();
                    require(selection.capability().equals(input.capability()) && selection.kind() == input.kind()
                            && selection.mode() == mode
                            && Objects.equals(selection.budgetRef(), input.context().budgetRef()), INVALID_STATE);
                    if (input.kind() == CapabilityDescriptor.Kind.GENERATION) {
                        requireModelStep(invocation, parent, step, selection, billing);
                        return;
                    }
                    require((root.checkpoint().phase() == ToolChatRun.Phase.WAITING_TOOLS || root.checkpoint().phase() == ToolChatRun.Phase.WAITING_APPROVAL)
                            && step.input() instanceof ToolChatStep.Tool && input.input() instanceof ToolInvocation, INVALID_STATE);
                    if (billing instanceof Charge charge) {
                        require(selection.toolPrice() != null && selection.rate().equals(charge.rate())
                                && selection.toolPrice().perCall().equals(charge.amount()), INVALID_STATE);
                    }
                    var call = ((ToolChatStep.Tool) step.input()).call();
                    var actual = (ToolInvocation) input.input();
                    require(call.callId().equals(actual.callId()) && call.tool().equals(actual.tool())
                            && call.arguments().equals(actual.arguments()), INVALID_STATE);
                }).then();
    }

    private static void requireModelStep(Invocation invocation, ParentRun parent, ToolChatStep step,
                                         ToolChatBudgetPlan.Selection selection, BillingPlan billing) {
        require(parent.run().checkpoint().phase() == ToolChatRun.Phase.WAITING_MODEL
                && step.input() instanceof ToolChatStep.Model && invocation.request().input() instanceof GenerationRequest, INVALID_STATE);
        var snapshot = ((ToolChatStep.Model) step.input()).context();
        var request = (GenerationRequest) invocation.request().input();
        require(Objects.equals(invocation.contextSnapshotId(), snapshot.snapshotId()) && request.messages().equals(snapshot.messages())
                && request.options().equals(parent.snapshot().generation()) && request.tools().equals(parent.snapshot().tools().descriptions()), INVALID_STATE);
        if (billing instanceof Charge charge) {
            require(charge.rate().equals(selection.rate()), RATE_MISMATCH);
            require(charge.amount().equals(selection.price().quote(snapshot.budget().maxInputTokens(), request.options().maxOutputTokens())), INVALID_STATE);
        }
    }

    private Mono<Void> requirePaidQuote(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        return frozenSnapshot(command.invocation().owner(), fact.invocation()).flatMap(snapshot -> {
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

    Mono<ToolExecutionSnapshot> frozenSnapshot(ExecutionOwner owner, Invocation invocation) {
        return database.sql("""
                        SELECT payload_digest, snapshot, request_digest, submission_digest, binding_key, idempotency_key
                        FROM arte_ai_tool_execution_snapshot WHERE invocation_key = :id AND owner_key = :owner
                        """).bind("id", key(invocation.request().context().executionId())).bind("owner", ownerKey(owner))
                .map((row, metadata) -> {
                    String encoded = row.get("snapshot", String.class);
                    require(CanonicalJson.sha256(encoded).equals(row.get("payload_digest", String.class)), INVALID_STATE);
                    var snapshot = codec.decode(encoded, ToolExecutionSnapshot.class);
                    require(snapshot.request().equals(invocation.request())
                            && snapshot.requestDigest().equals(invocation.requestDigest())
                            && snapshot.requestDigest().equals(row.get("request_digest", String.class))
                            && snapshot.submissionDigest().equals(row.get("submission_digest", String.class))
                            && key(snapshot.input().bindingId()).equals(row.get("binding_key", String.class))
                            && key(snapshot.request().context().idempotencyKey()).equals(row.get("idempotency_key", String.class)), INVALID_STATE);
                    return snapshot;
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)));
    }

    Mono<ToolExecutionSnapshot> approvedSnapshot(ExecutionOwner owner, Invocation invocation) {
        String executionId = invocation.request().context().executionId();
        return database.sql("""
                        SELECT owner_key, approval_key, state, version_no, expires_at, payload_digest, snapshot
                        FROM arte_ai_tool_approval WHERE invocation_key = :id FOR UPDATE
                        """).bind("id", key(executionId)).map((row, metadata) -> {
                    String encoded = row.get("snapshot", String.class);
                    require(CanonicalJson.sha256(encoded).equals(row.get("payload_digest", String.class)), INVALID_STATE);
                    var approval = codec.decode(encoded, ToolApproval.class);
                    require(approval.state() == ToolApproval.State.APPROVED && approval.invocationId().equals(executionId)
                            && approval.owner().equals(owner)
                            && ownerKey(approval.owner()).equals(row.get("owner_key", String.class))
                            && key(approval.approvalId()).equals(row.get("approval_key", String.class))
                            && approval.state().name().equals(row.get("state", String.class))
                            && approval.version() == row.get("version_no", Long.class)
                            && approval.plan().expiresAt().toEpochMilli() == row.get("expires_at", Long.class), INVALID_STATE);
                    return approval;
                }).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(approval -> frozenSnapshot(owner, invocation).doOnNext(snapshot -> {
                    require(approval.subjectDigest().equals(ToolApproval.digest(snapshot, approval.plan())), INVALID_STATE);
                    approval.plan().requireMatches(snapshot);
                }));
    }

    Mono<Void> verifyApprovedDispatch(GatewayCall<ToolInvocation> call) {
        return transactions.required(() -> lockApprovedWrite(call))
                .onErrorMap(R2dbcBudgetSettlementService.Rejected.class,
                        error -> new org.springframework.security.access.AccessDeniedException("Current approval or Attempt rejected", error));
    }

    Mono<Void> lockApprovedWrite(GatewayCall<ToolInvocation> call) {
        var context = call.request().context();
        var owner = ExecutionOwners.from(context);
        return transactions.requireWritable().then(budgets.lockInvocation(owner, context.executionId()))
                .flatMap(fact -> {
                    var invocation = fact.invocation();
                    require(invocation.request().equals(call.request()) && invocation.state() == Invocation.State.RUNNING
                            && call.attempt().attemptId().equals(invocation.activeAttemptId()), INVALID_STATE);
                    return approvedSnapshot(owner, invocation).flatMap(fixed -> {
                        require(fixed.binding().resolvedBinding().equals(call.binding()), INVALID_STATE);
                        return requireWriteLive(call);
                    });
                });
    }

    Mono<Void> requireWriteLive(GatewayCall<ToolInvocation> call) {
        return transactions.requireWritable().then(budgets.lockAttempt(call.attempt().attemptId()))
                .switchIfEmpty(Mono.error(() -> rejected(LEASE_LOST)))
                .flatMap(attempt -> writeCancelled(call.request().context().executionId()).flatMap(cancelled -> budgets.databaseTime().doOnNext(now -> {
                    require(attempt.attemptId().equals(call.attempt().attemptId())
                            && attempt.invocationId().equals(call.request().context().executionId())
                            && Objects.equals(attempt.remoteRequestId(), call.attempt().remoteRequestId())
                            && attempt.fencingToken() == call.attempt().fencingToken()
                            && attempt.workerId().equals(call.attempt().workerId())
                            && attempt.state() == Attempt.State.RUNNING && attempt.dispatch() == Attempt.Dispatch.MAY_HAVE_EXECUTED
                            && attempt.leaseExpiresAt().isAfter(now), LEASE_LOST);
                    require(!cancelled && call.request().options().deadline().isAfter(now), INVALID_STATE);
                }))).then();
    }

    private Mono<Boolean> writeCancelled(String invocationId) {
        return database.sql("""
                SELECT operation_key FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :cancel
                """).bind("id", key(invocationId)).bind("cancel", CANCEL_REQUEST_KEY)
                .mapValue(String.class).one().hasElement();
    }

    private Mono<Instant> verifyStart(Command command, R2dbcBudgetSettlementService.ExecutionFact fact) {
        var invocation = fact.invocation();
        require(invocation.activeAttemptId() == null && !invocation.state().terminal()
                && invocation.state() != Invocation.State.WAITING_APPROVAL, INVALID_STATE);
        var approval = invocation.state() == Invocation.State.QUEUED
                ? approvedSnapshot(command.invocation().owner(), invocation).then() : Mono.<Void>empty();
        return approval.then(attempts.requireQueueDeadline(fact))
                .then(writeCancelled(fact.executionId()))
                .flatMap(cancelled -> budgets.databaseTime().map(now -> {
                    require(!cancelled && invocation.request().options().deadline().isAfter(now), INVALID_STATE);
                    return now;
                }));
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
            return budgets.saveAttempt(dispatched)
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
     * 在子调用派发事务内锁定的父 Run 状态与原始执行计划。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:40 ✾
     */
    private record ParentRun(ToolChatRun run, ToolChatRunSnapshot snapshot) {
    }
}
