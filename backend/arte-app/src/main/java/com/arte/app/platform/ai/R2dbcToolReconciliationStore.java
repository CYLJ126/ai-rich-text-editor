package com.arte.app.platform.ai;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.application.tool.outcome.ToolOutcomeQueryRegistry;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationResult;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.Case;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.Claim;
import com.arte.ainew.pojo.tool.ToolOutcomeCheck.State;
import com.arte.ainew.pojo.tool.ToolOutcomeEvidence;
import com.arte.ainew.pojo.tool.ToolReconciliation;
import com.arte.ainew.pojo.tool.ToolReconciliation.Action;
import com.arte.ainew.pojo.tool.ToolReconciliation.Audit;
import com.arte.ainew.pojo.tool.ToolReconciliation.Command;
import com.arte.ainew.pojo.tool.ToolReconciliation.Detail;
import com.arte.ainew.pojo.tool.ToolReconciliation.Receipt;
import com.arte.ainew.pojo.tool.ToolReconciliation.Review;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.auth.ToolManagementAccess.Operation;
import com.arte.ainew.spi.auth.ToolManagementAccess.Permit;
import com.arte.ainew.spi.persistence.ToolReconciliationStore;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.ExecutionFact;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.Rejected;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.NOT_FOUND;
import static com.arte.ainew.pojo.tool.ToolOutcomeCheck.DELAYS;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.rejected;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;
import static com.arte.core.enums.ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT;
import static com.arte.core.enums.ResultCodeEnum.AI_NOT_FOUND;
import static com.arte.core.enums.ResultCodeEnum.AI_VERSION_CONFLICT;

/**
 * 在原调用锁内处理人工认领、证据复核、决定、审计和提醒。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:57 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled", "ai-new-tool-outcome.enabled"}, havingValue = "true")
public final class R2dbcToolReconciliationStore implements ToolReconciliationStore {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcToolReconciliationStore.class);
    private static final long ALERT_COOLDOWN = Duration.ofMinutes(5).toMillis();
    private static final Set<String> READ = Set.of(AdmissionAuthorization.READ);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcToolOutcomeClaimStore cases;
    private final R2dbcToolOutcomeRegistration snapshots;
    private final R2dbcToolOutcomeEvidenceStore evidence;
    private final R2dbcExecutionResultStore results;
    private final ToolOutcomeQueryRegistry registry;

    public R2dbcToolReconciliationStore(DatabaseClient database, PublicTransactionRunner transactions, R2dbcBudgetSettlementService executions,
                                       R2dbcExecutionOutboxStore outbox, R2dbcToolOutcomeClaimStore cases, R2dbcToolOutcomeRegistration snapshots,
                                       R2dbcToolOutcomeEvidenceStore evidence, R2dbcExecutionResultStore results, ToolOutcomeQueryRegistry registry) {
        this.database = database;
        this.transactions = transactions;
        this.executions = executions;
        this.outbox = outbox;
        this.cases = cases;
        this.snapshots = snapshots;
        this.evidence = evidence;
        this.results = results;
        this.registry = registry;
    }

    @Override
    public Mono<Detail> reconciliation(Permit permit, String id, boolean managed) {
        ContractChecks.id(id, "invocationId");
        return transactions.required(() -> detail(permit, id, managed)).map(LockedDetail::detail);
    }

    @Override
    public Mono<ToolReconciliation.Page> reconciliations(Permit permit, String cursor, int limit) {
        if (cursor != null) ContractChecks.digest(cursor, "cursor");
        ContractChecks.range(limit, "review page size", 1, 20);
        String space = key(permit.owner().tenantId(), permit.owner().workspaceId());
        return transactions.required(() -> requirePermit(permit, true).thenMany(database.sql("""
                                SELECT invocation_id FROM arte_ai_tool_outcome_check
                                WHERE space_key = :space AND state <> 'RESOLVED' AND invocation_key > :after ORDER BY invocation_key LIMIT :limit
                                """).bind("space", space).bind("after", cursor == null ? "" : cursor).bind("limit", limit + 1)
                        .mapValue(String.class).all()).collectList())
                .flatMap(candidates -> Flux.fromIterable(candidates.stream().limit(limit).toList())
                        .concatMap(id -> reconciliation(permit, id, true)).collectList().map(visible -> {
                            boolean exhausted = candidates.size() <= limit;
                            return new ToolReconciliation.Page(visible, exhausted || visible.isEmpty() ? null : visible.getLast().work().invocationKey(), exhausted);
                        }));
    }

    @Override
    public Mono<ToolOutcomeEvidence> reviewEvidence(Permit permit, String id) {
        ContractChecks.id(id, "invocationId");
        return transactions.required(() -> detail(permit, id, true).flatMap(locked -> {
            if (!locked.detail().mayConfirm()) throw new AccessDeniedException("Independent assigned reviewer required");
            return readEvidence(locked);
        }));
    }

    @Override
    public Mono<Receipt> reviewCommand(Permit permit, String operation, Command command) {
        ContractChecks.id(operation, "Idempotency-Key");
        var actor = permit.owner();
        String id = key("tool-review", actor.tenantId(), actor.workspaceId(), actor.subjectId(), operation);
        String digest = CanonicalJson.digest(command);
        return transactions.required(() -> detail(permit, command.invocationId(), true).flatMap(locked ->
                outbox.lockKey(key("tool-review-command", id)).then(audit(id))
                        .map(previous -> {
                            if (!previous.actorId().equals(actor.subjectId()) || !previous.invocationKey().equals(locked.detail().work().invocationKey())
                                    || !previous.requestDigest().equals(digest)) throw reject(AI_IDEMPOTENCY_CONFLICT);
                            return receipt(previous, command.invocationId());
                        }).switchIfEmpty(Mono.defer(() -> executions.databaseTime().flatMap(now ->
                                apply(locked, actor.subjectId(), command, now).flatMap(outcome ->
                                        writeAudit(id, digest, actor.subjectId(), locked, command, outcome, now.toEpochMilli())))))));
    }

    private Mono<String> apply(LockedDetail locked, String actor, Command command, Instant now) {
        var detail = locked.detail();
        var job = detail.work();
        var invocation = detail.invocation();
        var review = detail.review();
        long at = now.toEpochMilli();
        if (!command.attemptId().equals(job.attemptId()) || !command.operationKey().equals(job.operationKey()))
            throw new IllegalArgumentException("Original outcome identity mismatch");
        if (job.version() != command.expectedVersion() || invocation.version() != command.expectedInvocationVersion()) throw reject(AI_VERSION_CONFLICT);
        if (actor.equals(ExecutionOwners.from(invocation.request().context()).subjectId()) && command.action() != Action.REQUEST_CHECK)
            throw new AccessDeniedException("Requester cannot verify own outcome");
        return switch (command.action()) {
            case CLAIM -> {
                if (job.state() == State.RESOLVED || job.leaseUntil() > at) throw reject(AI_VERSION_CONFLICT);
                yield saveReview(new Review(job.invocationKey(), actor, at, command.nextStep(), review.dueAt(), review.alertedAt()))
                        .then(cases.save(job, job.changed(job.state(), job.checks(), job.workerId(), job.fence(), job.leaseUntil(),
                                job.queryDeadline(), job.nextCheck(), "REVIEW_ASSIGNED", job.evidenceKey()))).thenReturn("APPLIED");
            }
            case REQUEST_CHECK -> Mono.just(job.state() == State.CHECKING && invocation.state() == Invocation.State.UNKNOWN
                    && at < job.validUntil() && job.checks() < DELAYS.size() ? "SCHEDULED" : "NEEDS_REVIEW");
            case CONFIRM, UNRESOLVABLE -> decide(locked, actor, command, now)
                    .flatMap(outcome -> saveReview(new Review(job.invocationKey(), review.assignee(), review.assignedAt(), command.nextStep(),
                            review.dueAt(), review.alertedAt())).thenReturn(outcome));
        };
    }

    private Mono<String> decide(LockedDetail locked, String actor, Command command, Instant now) {
        var detail = locked.detail();
        var job = detail.work();
        var invocation = detail.invocation();
        if (!actor.equals(detail.review().assignee())) throw new AccessDeniedException("Claim this case before verification");
        if (job.leaseUntil() > now.toEpochMilli() || invocation.state() == Invocation.State.UNKNOWN
                && "RECONCILE".equals(locked.purpose()) && locked.attempt().leaseExpiresAt().isAfter(now)) throw reject(AI_VERSION_CONFLICT);
        if (command.action() == Action.UNRESOLVABLE) {
            if (invocation.state() != Invocation.State.UNKNOWN) throw reject(AI_VERSION_CONFLICT);
            return cases.save(job, job.changed(State.UNRESOLVABLE, job.checks(), "", job.fence(), 0, 0, job.nextCheck(),
                    "MANUALLY_UNRESOLVABLE", job.evidenceKey())).thenReturn("APPLIED");
        }
        return verifyProposal(locked, command.proposal()).flatMap(proof -> {
            if (invocation.state() != Invocation.State.UNKNOWN) {
                var owner = ExecutionOwners.from(invocation.request().context());
                var before = invocation.result() == null ? Mono.<InvocationResult>empty() : results.find(owner, job.invocationId(), invocation.result());
                return before.ofType(InvocationResult.Tool.class).filter(result -> result.value().equals(proof.result()))
                        .map(ignored -> "ALREADY_RESOLVED").switchIfEmpty(cases.review(job, "OUTCOME_EVIDENCE_CONFLICT").thenReturn("EVIDENCE_CONFLICT"));
            }
            return executions.databaseTime().flatMap(at -> cases.claimAttempt(locked.fact(), job, "tool-review-" + key(actor), at)
                    .flatMap(attempt -> evidence.confirmEvidence(new Claim(job, invocation, attempt, detail.snapshot()), proof, at.toEpochMilli())))
                    .map(confirmed -> confirmed ? "APPLIED" : "NEEDS_REVIEW");
        });
    }

    private Mono<LockedDetail> detail(Permit permit, String id, boolean managed) {
        return lockInvocation(id).flatMap(fact -> requirePermit(permit, managed).then(Mono.defer(() -> {
            var invocation = fact.invocation();
            var owner = ExecutionOwners.from(invocation.request().context());
            var actor = permit.owner();
            if (!owner.tenantId().equals(actor.tenantId()) || !owner.workspaceId().equals(actor.workspaceId())
                    || !managed && !owner.subjectId().equals(actor.subjectId())) return Mono.error(reject(AI_NOT_FOUND));
            boolean independent = managed && !owner.subjectId().equals(actor.subjectId());
            return cases.byKey(key(id), true).switchIfEmpty(Mono.error(() -> reject(AI_NOT_FOUND))).flatMap(job -> {
                require(job.ownerKey().equals(key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                        && job.attemptId().equals(invocation.activeAttemptId()), INVALID_STATE);
                return snapshots.snapshot(invocation).flatMap(fixed -> reviewInfo(job).flatMap(review ->
                        executions.lockAttempt(job.attemptId()).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(attempt ->
                                purpose(attempt.attemptId()).flatMap(purpose -> executions.databaseTime().flatMap(time -> {
                                    long at = time.toEpochMilli();
                                    boolean canClaim = independent && job.state() != State.RESOLVED && job.leaseUntil() <= at;
                                    boolean attemptAvailable = !"RECONCILE".equals(purpose) || !attempt.leaseExpiresAt().isAfter(time);
                                    boolean canConfirm = independent && attemptAvailable && invocation.state() == Invocation.State.UNKNOWN
                                            && actor.subjectId().equals(review.assignee()) && job.leaseUntil() <= at;
                                    boolean supported = registry.find(fixed).isPresent();
                                    return (managed ? history(job.invocationKey()) : Mono.just(List.<Audit>of()))
                                            .map(audit -> new LockedDetail(fact, attempt, purpose, new Detail(job, invocation, fixed, review,
                                                    canConfirm, canClaim, !managed || supported, supported, at, audit)));
                                })))));
            });
        })));
    }

    private Mono<Void> requirePermit(Permit permit, boolean managed) {
        if (managed && permit.operation() != Operation.RECONCILE) return Mono.error(new AccessDeniedException("Current reconciliation authority required"));
        return permit.requireInReactiveTransaction(READ);
    }

    private Mono<ExecutionFact> lockInvocation(String id) {
        return executions.lockInvocation(id).onErrorMap(Rejected.class, error -> error.code == NOT_FOUND ? reject(AI_NOT_FOUND) : error);
    }

    private Mono<String> purpose(String attempt) {
        return database.sql("SELECT purpose FROM arte_ai_attempt WHERE id_key = :id FOR UPDATE")
                .bind("id", key(attempt)).mapValue(String.class).one().switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE)));
    }

    private Mono<ToolOutcomeEvidence> readEvidence(LockedDetail locked) {
        var detail = locked.detail();
        var adapter = registry.find(detail.snapshot()).orElseThrow(() -> new IllegalArgumentException("No trusted domain evidence verifier"));
        return adapter.readEvidenceInReactiveTransaction(new Claim(detail.work(), detail.invocation(), locked.attempt(), detail.snapshot()))
                .switchIfEmpty(Mono.error(new IllegalStateException("Missing evidence response")));
    }

    private Mono<ToolOutcomeEvidence> verifyProposal(LockedDetail locked, ToolReconciliation.Proposal proposal) {
        ContractChecks.id(locked.detail().work().operationKey(), "original operationKey");
        if (proposal.source() != ToolReconciliation.Source.DOMAIN_RECEIPT)
            return Mono.error(new IllegalArgumentException("No reviewed external evidence verifier is installed for this tool"));
        return readEvidence(locked).doOnNext(actual -> {
            if (actual.decision() == ToolOutcomeEvidence.Decision.STILL_UNKNOWN)
                throw new IllegalArgumentException("Missing receipt does not prove an outcome");
            if (actual.decision() != proposal.decision() || !actual.reference().equals(proposal.reference()) || !actual.digest().equals(proposal.digest())
                    || actual.result().sideEffect() != proposal.sideEffect() || !Objects.equals(actual.result().output(), proposal.output()))
                throw new IllegalArgumentException("Evidence differs from authoritative receipt");
        });
    }

    @Override
    public Mono<Integer> alertReviews() {
        return executions.databaseTime().flatMap(time -> database.sql("""
                        SELECT j.invocation_id FROM arte_ai_tool_outcome_check j LEFT JOIN arte_ai_tool_outcome_review r ON r.invocation_key = j.invocation_key
                        WHERE j.state IN ('NEEDS_REVIEW','UNRESOLVABLE') AND (r.alerted_at IS NULL OR r.alerted_at <= :before)
                        AND (r.assignee_id IS NULL OR r.assignee_id = '' OR r.due_at <= :at) ORDER BY j.invocation_key LIMIT 100
                        """).bind("before", time.toEpochMilli() - ALERT_COOLDOWN).bind("at", time.toEpochMilli()).mapValue(String.class).all().collectList())
                .flatMapMany(Flux::fromIterable).concatMap(this::alert).count().map(Math::toIntExact);
    }

    private Mono<Void> recordAlert(Case job, Review review, long at) {
        return saveReview(new Review(job.invocationKey(), review.assignee(), review.assignedAt(), review.nextStep(), review.dueAt(), at))
                .doOnSuccess(ignored -> LOG.warn("AI_TOOL_REVIEW_ATTENTION invocationId={} state={} unassigned={} overdue={}",
                        job.invocationId(), job.state(), review.assignee().isEmpty(), review.dueAt() <= at));
    }

    private Mono<Boolean> alert(String id) {
        return transactions.required(() -> executions.lockInvocation(id).flatMap(fact -> cases.byKey(key(id), true))
                .filter(job -> job.state() == State.NEEDS_REVIEW || job.state() == State.UNRESOLVABLE)
                .flatMap(job -> reviewInfo(job).flatMap(review -> executions.databaseTime().flatMap(now -> {
                    long at = now.toEpochMilli();
                    if (review.alertedAt() > at - ALERT_COOLDOWN || !review.assignee().isEmpty() && review.dueAt() > at) return Mono.empty();
                    return recordAlert(job, review, at).thenReturn(true);
                })))).onErrorResume(Rejected.class, error -> error.code == NOT_FOUND ? Mono.empty() : Mono.error(error));
    }

    private Mono<Review> reviewInfo(Case job) {
        return database.sql("SELECT * FROM arte_ai_tool_outcome_review WHERE invocation_key = :id FOR UPDATE").bind("id", job.invocationKey())
                .map((row, metadata) -> new Review(job.invocationKey(), row.get("assignee_id", String.class), row.get("assigned_at", Long.class),
                        row.get("next_step", String.class), row.get("due_at", Long.class), row.get("alerted_at", Long.class))).one()
                .defaultIfEmpty(new Review(job.invocationKey(), "", 0, "核验原操作证据；无法判定时记录原因与下一步",
                        Math.addExact(job.validUntil(), Duration.ofDays(1).toMillis()), 0));
    }

    private Mono<Void> saveReview(Review review) {
        return database.sql("""
                        INSERT INTO arte_ai_tool_outcome_review (invocation_key, assignee_id, assigned_at, next_step, due_at, alerted_at)
                        VALUES (:id, :actor, :assigned, :next, :due, :alerted)
                        ON DUPLICATE KEY UPDATE assignee_id = :actor, assigned_at = :assigned, next_step = :next, due_at = :due, alerted_at = :alerted
                        """).bind("id", review.invocationKey()).bind("actor", review.assignee()).bind("assigned", review.assignedAt())
                .bind("next", review.nextStep()).bind("due", review.dueAt()).bind("alerted", review.alertedAt()).then();
    }

    private Mono<Receipt> writeAudit(String id, String digest, String actor, LockedDetail locked, Command cmd, String outcome, long at) {
        var job = locked.detail().work();
        var proposal = cmd.proposal();
        return cases.byKey(job.invocationKey(), true).switchIfEmpty(Mono.error(() -> rejected(INVALID_STATE))).flatMap(current ->
                lockInvocation(job.invocationId()).flatMap(fact -> {
                    var inv = fact.invocation();
                    var audit = new Audit(id, job.invocationKey(), actor, digest, cmd.action().name(), outcome, current.version(), inv.version(),
                            current.state().name(), inv.state().name(), job.attemptId(), job.operationKey(), proposal == null ? "" : proposal.source().name(),
                            proposal == null ? "" : proposal.decision().name(), proposal == null ? "" : proposal.reference(),
                            proposal == null ? "" : proposal.digest(), cmd.reason() + (proposal == null ? "" : "\n" + proposal.verificationNote()), cmd.nextStep(), at);
                    return insertAudit(audit).thenReturn(receipt(audit, cmd.invocationId()));
                }));
    }

    private Mono<Void> insertAudit(Audit value) {
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_tool_outcome_review_command
                            (command_key, invocation_key, actor_id, request_digest, action, outcome, case_version, invocation_version,
                             case_state, invocation_state, attempt_id, operation_key, source, decision, evidence_ref, evidence_digest, note, next_step, recorded_at)
                        VALUES (:key, :id, :actor, :digest, :action, :outcome, :caseVersion, :version, :caseState, :state, :attempt, :operation,
                                :source, :decision, :reference, :evidence, :note, :next, :time)
                        """).bind("key", value.commandKey()).bind("id", value.invocationKey()).bind("actor", value.actorId()).bind("digest", value.requestDigest())
                .bind("action", value.action()).bind("outcome", value.outcome()).bind("caseVersion", value.caseVersion()).bind("version", value.invocationVersion())
                .bind("caseState", value.caseState()).bind("state", value.invocationState()).bind("attempt", value.attemptId()).bind("operation", value.operationKey())
                .bind("source", value.source()).bind("decision", value.decision()).bind("reference", value.evidenceRef()).bind("evidence", value.evidenceDigest())
                .bind("note", value.note()).bind("next", value.nextStep()).bind("time", value.recordedAt()));
    }

    private Mono<Audit> audit(String key) {
        return database.sql("SELECT * FROM arte_ai_tool_outcome_review_command WHERE command_key = :id FOR UPDATE").bind("id", key)
                .map((row, metadata) -> readAudit(row)).one();
    }

    private Mono<List<Audit>> history(String id) {
        return database.sql("""
                        SELECT * FROM arte_ai_tool_outcome_review_command WHERE invocation_key = :id ORDER BY recorded_at DESC, command_key DESC LIMIT 50
                        """).bind("id", id).map((row, metadata) -> readAudit(row)).all().collectList();
    }

    private static Audit readAudit(Row row) {
        return new Audit(row.get("command_key", String.class), row.get("invocation_key", String.class), row.get("actor_id", String.class),
                row.get("request_digest", String.class), row.get("action", String.class), row.get("outcome", String.class),
                row.get("case_version", Long.class), row.get("invocation_version", Long.class), row.get("case_state", String.class),
                row.get("invocation_state", String.class), row.get("attempt_id", String.class), row.get("operation_key", String.class),
                row.get("source", String.class), row.get("decision", String.class), row.get("evidence_ref", String.class),
                row.get("evidence_digest", String.class), row.get("note", String.class), row.get("next_step", String.class), row.get("recorded_at", Long.class));
    }

    private static Receipt receipt(Audit audit, String invocationId) {
        return new Receipt(invocationId, audit.outcome(), Long.toString(audit.caseVersion()), Long.toString(audit.invocationVersion()),
                audit.caseState(), audit.invocationState());
    }

    private static AdmissionException reject(ResultCodeEnum code) {
        return new AdmissionException(code);
    }

    /**
     * 人工核对事务已锁定的调用、原 Attempt 和治理视图。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 07:58 ✾
     */
    private record LockedDetail(ExecutionFact fact, Attempt attempt, String purpose, Detail detail) {}
}
