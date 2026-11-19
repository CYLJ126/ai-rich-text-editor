package com.arte.app.platform.ai;

import com.arte.ainew.application.execution.LocalDispatchNotifier;
import com.arte.ainew.application.support.ToolObservation;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolBindingResult;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolExecutionSnapshot;
import com.arte.ainew.pojo.tool.ToolObservationMetadata;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ReactiveToolAdmissionStore;
import com.arte.ainew.spi.persistence.ToolAdmissionStore.Accepted;
import com.arte.ainew.spi.persistence.ToolAdmissionStore.DeadlineExceeded;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.ExecutionFact;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static com.arte.ainew.application.support.ToolObservation.Stage.*;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 原子保存工具调用的绑定方案、固定快照、回执、审批及事件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:19 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcToolAdmissionStore implements ReactiveToolAdmissionStore {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcToolAdmissionStore.class);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcExecutionReadStore reads;
    private final R2dbcToolBindingCurrentReader bindings;
    private final R2dbcToolApprovalReadStore approvals;
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionOutboxStore outbox;
    private final R2dbcToolDispatchPreparation preparation;
    private final LocalDispatchNotifier dispatch;
    private final Scheduler metadata;
    private final Clock clock;

    public R2dbcToolAdmissionStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                   R2dbcExecutionReadStore reads, R2dbcToolBindingCurrentReader bindings, R2dbcToolApprovalReadStore approvals,
                                   R2dbcBudgetSettlementService executions,
                                   R2dbcExecutionOutboxStore outbox, R2dbcToolDispatchPreparation preparation, LocalDispatchNotifier dispatch,
                                   @Qualifier("newAiPersistenceScheduler") Scheduler metadata, @Qualifier("newAiClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.reads = reads;
        this.bindings = bindings;
        this.approvals = approvals;
        this.executions = executions;
        this.outbox = outbox;
        this.preparation = preparation;
        this.dispatch = dispatch;
        this.metadata = metadata;
        this.clock = clock;
    }

    @Override
    public Mono<Accepted> findAccepted(ExecutionOwner owner, String bindingId, String idempotencyKey) {
        ContractChecks.id(bindingId, "bindingId");
        ContractChecks.id(idempotencyKey, "idempotencyKey");
        return accepted(owner, bindingId, idempotencyKey, false);
    }

    @Override
    public Mono<ToolExecutionSnapshot> snapshot(ExecutionOwner owner, String invocationId) {
        return reads.snapshot(owner, invocationId);
    }

    @Override
    public Mono<StoreOutcome<Accepted>> accept(ToolExecutionSnapshot candidate, Function<ToolExecutionSnapshot, Mono<Void>> authorization) {
        ContractChecks.require(candidate.policy().approvalMode() == ToolExecutionPolicy.ApprovalMode.NONE,
                "Approval-required snapshot cannot use immediate admission");
        return admit(candidate, null, authorization);
    }

    @Override
    public Mono<StoreOutcome<Accepted>> awaitApproval(ToolExecutionSnapshot candidate, ToolApproval.Plan plan,
                                                       Function<ToolExecutionSnapshot, Mono<Void>> authorization) {
        Objects.requireNonNull(plan).requireMatches(candidate);
        return admit(candidate, plan, authorization);
    }

    private Mono<StoreOutcome<Accepted>> admit(ToolExecutionSnapshot candidate, ToolApproval.Plan plan,
                                                Function<ToolExecutionSnapshot, Mono<Void>> authorization) {
        Objects.requireNonNull(authorization, "authorization");
        var request = candidate.request();
        var context = request.context();
        var owner = ExecutionOwners.from(context);
        String bindingId = candidate.input().bindingId();
        String operation = context.idempotencyKey();
        ContractChecks.require(request.kind() == CapabilityDescriptor.Kind.TOOL && owner.equals(candidate.binding().owner()),
                "Expected owned tool admission");
        boolean authorizeBeforeLock = plan == null && context.budgetRef() == null && context.parentExecutionId() == null;
        return Mono.fromCallable(() -> {
            String snapshot = CanonicalJson.normalize(codec.encode(candidate));
            ContractChecks.require(snapshot.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024 * 1024, "Tool execution snapshot exceeds byte limit");
            return new Material(snapshot, ToolObservationMetadata.from(candidate).encode());
        }).subscribeOn(metadata).flatMap(material -> transactions.required(() -> {
            var created = new AtomicBoolean();
            var check = ToolObservation.mono(COMMIT_AUTHORIZATION, context, () -> authorization.apply(candidate));
            return observeCommit(candidate, created, plan == null)
                    .then(authorizeBeforeLock ? check : Mono.empty())
                    .then(outbox.lockKey(key("tool-admission", ownerKey(owner), key(bindingId), key(operation))))
                    .then(accepted(owner, bindingId, operation, true).singleOptional())
                    .flatMap(previous -> (authorizeBeforeLock ? Mono.<Void>empty() : check)
                            .then(Mono.defer(() -> previous.isPresent() ? replay(candidate, previous.get(), plan, authorization)
                                    : storeNewAdmission(candidate, owner, plan, material).doOnNext(saved -> created.set(true)))));
        })).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, error -> Mono.just(StoreOutcome.rejected(error.code)));
    }

    private Mono<StoreOutcome<Accepted>> storeNewAdmission(ToolExecutionSnapshot candidate, ExecutionOwner owner, ToolApproval.Plan plan, Material material) {
        var context = candidate.request().context();
        return ToolObservation.mono(COMMIT_GOVERNANCE, context, () -> bindings.confirmAdmission(candidate)).flatMap(current -> {
            require(current.rejection() != ToolBindingResult.Rejection.VERSION_CONFLICT, VERSION_CONFLICT);
            require(current.successful(), INVALID_STATE);
            require(current.value().equals(candidate.binding()), VERSION_CONFLICT);
            return ToolObservation.mono(COMMIT_WRITES, context, () -> insert(candidate, owner, plan, material));
        });
    }

    private Mono<StoreOutcome<Accepted>> replay(ToolExecutionSnapshot candidate, Accepted previous, ToolApproval.Plan plan,
                                               Function<ToolExecutionSnapshot, Mono<Void>> authorization) {
        var original = previous.snapshot();
        require(original.submissionDigest().equals(candidate.submissionDigest())
                && candidate.policy().approvalMode() == original.policy().approvalMode(), IDEMPOTENCY_CONFLICT);
        var context = candidate.request().context();
        var checkPlan = plan == null ? Mono.<Void>empty() : approvals.byKey(key(original.request().context().executionId()), true)
                .switchIfEmpty(Mono.error(new IllegalStateException("Missing tool approval at replay"))).doOnNext(approval -> {
                    require(approval.owner().equals(original.binding().owner()) && approval.plan().equals(plan), IDEMPOTENCY_CONFLICT);
                    require(approval.subjectDigest().equals(ToolApproval.digest(original, plan)), INVALID_STATE);
                }).then();
        return checkPlan.then(candidate.equals(original) ? Mono.empty()
                        : ToolObservation.mono(COMMIT_AUTHORIZATION, context, () -> authorization.apply(original)))
                .then(ToolObservation.mono(COMMIT_GOVERNANCE, context,
                        () -> bindings.fixedInCurrentTransaction(original.binding().owner(), original.binding().definition())))
                .map(current -> {
                    require(current.successful() && current.value().equals(original.binding()), INVALID_STATE);
                    return StoreOutcome.replayed(previous);
                });
    }

    private Mono<Accepted> accepted(ExecutionOwner owner, String binding, String operation, boolean lock) {
        return database.sql("""
                        SELECT s.invocation_key, i.workspace_snapshot AS invocation
                        FROM arte_ai_tool_execution_snapshot s LEFT JOIN arte_ai_invocation i ON i.id_key = s.invocation_key
                        WHERE s.owner_key = :owner AND s.binding_key = :binding AND s.idempotency_key = :operation
                        """ + (lock ? " FOR UPDATE" : "")).bind("owner", ownerKey(owner)).bind("binding", key(binding)).bind("operation", key(operation))
                .map((row, metadata) -> {
                    var invocation = codec.decode(Objects.requireNonNull(row.get("invocation", String.class)), Invocation.class);
                    var context = invocation.request().context();
                    if (!owner.equals(ExecutionOwners.from(context)) || !operation.equals(context.idempotencyKey())
                            || !key(context.executionId()).equals(row.get("invocation_key", String.class))) {
                        throw new IllegalStateException("Tool acceptance identity mismatch");
                    }
                    return invocation;
                }).one().flatMap(invocation -> reads.toolSnapshot(owner, invocation.request().context().executionId(), lock)
                        .switchIfEmpty(Mono.error(new IllegalStateException("Missing tool acceptance snapshot")))
                        .map(snapshot -> {
                            if (!binding.equals(snapshot.input().bindingId())) throw new IllegalStateException("Tool acceptance binding mismatch");
                            return new Accepted(invocation, snapshot);
                        }));
    }

    private Mono<StoreOutcome<Accepted>> insert(ToolExecutionSnapshot candidate, ExecutionOwner owner, ToolApproval.Plan approval, Material material) {
        var request = candidate.request();
        var context = request.context();
        String execution = context.executionId(), id = key(execution);
        String scope = key(ownerKey(owner), request.capability().id()), key = key(context.idempotencyKey());
        return outbox.requireToolSchedulingEnabled().then(outbox.lockKey(key("acceptance", scope, key)))
                .then(database.sql("SELECT invocation_key FROM arte_ai_acceptance WHERE scope_key = :scope AND idempotency_key = :id FOR UPDATE")
                        .bind("scope", scope).bind("id", key).mapValue(String.class).one().hasElement())
                .doOnNext(exists -> require(!exists, IDEMPOTENCY_CONFLICT))
                .then(outbox.lockKey(key("invocation-id", execution)))
                .then(database.sql("SELECT id_key FROM arte_ai_invocation WHERE id_key = :id FOR UPDATE").bind("id", id).mapValue(String.class).one().hasElement())
                .doOnNext(exists -> require(!exists, IDEMPOTENCY_CONFLICT)).then(executions.databaseTime())
                .flatMap(now -> {
                    unexpired(candidate, now);
                    var invocation = new Invocation(request, candidate.requestDigest(), null, null, null,
                            Invocation.State.ACCEPTED, 0, null, null, null, now, now);
                    return writeOne(database.sql("""
                                    INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                        next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :snapshot, 0, 0, 0, 0, 0)
                                    """).bind("id", id).bind("owner", ownerKey(owner)).bind("snapshot", codec.encode(invocation)))
                            .then(preparation.requireRunAdmission(invocation, candidate))
                            .then(writeOne(database.sql("""
                                    INSERT INTO arte_ai_acceptance (scope_key, idempotency_key, invocation_key, request_digest)
                                    VALUES (:scope, :key, :id, :digest)
                                    """).bind("scope", scope).bind("key", key).bind("id", id).bind("digest", candidate.requestDigest())))
                            .then(saveSnapshot(candidate, owner, id, material, now))
                            .then(executions.appendEvent(owner, new ExecutionFact(invocation, 0, 0, 0, 0), null,
                                    new ExecutionPayload.Status(Invocation.State.ACCEPTED), "status", Mono.just(now)))
                            .then(approval == null ? queue(candidate, invocation, now) : waitForApproval(candidate, approval, invocation, owner))
                            .flatMap(saved -> executions.databaseTime().doOnNext(finalTime -> {
                                unexpired(candidate, finalTime);
                                if (approval != null && !finalTime.isBefore(approval.expiresAt())) throw new DeadlineExceeded();
                            }).thenReturn(StoreOutcome.applied(new Accepted(saved, candidate))));
                });
    }

    private Mono<Invocation> queue(ToolExecutionSnapshot candidate, Invocation invocation, Instant now) {
        var tool = candidate.binding().tool().tool();
        var plan = outbox.toolDispatchPlan(tool.providerId(), tool.defaultPolicy().timeout());
        return outbox.reserveToolQueue(invocation, plan).then(outbox.insertToolDispatch(invocation, plan, now)).thenReturn(invocation);
    }

    private Mono<Invocation> waitForApproval(ToolExecutionSnapshot candidate, ToolApproval.Plan plan, Invocation accepted, ExecutionOwner owner) {
        var approval = ToolApproval.pending(candidate, plan);
        String id = key(approval.invocationId()), ownerKey = ownerKey(owner);
        String payload = CanonicalJson.normalize(codec.encode(approval));
        var actors = new TreeSet<String>();
        actors.add(ownerKey);
        plan.approverSubjectIds().forEach(subject -> actors.add(key(owner.tenantId(), owner.workspaceId(), subject)));
        return executions.databaseTime().flatMap(now -> {
            if (!now.isBefore(plan.expiresAt())) return Mono.error(new DeadlineExceeded());
            var waiting = new Invocation(accepted.request(), accepted.requestDigest(), null, null, null,
                    Invocation.State.WAITING_APPROVAL, 1, null, null, null, accepted.acceptedAt(), now);
            return executions.saveInvocation(waiting, 0)
                    .then(executions.appendEvent(owner, new ExecutionFact(waiting, 1, 0, 0, 0), null,
                            new ExecutionPayload.Status(waiting.state()), "status", Mono.just(now)))
                    .then(writeOne(database.sql("""
                            INSERT INTO arte_ai_tool_approval (invocation_key, owner_key, approval_key, state, version_no, expires_at, payload_digest, snapshot)
                            VALUES (:id, :owner, :approval, 'PENDING', 0, :expiry, :digest, :snapshot)
                            """).bind("id", id).bind("owner", ownerKey).bind("approval", key(approval.approvalId()))
                            .bind("expiry", plan.expiresAt().toEpochMilli()).bind("digest", CanonicalJson.sha256(payload)).bind("snapshot", payload)))
                    .thenMany(Flux.fromIterable(actors).concatMap(actor -> writeOne(database.sql("""
                            INSERT INTO arte_ai_tool_approval_audience (actor_key, invocation_key, pending) VALUES (:actor, :id, 1)
                            """).bind("actor", actor).bind("id", id))))
                    .then(Mono.just(waiting));
        });
    }

    private Mono<Void> saveSnapshot(ToolExecutionSnapshot candidate, ExecutionOwner owner, String id, Material material, Instant at) {
        return writeOne(database.sql("""
                        INSERT INTO arte_ai_tool_execution_snapshot (invocation_key, owner_key, binding_key, idempotency_key,
                            submission_digest, request_digest, payload_digest, snapshot, accepted_at, observation, observation_digest)
                        VALUES (:id, :owner, :binding, :operation, :submission, :request, :digest, :snapshot, :time, :observation, :obsDigest)
                        """).bind("id", id).bind("owner", ownerKey(owner)).bind("binding", key(candidate.input().bindingId()))
                .bind("operation", key(candidate.request().context().idempotencyKey())).bind("submission", candidate.submissionDigest())
                .bind("request", candidate.requestDigest()).bind("digest", CanonicalJson.sha256(material.snapshot())).bind("snapshot", material.snapshot())
                .bind("time", at.toEpochMilli()).bind("observation", material.observation()).bind("obsDigest", CanonicalJson.sha256(material.observation())));
    }

    private void unexpired(ToolExecutionSnapshot snapshot, Instant at) {
        var deadline = snapshot.request().options().deadline();
        if (!at.isBefore(deadline) || !clock.instant().isBefore(deadline)) throw new DeadlineExceeded();
    }

    private Mono<Void> observeCommit(ToolExecutionSnapshot snapshot, AtomicBoolean created, boolean dispatchRequired) {
        var context = snapshot.request().context();
        return TransactionSynchronizationManager.forCurrentTransaction().doOnNext(state -> state.registerSynchronization(new TransactionSynchronization() {
            @Override
            public Mono<Void> afterCommit() {
                return Mono.fromRunnable(() -> {
                    ToolObservation.point(created.get() ? ADMISSION_COMMITTED : ADMISSION_REPLAY_COMMITTED, context);
                    if (created.get() && dispatchRequired) {
                        try {
                            dispatch.committed();
                        } catch (RuntimeException failure) {
                            LOG.warn("Tool dispatch wakeup failed, errorType={}", failure.getClass().getName());
                        }
                    }
                });
            }

            @Override
            public Mono<Void> afterCompletion(int status) {
                return Mono.fromRunnable(() -> {
                    if (status != STATUS_COMMITTED)
                        ToolObservation.point(status == STATUS_ROLLED_BACK ? ADMISSION_ROLLED_BACK : ADMISSION_OUTCOME_UNKNOWN, context);
                });
            }
        })).then();
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 已编码的不可变受理材料和小型观察投影。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 07:19 ✾
     */
    private record Material(String snapshot, String observation) {}
}
