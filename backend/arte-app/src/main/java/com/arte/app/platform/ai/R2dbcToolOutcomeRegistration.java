package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.outcome.ToolOutcomeQueryRegistry;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.Case;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.State;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.function.Supplier;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.tool.ToolOutcomeCheck.DELAYS;
import static com.arte.ainew.pojo.tool.ToolOutcomeCheck.WINDOW;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 在 UNKNOWN 工具终态的原事务内登记一次核对工作项，保留原执行时间窗和证据要求。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 19:11 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled", "ai-new-tool-outcome.enabled"}, havingValue = "true")
public final class R2dbcToolOutcomeRegistration {
    private final DatabaseClient database;
    private final R2dbcToolDispatchPreparation preparation;
    private final ToolOutcomeQueryRegistry registry;

    public R2dbcToolOutcomeRegistration(DatabaseClient database, R2dbcToolDispatchPreparation preparation, ToolOutcomeQueryRegistry registry) {
        this.database = database;
        this.preparation = preparation;
        this.registry = registry;
    }

    static Mono<Void> registerIfUnknownTool(ObjectProvider<R2dbcToolOutcomeRegistration> components, Invocation invocation, Attempt attempt) {
        if (invocation.state() != Invocation.State.UNKNOWN || invocation.request().kind() != CapabilityDescriptor.Kind.TOOL) return Mono.empty();
        return Mono.defer(() -> {
            var storage = components.getIfAvailable();
            return storage == null ? Mono.empty() : storage.register(invocation, () -> Mono.just(attempt)).then();
        });
    }

    Mono<Boolean> register(Invocation invocation, Supplier<Mono<Attempt>> originalAttempt) {
        var owner = ExecutionOwners.from(invocation.request().context());
        String execution = invocation.request().context().executionId();
        return database.sql("SELECT invocation_key FROM arte_ai_tool_outcome_check WHERE invocation_key = :id FOR UPDATE")
                .bind("id", key(execution)).mapValue(String.class).one().hasElement().flatMap(found -> {
                    if (found) return Mono.just(false);
                    return Mono.defer(originalAttempt).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(attempt -> {
                        require(execution.equals(attempt.invocationId()) && invocation.activeAttemptId().equals(attempt.attemptId())
                                && attempt.state() == Attempt.State.UNKNOWN, INVALID_STATE);
                        return snapshot(invocation).flatMap(frozen -> insert(owner, attempt, frozen)).thenReturn(true);
                    });
                });
    }

    Mono<ToolExecutionSnapshot> snapshot(Invocation invocation) {
        var owner = ExecutionOwners.from(invocation.request().context());
        return preparation.frozenSnapshot(owner, invocation).flatMap(frozen ->
                frozen.policy().approvalMode() == ToolExecutionPolicy.ApprovalMode.NONE ? Mono.just(frozen)
                        : preparation.approvedSnapshot(owner, invocation).doOnNext(approved -> require(approved.equals(frozen), INVALID_STATE)));
    }

    private Mono<Void> insert(ExecutionOwner owner, Attempt attempt, ToolExecutionSnapshot frozen) {
        var adapter = registry.find(frozen);
        long created = attempt.updatedAt().toEpochMilli();
        var job = new Case(key(attempt.invocationId()), attempt.invocationId(), key(owner.tenantId(), owner.workspaceId(), owner.subjectId()),
                attempt.attemptId(), adapter.map(value -> value.operationKey(frozen)).orElse(""),
                key(owner.tenantId(), owner.workspaceId()), key(frozen.binding().tool().tool().providerId()),
                adapter.isPresent() ? State.CHECKING : State.NEEDS_REVIEW, 0, 0, "", 0, 0, 0,
                Math.addExact(created, DELAYS.getFirst().toMillis()), created, Math.addExact(created, WINDOW.toMillis()),
                adapter.isPresent() ? "WAITING" : "OUTCOME_QUERY_UNSUPPORTED", "");
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_tool_outcome_check (invocation_key, invocation_id, owner_key, attempt_id, operation_key,
                            space_key, provider_key, state, check_count, version_no, worker_id, fence, lease_until, query_deadline,
                            next_check, created_at, valid_until, last_code, evidence_key)
                        VALUES (:key, :id, :owner, :attempt, :operation, :space, :provider, :state, 0, 0, '', 0, 0, 0,
                            :next, :created, :valid, :code, '')
                        """).bind("key", job.invocationKey()).bind("id", job.invocationId())
                .bind("owner", job.ownerKey()).bind("attempt", job.attemptId()).bind("operation", job.operationKey())
                .bind("space", job.spaceKey()).bind("provider", job.providerKey()).bind("state", job.state().name())
                .bind("next", job.nextCheck()).bind("created", job.createdAt()).bind("valid", job.validUntil()).bind("code", job.lastCode()));
    }
}
