package com.arte.app.platform.ai;

import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.ExecutionCommands.CompleteBeforeAttempt;
import com.arte.ainew.pojo.execution.ExecutionCommands.Version;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.spi.persistence.ToolApprovalExpiryStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;

/**
 * 使用数据库时钟与调用锁收尾到期审批，原子提交审批状态、待办清除及调用终态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:46 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolApprovalExpiryStore implements ToolApprovalExpiryStore {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcToolApprovalExpiryStore.class);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcToolApprovalReadStore approvals;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcToolDispatchPreparation snapshots;
    private final R2dbcExecutionCompletionStore completions;

    public R2dbcToolApprovalExpiryStore(DatabaseClient database, PublicTransactionRunner transactions, R2dbcToolApprovalReadStore approvals,
                                         R2dbcBudgetSettlementService executions, R2dbcToolDispatchPreparation snapshots,
                                         R2dbcExecutionCompletionStore completions) {
        this.database = database;
        this.transactions = transactions;
        this.approvals = approvals;
        this.executions = executions;
        this.snapshots = snapshots;
        this.completions = completions;
    }

    @Override
    public Mono<Integer> expire(int limit) {
        ContractChecks.range(limit, "approval expiry batch", 1, 256);
        return executions.databaseTime().flatMapMany(now -> database.sql("""
                        SELECT invocation_key FROM arte_ai_tool_approval
                        WHERE state = 'PENDING' AND expires_at <= :now ORDER BY expires_at, invocation_key LIMIT :limit
                        """).bind("now", now.toEpochMilli()).bind("limit", limit).mapValue(String.class).all())
                .collectList().flatMapIterable(keys -> keys)
                .concatMap(id -> expireOne(id).onErrorResume(error -> {
                    LOG.warn("AI tool approval expiry failed, invocationKey={}, type={}", id, error.getClass().getName());
                    return Mono.just(0);
                })).reduce(0, Integer::sum);
    }

    private Mono<Integer> expireOne(String id) {
        return transactions.required(() -> approvals.byKey(id, false).flatMap(pointer ->
                executions.lockInvocation(pointer.owner(), pointer.invocationId()).flatMap(fact -> approvals.byKey(id, true)
                        .filter(approval -> approval.state() == ToolApproval.State.PENDING)
                        .flatMap(approval -> executions.databaseTime().flatMap(now -> now.isBefore(approval.plan().expiresAt())
                                ? Mono.empty() : finish(approval, fact.invocation())))))).defaultIfEmpty(0);
    }

    private Mono<Integer> finish(ToolApproval approval, Invocation invocation) {
        require(invocation.state() == Invocation.State.WAITING_APPROVAL && invocation.activeAttemptId() == null, INVALID_STATE);
        var error = new ExecutionError("TOOL_APPROVAL_EXPIRED", ExecutionError.Phase.INVOCATION, false, ExecutionError.SideEffect.NONE,
                ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
        var terminal = new ExecutionPayload.Terminal(Invocation.State.TIMED_OUT, null, error);
        var command = new CompleteBeforeAttempt(new Version(approval.owner(), approval.invocationId(), invocation.version()),
                "tool-approval-completion", terminal);
        return snapshots.frozenSnapshot(approval.owner(), invocation).doOnNext(snapshot -> {
                    require(approval.subjectDigest().equals(ToolApproval.digest(snapshot, approval.plan())), INVALID_STATE);
                    approval.plan().requireMatches(snapshot);
                }).then(completions.commitCompletion(command))
                .flatMap(saved -> saved.successful() ? Mono.just(1) : Mono.error(rejected(saved.code())));
    }
}
