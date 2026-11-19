package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.outcome.ToolOutcomeQueryRegistry;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.Case;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.Claim;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.State;
import com.arte.ainew.spi.persistence.ToolOutcomeClaimStore;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.ExecutionFact;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.Rejected;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.LEASE_LOST;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;
import static com.arte.ainew.pojo.tool.ToolOutcomeCheck.DELAYS;
import static com.arte.ainew.pojo.tool.ToolOutcomeCheck.LEASE;
import static com.arte.ainew.pojo.tool.ToolOutcomeCheck.QUERY_TIMEOUT;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 按调用、核对工作项、容量许可、原 Attempt 的顺序领取核对租约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:48 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled", "ai-new-tool-outcome.enabled"}, havingValue = "true")
public final class R2dbcToolOutcomeClaimStore implements ToolOutcomeClaimStore {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcToolOutcomeClaimStore.class);
    private static final int CANDIDATE_LIMIT = 256;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcToolOutcomeRegistration snapshots;
    private final ToolOutcomeQueryRegistry registry;
    private final int workerSlots;

    public R2dbcToolOutcomeClaimStore(DatabaseClient database, PublicTransactionRunner transactions, R2dbcBudgetSettlementService executions,
                                      R2dbcExecutionOutboxStore outbox, R2dbcToolOutcomeRegistration snapshots,
                                      ToolOutcomeQueryRegistry registry, NewAiExecutionProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.executions = executions;
        this.outbox = outbox;
        this.snapshots = snapshots;
        this.registry = registry;
        this.workerSlots = properties.scheduling().slots().outcomeCheck();
    }

    @Override
    public Mono<Case> find(ExecutionOwner owner, String invocationId) {
        ContractChecks.id(invocationId, "invocationId");
        return byKey(key(invocationId), false).filter(job -> ownerKey(owner).equals(job.ownerKey()) && invocationId.equals(job.invocationId()));
    }

    @Override
    public Mono<List<Claim>> claim(String worker, int limit) {
        ContractChecks.id(worker, "workerId");
        ContractChecks.range(limit, "outcome claims", 1, 64);
        return executions.databaseTime().flatMap(at -> database.sql("""
                        SELECT * FROM arte_ai_tool_outcome_check WHERE state = 'CHECKING' AND next_check <= :at AND lease_until <= :at
                        ORDER BY next_check, invocation_key LIMIT :limit
                        """).bind("at", at.toEpochMilli()).bind("limit", CANDIDATE_LIMIT).map((row, metadata) -> read(row)).all().collectList())
                .flatMapMany(Flux::fromIterable)
                .concatMap(candidate -> claimOne(candidate, worker).onErrorResume(error -> {
                    LOG.warn("AI_TOOL_OUTCOME claim failed invocationKey={} type={}", candidate.invocationKey(), error.getClass().getSimpleName());
                    return Mono.empty();
                })).take(Math.min(limit, workerSlots)).collectList();
    }

    private Mono<Claim> claimOne(Case candidate, String worker) {
        return transactions.required(() -> executions.lockInvocation(candidate.invocationId())
                .onErrorResume(Rejected.class, error -> error.code == NOT_FOUND ? Mono.empty() : Mono.error(error))
                .flatMap(fact -> byKey(candidate.invocationKey(), true).filter(job -> job.state() == State.CHECKING)
                        .flatMap(job -> executions.databaseTime().flatMap(at -> claim(fact, job, worker, at)))));
    }

    private Mono<Claim> claim(ExecutionFact fact, Case job, String worker, Instant time) {
        long at = time.toEpochMilli();
        if (job.leaseUntil() > at || job.nextCheck() > at) return Mono.empty();
        var invocation = fact.invocation();
        if (invocation.state() != Invocation.State.UNKNOWN) {
            return save(job, job.changed(State.RESOLVED, job.checks(), "", job.fence(), 0, 0, job.nextCheck(),
                    "ALREADY_CONFIRMED", job.evidenceKey())).then(Mono.empty());
        }
        var owner = ExecutionOwners.from(invocation.request().context());
        require(fact.executionId().equals(job.invocationId()) && ownerKey(owner).equals(job.ownerKey())
                && job.attemptId().equals(invocation.activeAttemptId()) && invocation.request().kind() == CapabilityDescriptor.Kind.TOOL, INVALID_STATE);
        boolean abandoned = !job.workerId().isEmpty();
        if (at >= job.validUntil() || !abandoned && job.checks() >= DELAYS.size()) return review(job, "OUTCOME_LIMIT_REACHED").then(Mono.empty());
        return snapshots.snapshot(invocation).flatMap(fixed -> {
            var adapter = registry.find(fixed);
            require(key(owner.tenantId(), owner.workspaceId()).equals(job.spaceKey())
                    && key(fixed.binding().tool().tool().providerId()).equals(job.providerKey()), INVALID_STATE);
            if (adapter.isEmpty() || !adapter.orElseThrow().operationKey(fixed).equals(job.operationKey()))
                return review(job, "OUTCOME_QUERY_UNSUPPORTED").then(Mono.empty());
            long nextFence = Math.incrementExact(job.fence()), until = Math.addExact(at, LEASE.toMillis());
            long query = abandoned ? job.queryDeadline() : Math.min(Math.addExact(at, QUERY_TIMEOUT.toMillis()), job.validUntil());
            var next = job.changed(State.CHECKING, abandoned ? job.checks() : job.checks() + 1, worker, nextFence, until,
                    query, job.nextCheck(), "CHECKING", job.evidenceKey());
            return outbox.claimOutcomePermit(permitKey(job), nextFence, job.spaceKey(), job.providerKey(), at, until)
                    .filter(Boolean::booleanValue).flatMap(ignored -> claimAttempt(fact, job, worker, time).flatMap(attempt ->
                            save(job, next).thenReturn(new Claim(next, invocation, attempt, fixed))));
        });
    }

    private Mono<Attempt> claimAttempt(ExecutionFact fact, Case job, String worker, Instant at) {
        String id = key(job.attemptId());
        return executions.lockAttempt(job.attemptId()).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(previous -> database.sql("SELECT purpose FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE")
                        .bind("id", id).mapValue(String.class).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(purpose -> {
                            require(previous.invocationId().equals(fact.executionId()) && previous.attemptId().equals(job.attemptId())
                                    && previous.state() == Attempt.State.UNKNOWN && previous.dispatch() != Attempt.Dispatch.NOT_STARTED
                                    && previous.fencingToken() <= fact.nextFence(), INVALID_STATE);
                            require(!"RECONCILE".equals(purpose) || !previous.leaseExpiresAt().isAfter(at), LEASE_LOST);
                            long fence = Math.incrementExact(fact.nextFence());
                            var next = new Attempt(previous.attemptId(), previous.invocationId(), previous.attemptNumber(), worker, fence,
                                    at.plus(LEASE), Math.incrementExact(previous.version()), previous.state(), previous.dispatch(), previous.remoteRequestId(),
                                    previous.budgetReservationId(), previous.usage(), previous.error(), previous.createdAt(), at);
                            var changePurpose = "RECONCILE".equals(purpose) ? Mono.<Void>empty() : writeOne(database.sql("""
                                            UPDATE arte_ai_attempt SET purpose = 'RECONCILE' WHERE id_key = :id
                                            """).bind("id", id));
                            return executions.saveAttempt(next).then(changePurpose)
                                    .then(executions.saveInvocation(fact.invocation(), fence)).thenReturn(next);
                        }));
    }

    Mono<Case> byKey(String id, boolean lock) {
        return database.sql("SELECT * FROM arte_ai_tool_outcome_check WHERE invocation_key = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", id).map((row, metadata) -> read(row)).one();
    }

    Mono<Void> save(Case job, Case next) {
        return writeOne(database.sql("""
                        UPDATE arte_ai_tool_outcome_check
                        SET state = :state, check_count = :checked, version_no = :version, worker_id = :worker, fence = :fence, lease_until = :lease,
                            query_deadline = :query, next_check = :next, last_code = :code, evidence_key = :evidence
                        WHERE invocation_key = :id AND version_no = :expected
                        """).bind("state", next.state().name()).bind("checked", next.checks()).bind("version", next.version())
                .bind("worker", next.workerId()).bind("fence", next.fence()).bind("lease", next.leaseUntil()).bind("query", next.queryDeadline())
                .bind("next", next.nextCheck()).bind("code", next.lastCode()).bind("evidence", next.evidenceKey())
                .bind("id", job.invocationKey()).bind("expected", job.version()));
    }

    Mono<Void> review(Case job, String code) {
        return save(job, job.changed(State.NEEDS_REVIEW, job.checks(), "", job.fence(), 0, 0, job.nextCheck(), code, job.evidenceKey()));
    }

    static String permitKey(Case job) {
        return key("tool-outcome-permit", job.invocationId());
    }

    private static Case read(Row row) {
        var job = new Case(row.get("invocation_key", String.class), row.get("invocation_id", String.class), row.get("owner_key", String.class),
                row.get("attempt_id", String.class), row.get("operation_key", String.class), row.get("space_key", String.class),
                row.get("provider_key", String.class), State.valueOf(row.get("state", String.class)), row.get("check_count", Integer.class),
                row.get("version_no", Long.class), row.get("worker_id", String.class), row.get("fence", Long.class), row.get("lease_until", Long.class),
                row.get("query_deadline", Long.class), row.get("next_check", Long.class), row.get("created_at", Long.class),
                row.get("valid_until", Long.class), row.get("last_code", String.class), row.get("evidence_key", String.class));
        require(key(job.invocationId()).equals(job.invocationKey()), INVALID_STATE);
        return job;
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
