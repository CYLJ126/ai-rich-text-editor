package com.arte.app.platform.ai;

import com.arte.ai.application.execution.LocalDispatchNotifier;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.ExecutionCommands.Accept;
import com.arte.ai.pojo.execution.ExecutionPayload;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.OutboxMessage;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.app.platform.ai.image.AiChatDocuments;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.GenerationAdmissionStore;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService.ExecutionFact;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import static com.arte.ai.pojo.execution.StoreOutcome.Code.IDEMPOTENCY_CONFLICT;
import static com.arte.ai.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ai.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.require;
import static com.arte.app.platform.ai.R2dbcBudgetSettlementService.writeOne;

/**
 * 在同一 R2DBC 事务内复核授权并保存模型调用、输入快照、受理回执和发件箱。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 00:10 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcGenerationAdmissionStore implements GenerationAdmissionStore {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcGenerationAdmissionStore.class);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcContextSnapshotStore snapshots;
    private final R2dbcBudgetSettlementService execution;
    private final R2dbcExecutionOutboxStore outbox;
    private final LocalDispatchNotifier dispatch;
    private final R2dbcConversationAdmission conversations;
    private final ObjectProvider<R2dbcToolDispatchPreparation> runDispatch;
    private com.arte.app.platform.ai.image.AiChatImageAccess imageAccess;
    private AiChatDocuments documents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void imageAccess(com.arte.app.platform.ai.image.AiChatImageAccess imageAccess) {
        this.imageAccess = imageAccess;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void documents(AiChatDocuments documents) {
        this.documents = documents;
    }

    public R2dbcGenerationAdmissionStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                         R2dbcContextSnapshotStore snapshots, R2dbcBudgetSettlementService execution,
                                         R2dbcExecutionOutboxStore outbox, LocalDispatchNotifier dispatch,
                                         @Value("${arte.ai.enabled:false}") boolean commandGateEnabled,
                                         ObjectProvider<R2dbcToolDispatchPreparation> runDispatch) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.snapshots = snapshots;
        this.execution = execution;
        this.outbox = outbox;
        this.dispatch = dispatch;
        this.conversations = new R2dbcConversationAdmission(database, codec, execution, outbox, commandGateEnabled);
        this.runDispatch = runDispatch;
    }

    @Override
    public Mono<Invocation> findAccepted(ExecutionOwner owner, String capabilityId, String idempotencyKey) {
        ContractChecks.id(capabilityId, "capabilityId");
        ContractChecks.id(idempotencyKey, "idempotencyKey");
        return accepted(owner, capabilityId, idempotencyKey, false);
    }

    @Override
    public Mono<StoreOutcome<Invocation>> accept(Accept command, ContextSnapshot snapshot, Supplier<Mono<Void>> authorization) {
        return accept(command, snapshot, authorization, null, null);
    }

    Mono<StoreOutcome<Invocation>> acceptMedia(Accept command, Supplier<Mono<Void>> authorization) {
        return accept(command, null, authorization, null, null);
    }

    @Override
    public Mono<StoreOutcome<Invocation>> acceptPrepared(Accept command, ContextSnapshot snapshot, Supplier<Mono<Void>> authorization,
                                                         Supplier<Mono<Void>> claim) {
        return accept(command, snapshot, authorization, Objects.requireNonNull(claim, "claim"), null);
    }

    @Override
    public Mono<StoreOutcome<Invocation>> acceptLinkedPrepared(Accept command, ContextSnapshot snapshot, Supplier<Mono<Void>> authorization,
            Supplier<Mono<Void>> claim, java.util.function.Function<Invocation, Mono<Void>> link) {
        return accept(command, snapshot, authorization, Objects.requireNonNull(claim, "claim"), Objects.requireNonNull(link, "link"));
    }

    private Mono<StoreOutcome<Invocation>> accept(Accept command, ContextSnapshot snapshot, Supplier<Mono<Void>> authorization,
            Supplier<Mono<Void>> claim, java.util.function.Function<Invocation, Mono<Void>> link) {
        Objects.requireNonNull(authorization, "authorization");
        var candidate = command.invocation();
        var request = candidate.request();
        var context = request.context();
        var owner = ExecutionOwners.from(context);
        String scope = key(ownerKey(owner), request.capability().id());
        String idempotency = key(context.idempotencyKey());
        return transactions.required(() -> Mono.defer(() -> {
            if (request.input() instanceof com.arte.ai.pojo.media.MediaRequest media) {
                require(candidate.conversation() != null && media.image() != null && snapshot == null && claim == null
                        && context.parentExecutionId() == null && request.options().spendLimit() != null
                        && command.dispatchPlan() != null && command.dispatchPlan().workClass() == OutboxMessage.WorkClass.MEDIA
                        && com.arte.ai.application.conversation.ConversationText.question(command.turn().userMessage()).equals(media.prompt()), INVALID_STATE);
                return Mono.defer(authorization).then(outbox.lockKey(key("acceptance", scope, idempotency)))
                        .then(accepted(owner, request.capability().id(), context.idempotencyKey(), true)
                                .map(found -> {
                                    require(candidate.requestDigest().equals(found.requestDigest()), IDEMPOTENCY_CONFLICT);
                                    return StoreOutcome.replayed(found);
                                }).switchIfEmpty(Mono.defer(() -> insert(command, null, owner, scope, idempotency))));
            }
            require(request.kind() == CapabilityDescriptor.Kind.GENERATION && request.input() instanceof GenerationRequest
                    && (candidate.conversation() != null || candidate.replacesInvocationId() == null),
                    INVALID_STATE);
            var generation = (GenerationRequest) request.input();
            require(snapshot != null && snapshot.snapshotId().equals(candidate.contextSnapshotId())
                    && snapshot.modelBinding().equals(request.binding()) && (snapshot.preparedAction() == null) == (claim == null)
                    && generation.messages().equals(snapshot.messages()) && generation.sources().equals(snapshot.sources()), INVALID_STATE);
            if (claim != null) {
                require(candidate.conversation() == null && snapshot.preparedAction().equals(generation.action())
                        && !snapshot.sources().isEmpty() && generation.tools().isEmpty(), INVALID_STATE);
            }
            if (context.parentExecutionId() != null) {
                require(candidate.conversation() == null && claim == null && generation.action() == null
                        && generation.sources().isEmpty(), INVALID_STATE);
            }
            var accepted = Mono.defer(authorization).then(outbox.lockKey(key("acceptance", scope, idempotency)))
                    .then(accepted(owner, request.capability().id(), context.idempotencyKey(), true)
                            .map(found -> {
                                require(candidate.requestDigest().equals(found.requestDigest()), IDEMPOTENCY_CONFLICT);
                                return StoreOutcome.replayed(found);
                            }).switchIfEmpty(Mono.defer(() -> (claim == null ? Mono.<Void>empty() : Mono.defer(claim))
                                    .then(insert(command, snapshot, owner, scope, idempotency)))));
            return link == null ? accepted : accepted.flatMap(result -> link.apply(result.value()).thenReturn(result));
        })).onErrorResume(R2dbcBudgetSettlementService.Rejected.class, failure -> Mono.just(StoreOutcome.rejected(failure.code)));
    }

    private Mono<StoreOutcome<Invocation>> insert(Accept command, ContextSnapshot snapshot, ExecutionOwner owner, String scope, String idempotency) {
        var candidate = command.invocation();
        var context = candidate.request().context();
        String id = key(context.executionId());
        return outbox.reserveGenerationQueue(candidate, command.dispatchPlan())
                .then(outbox.lockKey(key("invocation-id", context.executionId())))
                .then(database.sql("SELECT id_key FROM arte_ai_invocation WHERE id_key = :id FOR UPDATE").bind("id", id).mapValue(String.class).one().hasElement())
                .doOnNext(exists -> require(!exists, IDEMPOTENCY_CONFLICT))
                .then(candidate.conversation() == null ? execution.databaseTime() : conversations.claim(command, owner))
                .flatMap(acceptedAt -> (snapshot == null ? Mono.empty() : bindImages(command).then(bindDocuments(command, snapshot))
                        .then(snapshots.putInCurrentTransaction(owner, snapshot))
                        .doOnNext(saved -> require(saved.successful(), saved.code()))
                )
                        .then(execution.databaseTime()).flatMap(now -> {
                            require(snapshot == null || candidate.request().options().deadline().isAfter(now) && snapshot.expiresAt().isAfter(now), INVALID_STATE);
                            Invocation invocation = new Invocation(snapshot == null ? mediaDeadline(candidate, acceptedAt) : candidate.request(),
                                    candidate.requestDigest(), candidate.conversation(), candidate.contextSnapshotId(),
                                    candidate.replacesInvocationId(), Invocation.State.ACCEPTED, 0, null, null, null, acceptedAt, acceptedAt);
                            return writeOne(database.sql("""
                                            INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                                                next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :value, 0, 0, 0, 0, 0)
                                            """).bind("id", id).bind("owner", ownerKey(owner)).bind("value", codec.encode(invocation)))
                                    .then(writeOne(database.sql("""
                                            INSERT INTO arte_ai_acceptance (scope_key, idempotency_key, request_digest, invocation_key)
                                            VALUES (:scope, :key, :digest, :invocation)
                                            """).bind("scope", scope).bind("key", idempotency).bind("digest", invocation.requestDigest()).bind("invocation", id)))
                                    .then(execution.appendEvent(owner, new ExecutionFact(invocation, 0, 0, 0, 0), null,
                                            new ExecutionPayload.Status(Invocation.State.ACCEPTED), "status", Mono.just(now)))
                                    .then(Mono.defer(() -> requireCurrentRun(invocation)))
                                    .then(outbox.insertGenerationDispatch(invocation, command.dispatchPlan()))
                                    .then(notifyDispatch()).thenReturn(StoreOutcome.applied(invocation));
                        }));
    }

    private static com.arte.ai.pojo.execution.InvocationRequest<?> mediaDeadline(Invocation candidate, Instant acceptedAt) {
        com.arte.ai.pojo.execution.InvocationRequest<?> request = candidate.request();
        com.arte.ai.common.execution.ExecutionContext original = request.context();
        java.time.Duration lifetime = java.time.Duration.ofHours(1);
        Instant deadline = acceptedAt.plus(lifetime);
        com.arte.ai.common.execution.ExecutionContext fixed = new com.arte.ai.common.execution.ExecutionContext(original.executionId(),
                original.traceId(), original.authorization(), deadline, null, original.budgetRef(), original.releaseRef(), original.idempotencyKey());
        com.arte.ai.pojo.execution.ExecutionOptions options = new com.arte.ai.pojo.execution.ExecutionOptions(deadline, 1,
                request.options().maxOutputBytes(), 0, 0, lifetime, request.options().spendLimit());
        return new com.arte.ai.pojo.execution.InvocationRequest<>(request.capability(), request.binding(), request.kind(), request.input(), options, fixed);
    }

    private Mono<Void> bindImages(Accept command) {
        GenerationRequest generation = (GenerationRequest) command.invocation().request().input();
        if (generation.vision() == null) {
            return Mono.empty();
        }
        if (imageAccess == null || command.turn() == null || command.invocation().conversation() == null
                || !command.invocation().conversation().conversationId().equals(generation.vision().conversationId())) {
            return Mono.error(com.arte.ai.application.support.AdmissionException.fromStoreRejection(INVALID_STATE));
        }
        com.arte.ai.common.execution.ExecutionContext context = command.invocation().request().context();
        return imageAccess.bind(context, generation.vision(), command.turn().turnId(), context.executionId(),
                command.turn().userMessage());
    }

    private Mono<Void> bindDocuments(Accept command, ContextSnapshot snapshot) {
        List<ResourceVersionRef> refs = snapshot.sources().stream().map(source -> source.resource())
                .filter(ref -> ResourceSelection.CHAT_DOCUMENT.equals(ref.resourceType())).distinct().toList();
        if (refs.isEmpty()) {
            return Mono.empty();
        }
        Invocation invocation = command.invocation();
        if (documents == null || invocation.conversation() == null || command.turn() == null) {
            return Mono.error(com.arte.ai.application.support.AdmissionException.fromStoreRejection(INVALID_STATE));
        }
        String conversation = invocation.conversation().conversationId();
        if (refs.stream().anyMatch(ref -> !conversation.equals(ref.rangeRef()))) {
            return Mono.error(com.arte.ai.application.support.AdmissionException.fromStoreRejection(INVALID_STATE));
        }
        if (invocation.replacesInvocationId() != null) {
            return Mono.empty();
        }
        List<ResourceVersionRef> direct = snapshot.fragments().stream().map(fragment -> fragment.source().resource())
                .filter(ref -> ResourceSelection.CHAT_DOCUMENT.equals(ref.resourceType())).distinct().toList();
        return documents.bind(direct, conversation, command.turn().turnId(), invocation.request().context());
    }

    private Mono<Void> requireCurrentRun(Invocation invocation) {
        if (invocation.request().context().parentExecutionId() == null) return Mono.empty();
        var preparation = runDispatch.getIfAvailable();
        require(preparation != null, INVALID_STATE);
        return preparation.requireRunGenerationAdmission(invocation);
    }

    private Mono<Invocation> accepted(ExecutionOwner owner, String capability, String idempotency, boolean current) {
        return database.sql("""
                SELECT a.invocation_key, a.request_digest, i.owner_key, i.workspace_snapshot FROM arte_ai_acceptance a
                LEFT JOIN arte_ai_invocation i ON i.id_key = a.invocation_key
                WHERE a.scope_key = :scope AND a.idempotency_key = :idempotency
                """ + (current ? " FOR UPDATE" : "")).bind("scope", key(ownerKey(owner), capability)).bind("idempotency", key(idempotency))
                .map((row, metadata) -> {
                    String payload = row.get("workspace_snapshot", String.class);
                    if (payload == null) throw new IllegalStateException("Broken acceptance record");
                    var invocation = codec.decode(payload, Invocation.class);
                    var request = invocation.request();
                    if (!ownerKey(owner).equals(row.get("owner_key", String.class))
                            || !owner.equals(ExecutionOwners.from(request.context())) || !request.capability().id().equals(capability)
                            || !idempotency.equals(request.context().idempotencyKey()) || !invocation.requestDigest().equals(row.get("request_digest", String.class))
                            || !key(request.context().executionId()).equals(row.get("invocation_key", String.class))) {
                        throw new IllegalStateException("Broken acceptance record");
                    }
                    return invocation;
                }).one();
    }

    private Mono<Void> notifyDispatch() {
        return TransactionSynchronizationManager.forCurrentTransaction().doOnNext(state -> state.registerSynchronization(new TransactionSynchronization() {
            @Override
            public Mono<Void> afterCommit() {
                return Mono.<Void>fromRunnable(dispatch::committed).onErrorResume(failure -> {
                    LOG.warn("AI dispatch wakeup failed, errorType={}", failure.getClass().getName());
                    return Mono.empty();
                });
            }
        })).then();
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }
}
