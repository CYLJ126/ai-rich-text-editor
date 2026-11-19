package com.arte.app.platform.ai;

import com.arte.ainew.application.execution.LocalDispatchNotifier;
import com.arte.ainew.application.support.ToolObservation;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.execution.ExecutionPayload;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.StoreOutcome;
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
import reactor.core.scheduler.Scheduler;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static com.arte.ainew.application.support.ToolObservation.Stage.*;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 原子保存直接免费工具调用的绑定方案、固定快照、回执、事件与分类派发。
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
    private final R2dbcBudgetSettlementService executions;
    private final R2dbcExecutionOutboxStore outbox;
    private final LocalDispatchNotifier dispatch;
    private final Scheduler metadata;
    private final Clock clock;

    public R2dbcToolAdmissionStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                   R2dbcExecutionReadStore reads, R2dbcToolBindingCurrentReader bindings, R2dbcBudgetSettlementService executions,
                                   R2dbcExecutionOutboxStore outbox, LocalDispatchNotifier dispatch,
                                   @Qualifier("newAiPersistenceScheduler") Scheduler metadata, @Qualifier("newAiClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.reads = reads;
        this.bindings = bindings;
        this.executions = executions;
        this.outbox = outbox;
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
    public Mono<StoreOutcome<Accepted>> accept(ToolExecutionSnapshot candidate, Function<ToolExecutionSnapshot, Mono<Void>> authorization) {
        Objects.requireNonNull(authorization, "authorization");
        var request = candidate.request();
        var context = request.context();
        var owner = ExecutionOwners.from(context);
        String bindingId = candidate.input().bindingId();
        String operation = context.idempotencyKey();
        ContractChecks.require(request.kind() == CapabilityDescriptor.Kind.TOOL && owner.equals(candidate.binding().owner())
                && candidate.policy().approvalMode() == ToolExecutionPolicy.ApprovalMode.NONE
                && context.parentExecutionId() == null && context.budgetRef() == null && candidate.binding().tool().tool().price() == null,
                "Expected direct free tool admission");
        return Mono.fromCallable(() -> {
            String snapshot = CanonicalJson.normalize(codec.encode(candidate));
            ContractChecks.require(snapshot.getBytes(StandardCharsets.UTF_8).length <= 8 * 1024 * 1024, "Tool execution snapshot exceeds byte limit");
            return new Material(snapshot, ToolObservationMetadata.from(candidate).encode());
        }).subscribeOn(metadata).flatMap(material -> transactions.required(() -> {
            var created = new AtomicBoolean();
            return observeCommit(candidate, created)
                    .then(ToolObservation.mono(COMMIT_AUTHORIZATION, context, () -> authorization.apply(candidate)))
                    .then(outbox.lockKey(key("tool-admission", ownerKey(owner), key(bindingId), key(operation))))
                    .then(accepted(owner, bindingId, operation, true)
                            .flatMap(previous -> replay(candidate, previous, authorization))
                            .switchIfEmpty(Mono.defer(() -> storeNewAdmission(candidate, owner, material)
                                    .doOnNext(saved -> created.set(true)))));
        })).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, error -> Mono.just(StoreOutcome.rejected(error.code)));
    }

    private Mono<StoreOutcome<Accepted>> storeNewAdmission(ToolExecutionSnapshot candidate, ExecutionOwner owner, Material material) {
        var context = candidate.request().context();
        return ToolObservation.mono(COMMIT_GOVERNANCE, context, () -> bindings.confirmAdmission(candidate)).flatMap(current -> {
            require(current.rejection() != ToolBindingResult.Rejection.VERSION_CONFLICT, VERSION_CONFLICT);
            require(current.successful(), INVALID_STATE);
            require(current.value().equals(candidate.binding()), VERSION_CONFLICT);
            return ToolObservation.mono(COMMIT_WRITES, context, () -> insert(candidate, owner, material));
        });
    }

    private Mono<StoreOutcome<Accepted>> replay(ToolExecutionSnapshot candidate, Accepted previous,
                                                  Function<ToolExecutionSnapshot, Mono<Void>> authorization) {
        var original = previous.snapshot();
        require(original.submissionDigest().equals(candidate.submissionDigest())
                && original.policy().approvalMode() == ToolExecutionPolicy.ApprovalMode.NONE, IDEMPOTENCY_CONFLICT);
        var context = candidate.request().context();
        return (candidate.equals(original) ? Mono.<Void>empty()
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

    private Mono<StoreOutcome<Accepted>> insert(ToolExecutionSnapshot candidate, ExecutionOwner owner, Material material) {
        var request = candidate.request();
        var context = request.context();
        String execution = context.executionId(), id = key(execution);
        String scope = key(ownerKey(owner), request.capability().id()), key = key(context.idempotencyKey());
        var tool = candidate.binding().tool().tool();
        var plan = outbox.toolDispatchPlan(tool.providerId(), tool.defaultPolicy().timeout());
        return outbox.lockKey(key("acceptance", scope, key))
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
                            .then(writeOne(database.sql("""
                                    INSERT INTO arte_ai_acceptance (scope_key, idempotency_key, invocation_key, request_digest)
                                    VALUES (:scope, :key, :id, :digest)
                                    """).bind("scope", scope).bind("key", key).bind("id", id).bind("digest", candidate.requestDigest())))
                            .then(saveSnapshot(candidate, owner, id, material, now))
                            .then(executions.appendEvent(owner, new ExecutionFact(invocation, 0, 0, 0, 0), null,
                                    new ExecutionPayload.Status(Invocation.State.ACCEPTED), "status", Mono.just(now)))
                            .then(outbox.reserveToolQueue(invocation, plan)).then(outbox.insertToolDispatch(invocation, plan, now))
                            .then(executions.databaseTime()).doOnNext(finalTime -> unexpired(candidate, finalTime))
                            .thenReturn(StoreOutcome.applied(new Accepted(invocation, candidate)));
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

    private Mono<Void> observeCommit(ToolExecutionSnapshot snapshot, AtomicBoolean created) {
        var context = snapshot.request().context();
        return TransactionSynchronizationManager.forCurrentTransaction().doOnNext(state -> state.registerSynchronization(new TransactionSynchronization() {
            @Override
            public Mono<Void> afterCommit() {
                return Mono.fromRunnable(() -> {
                    ToolObservation.point(created.get() ? ADMISSION_COMMITTED : ADMISSION_REPLAY_COMMITTED, context);
                    if (created.get()) {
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
