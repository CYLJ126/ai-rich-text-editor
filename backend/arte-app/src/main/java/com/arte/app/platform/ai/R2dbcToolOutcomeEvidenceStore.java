package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.ExecutionCommands;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.tool.ToolExecutionRules;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.Case;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.Claim;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.State;
import com.arte.ainew.pojo.tool.ToolOutcomeEvidence;
import com.arte.ainew.pojo.tool.ToolResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolOutcomeEvidenceStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Supplier;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.LEASE_LOST;
import static com.arte.ainew.pojo.tool.ToolOutcomeCheck.DELAYS;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 复核原操作、执行围栏与容量许可，在同一物理事务内写入证据和终态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:53 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled", "ai-new-tool-outcome.enabled"}, havingValue = "true")
public final class R2dbcToolOutcomeEvidenceStore implements ToolOutcomeEvidenceStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcToolOutcomeClaimStore cases;
    private final R2dbcToolOutcomeRegistration snapshots;
    private final R2dbcExecutionResultStore results;
    private final R2dbcExecutionCompletionStore completions;
    private final ExecutionRecordCodec codec;
    private final Scheduler metadata;

    public R2dbcToolOutcomeEvidenceStore(DatabaseClient database, PublicTransactionRunner transactions, R2dbcBudgetSettlementService executions,
                                         R2dbcToolOutcomeClaimStore cases, R2dbcToolOutcomeRegistration snapshots,
                                         R2dbcExecutionResultStore results, R2dbcExecutionCompletionStore completions, ExecutionRecordCodec codec,
                                         @Qualifier("newAiPersistenceScheduler") Scheduler metadata) {
        this.database = database;
        this.transactions = transactions;
        this.executions = executions;
        this.cases = cases;
        this.snapshots = snapshots;
        this.results = results;
        this.completions = completions;
        this.codec = codec;
        this.metadata = metadata;
    }

    public Mono<ToolOutcomeEvidence> query(Claim claim, Supplier<Mono<ToolOutcomeEvidence>> read) {
        Objects.requireNonNull(read, "read");
        return transactions.required(() -> current(claim, true).then(Mono.defer(read))
                .switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)))
                .flatMap(evidence -> current(claim, true).thenReturn(evidence)));
    }

    @Override
    public Mono<Boolean> finish(Claim claim, ToolOutcomeEvidence evidence, String reason, boolean needsReview) {
        ContractChecks.text(reason, "outcome reason", 96);
        return transactions.required(() -> current(claim, false).then(executions.databaseTime()).flatMap(time -> {
            var job = claim.work();
            long at = time.toEpochMilli();
            requireEvidenceIdentity(claim, evidence);
            Mono<Void> update;
            if (needsReview) {
                update = cases.review(job, reason);
            } else if (evidence.decision() == ToolOutcomeEvidence.Decision.STILL_UNKNOWN || at >= job.queryDeadline()) {
                update = job.checks() >= DELAYS.size() || at >= job.validUntil() ? cases.review(job, "OUTCOME_LIMIT_REACHED")
                        : cases.save(job, job.changed(State.CHECKING, job.checks(), "", job.fence(), 0, 0,
                                Math.min(Math.addExact(at, DELAYS.get(job.checks()).toMillis()), job.validUntil()), reason, ""));
            } else {
                update = confirmEvidence(claim, evidence, at).then();
            }
            return update.then(release(job)).thenReturn(true);
        }));
    }

    private Mono<Void> current(Claim claim, boolean querying) {
        var expected = claim.work();
        return executions.lockInvocation(claim.owner(), expected.invocationId()).flatMap(fact ->
                cases.byKey(expected.invocationKey(), true).switchIfEmpty(Mono.error(() -> rejected(LEASE_LOST))).flatMap(job -> {
                    var invocation = fact.invocation();
                    require(job.equals(expected) && job.state() == State.CHECKING && invocation.equals(claim.invocation())
                            && invocation.state() == Invocation.State.UNKNOWN && job.attemptId().equals(invocation.activeAttemptId()), LEASE_LOST);
                    return executions.lockAttempt(job.attemptId()).switchIfEmpty(Mono.error(() -> rejected(LEASE_LOST))).flatMap(attempt ->
                            database.sql("SELECT purpose FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE")
                                    .bind("id", key(job.attemptId())).mapValue(String.class).one()
                                    .doOnNext(purpose -> require("RECONCILE".equals(purpose) && attempt.equals(claim.attempt()), LEASE_LOST))
                                    .switchIfEmpty(Mono.error(() -> rejected(LEASE_LOST)))
                                    .then(snapshots.snapshot(invocation)).doOnNext(snapshot -> require(snapshot.equals(claim.snapshot()), INVALID_STATE))
                                    .then(executions.databaseTime()).flatMap(now -> {
                                        long at = now.toEpochMilli();
                                        require(job.leaseUntil() > at && job.validUntil() > at && attempt.leaseExpiresAt().isAfter(now)
                                                && (!querying || job.queryDeadline() > at), LEASE_LOST);
                                        return currentPermit(job, at);
                                    }));
                }));
    }

    private Mono<Void> currentPermit(Case job, long now) {
        return database.sql("""
                        SELECT token FROM arte_ai_scheduling_permit WHERE message_key = :id AND token = :fence
                            AND work_class = 'OUTCOME_CHECK' AND space_key = :space AND provider_key = :provider
                            AND lease_until > :at FOR SHARE
                        """).bind("id", R2dbcToolOutcomeClaimStore.permitKey(job)).bind("fence", job.fence()).bind("space", job.spaceKey())
                .bind("provider", job.providerKey()).bind("at", now).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> rejected(LEASE_LOST))).then();
    }

    Mono<Boolean> confirmEvidence(Claim claim, ToolOutcomeEvidence evidence, long at) {
        requireEvidenceIdentity(claim, evidence);
        return Mono.fromCallable(() -> {
            validateResult(claim, evidence);
            var result = new InvocationResult.Tool(evidence.result());
            return CanonicalJson.normalize(codec.encode(result));
        }).subscribeOn(metadata).flatMap(encoded -> {
            var job = claim.work();
            var invocation = claim.invocation();
            long maximum = Math.min(claim.snapshot().policy().maxOutputBytes(), invocation.request().options().maxOutputBytes());
            if (encoded.getBytes(StandardCharsets.UTF_8).length > maximum) return cases.review(job, "OUTCOME_RESULT_LIMIT").thenReturn(false);
            String evidenceKey = key(evidence.reference(), evidence.digest(), evidence.decision().name());
            String resultKey = "tool-outcome-" + evidenceKey;
            return results.putToolOutcome(claim.owner(), invocation, claim.attempt(), resultKey, new InvocationResult.Tool(evidence.result()), encoded)
                    .flatMap(ref -> terminalState(claim, evidence).flatMap(state -> {
                        var completion = new ExecutionCommands.Complete(ExecutionCommands.Guard.from(claim.owner(), invocation, claim.attempt()),
                                resultKey, new ExecutionPayload.Terminal(state, ref, evidence.result().error()), claim.attempt().usage(),
                                "tool-outcome-evidence:" + evidenceKey);
                        return writeOne(database.sql("""
                                        INSERT INTO arte_ai_tool_outcome_evidence
                                            (invocation_key, evidence_key, check_no, decision, evidence_ref, evidence_digest, result_digest, recorded_at)
                                        VALUES (:id, :key, :check, :decision, :reference, :evidence, :result, :at)
                                        """).bind("id", job.invocationKey()).bind("key", evidenceKey).bind("check", job.checks())
                                .bind("decision", evidence.decision().name()).bind("reference", evidence.reference())
                                .bind("evidence", evidence.digest()).bind("result", ref.contentDigest()).bind("at", at))
                                .then(completions.commitToolOutcome(completion)).doOnNext(outcome -> require(outcome.successful(), outcome.code()))
                                .then(cases.save(job, job.changed(State.RESOLVED, job.checks(), "", job.fence(), 0, 0, job.nextCheck(),
                                        evidence.decision().name(), evidenceKey))).thenReturn(true);
                    }));
        });
    }

    private Mono<Invocation.State> terminalState(Claim claim, ToolOutcomeEvidence evidence) {
        if (evidence.result().outcome() == ToolResult.Outcome.SUCCEEDED) return Mono.just(Invocation.State.SUCCEEDED);
        if (evidence.decision() != ToolOutcomeEvidence.Decision.PROVEN_NOT_EXECUTED) return Mono.just(Invocation.State.FAILED);
        return database.sql("SELECT operation_key FROM arte_ai_operation WHERE invocation_key = :id AND operation_key = :cancel FOR UPDATE")
                .bind("id", claim.work().invocationKey()).bind("cancel", key("control-cancel-requested", "v1")).mapValue(String.class).one()
                .hasElement().map(cancelled -> cancelled ? Invocation.State.CANCELLED : Invocation.State.FAILED);
    }

    private static void requireEvidenceIdentity(Claim claim, ToolOutcomeEvidence evidence) {
        var job = claim.work();
        require(evidence.owner().equals(claim.owner()) && evidence.invocationId().equals(job.invocationId())
                && evidence.attemptId().equals(job.attemptId()) && evidence.operationKey().equals(job.operationKey()), INVALID_STATE);
    }

    private static void validateResult(Claim claim, ToolOutcomeEvidence evidence) {
        var result = evidence.result();
        require(result != null && result.sources().isEmpty() && result.artifacts().isEmpty()
                && result.callId().equals(claim.snapshot().request().input().callId()), INVALID_STATE);
        require(switch (evidence.decision()) {
            case CONFIRMED_SUCCEEDED -> result.outcome() == ToolResult.Outcome.SUCCEEDED;
            case CONFIRMED_FAILED -> result.outcome() == ToolResult.Outcome.FAILED;
            case PROVEN_NOT_EXECUTED -> result.outcome() == ToolResult.Outcome.FAILED && result.sideEffect() == ExecutionError.SideEffect.NONE;
            case STILL_UNKNOWN -> false;
        }, INVALID_STATE);
        var tool = claim.snapshot().binding().tool().tool();
        require(ToolExecutionRules.resultAllowed(tool.risk(), result), INVALID_STATE);
        var ref = tool.outputSchema();
        var schema = claim.snapshot().schemas().stream().filter(value -> value.definition().equals(ref)).findFirst().orElseThrow();
        require(ToolCatalogDigests.schema(schema.document()).equals(schema.checksum()), INVALID_STATE);
        if (result.output() != null) {
            require(new ToolSchemaValidator().compile(ref, schema.document(), ToolSchemaValidator.Purpose.OUTPUT)
                    .validate(result.output(), claim.invocation().request().options().maxOutputBytes()).valid(), INVALID_STATE);
        }
    }

    private Mono<Void> release(Case job) {
        return writeOne(database.sql("DELETE FROM arte_ai_scheduling_permit WHERE message_key = :id AND token = :fence")
                .bind("id", R2dbcToolOutcomeClaimStore.permitKey(job)).bind("fence", job.fence()));
    }
}
