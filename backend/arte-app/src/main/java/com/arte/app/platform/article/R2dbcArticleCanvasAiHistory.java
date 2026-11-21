package com.arte.app.platform.article;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleAiContextAdapter.Excerpt;
import com.arte.article.application.ArticleCanvasAiService.CandidateView;
import com.arte.article.application.ArticleCanvasAiService.ReactiveHistory;
import com.arte.article.application.ArticleCanvasAiSource;
import com.arte.article.contract.ArticleCanvasAi.DraftRef;
import com.arte.article.contract.ArticleCanvasAi.Cancel;
import com.arte.article.contract.ArticleCanvasAi.Operation;
import com.arte.article.contract.ArticleCanvasAi.Options;
import com.arte.article.contract.ArticleCanvasAi.Query;
import com.arte.article.contract.ArticleCanvasAi.TargetRef;
import com.arte.article.contract.ArticleCanvasAi.Turn;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Candidate;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Material;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Thread;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Work;
import com.arte.article.infrastructure.ArticleCanvasAiStore.WorkerInput;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.utils.ContentDigests;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuples;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleCanvasAiService.CANCEL_COMMAND;
import static com.arte.article.application.ArticleCanvasAiService.OPERATION_SCHEMA;
import static com.arte.article.application.ArticleCanvasAiService.settled;
import static com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_BASE_CHANGED;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_CANDIDATE_EXPIRED;
import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.IDEMPOTENCY_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.OPERATION_PENDING;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;

/**
 * 响应式读取画布 AI 历史及保存准备资料，校验文章和稳定主体归属。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 07:42 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.ai-context.enabled", "arte.ai-new.enabled",
        "arte.ai-new-execution.enabled", "arte.ai-new-action.enabled"}, havingValue = "true")
public final class R2dbcArticleCanvasAiHistory implements ReactiveHistory {
    private static final String DUE = """
            (execution_state IN ('SUBMITTING', 'QUEUED', 'RUNNING', 'CANCEL_REQUESTED', 'UNKNOWN')
              OR (execution_state = 'SUCCEEDED' AND candidate_state = 'VALIDATING'))
            AND (next_attempt_at IS NULL OR next_attempt_at <= :now)
            AND (lease_until IS NULL OR lease_until <= :now)
            """;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcArticleWriteAccess access;
    private final R2dbcArticleSourceAuthorization sources;
    private final R2dbcCommandReceiptStore receipts;
    private final PlatformIdGenerator ids;
    private final PlatformJson json;
    private final Clock clock;
    private final boolean canvasEnabled;

    public R2dbcArticleCanvasAiHistory(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      PlatformJson json, R2dbcArticleSourceAuthorization sources, R2dbcCommandReceiptStore receipts,
                                      PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock,
                                      @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled,
                                      @Value("${arte.article.canvas.enabled:false}") boolean canvasEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.access = new R2dbcArticleWriteAccess(database, workspaces, json, clock, organizationEnabled);
        this.sources = sources;
        this.receipts = receipts;
        this.ids = ids;
        this.json = json;
        this.clock = clock;
        this.canvasEnabled = canvasEnabled;
    }

    @Override
    public Mono<List<Thread>> threads(TrustedActor actor, Query query, int limit) {
        var target = query.target();
        var cursor = ArticleCanvasAiStore.cursor(query.cursor());
        String subject = actor.principal().subjectId();
        return read(actor, target, () -> owned(target, subject, """
                        SELECT id, body_json FROM arte_article_canvas_ai_thread WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND branch_id = :branch
                          AND (updated_at < :at OR (updated_at = :at AND id < :before)) ORDER BY updated_at DESC, id DESC LIMIT :limit
                        """).bind("branch", target.branch().key()).bind("at", cursor.at()).bind("before", cursor.id()).bind("limit", limit)
                .map((row, metadata) -> Tuples.of(row.get("id", String.class), row.get("body_json", String.class))).all()
                .publishOn(Schedulers.boundedElastic()).map(row -> {
                    var thread = ArticleCanvasAiStore.decodeThread(row.getT2());
                    if (!thread.id().equals(row.getT1()) || !subject.equals(thread.subjectId())
                            || !target.target().equals(thread.target().target()) || !target.branch().key().equals(thread.target().branch().key())) {
                        throw new IllegalStateException("Canvas AI thread identity mismatch");
                    }
                    return thread;
                }).collectList().map(List::copyOf));
    }

    @Override
    public Mono<List<Turn>> turns(TrustedActor actor, Query query, int limit) {
        var target = query.target();
        var cursor = ArticleCanvasAiStore.cursor(query.cursor());
        String subject = actor.principal().subjectId();
        return read(actor, target, () -> threadExists(target, subject, query.threadId()).then(Mono.defer(() -> owned(target, subject, """
                        SELECT id, body_json FROM arte_article_canvas_ai_turn WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND thread_id = :thread
                          AND (created_at < :at OR (created_at = :at AND id < :before)) ORDER BY created_at DESC, id DESC LIMIT :limit
                        """).bind("thread", query.threadId()).bind("at", cursor.at()).bind("before", cursor.id()).bind("limit", limit)
                .map((row, metadata) -> Tuples.of(row.get("id", String.class), row.get("body_json", String.class))).all()
                .publishOn(Schedulers.boundedElastic()).map(row -> {
                    var turn = ArticleCanvasAiStore.decodeTurn(row.getT2());
                    if (!turn.id().equals(row.getT1()) || !query.threadId().equals(turn.threadId())) {
                        throw new IllegalStateException("Canvas AI turn identity mismatch");
                    }
                    return turn;
                }).collectList().map(List::copyOf))));
    }

    @Override
    public Mono<JsonNode> materials(TrustedActor actor, Query query) {
        return read(actor, query.target(), (principal, snapshot) -> material(query.target(), principal.subjectId(), query.materialSnapshotId())
                .flatMap(material -> verifySources(principal, snapshot, material).thenReturn(material))
                .publishOn(Schedulers.boundedElastic()).map(material -> json.read(material.inputJson(), JsonNode.class)));
    }

    @Override
    public Mono<JsonNode> selection(TrustedActor actor, Options input) {
        var target = input.target();
        return read(actor, target, (principal, snapshot) -> draft(principal, snapshot, target, input.targetDraft())
                .flatMap(draft -> {
                    var source = input.candidateId() == null ? Mono.just(draft.source().source())
                            : candidate(target, principal.subjectId(), input.candidateId()).map(Candidate::source);
                    return source.publishOn(Schedulers.boundedElastic())
                            .map(text -> ArticleCanvasAiSource.options(draft.source().canvasType(), text));
                }));
    }

    @Override
    public Mono<CandidateView> candidate(TrustedActor actor, Query query) {
        var target = query.target();
        return read(actor, target, (principal, snapshot) -> candidate(target, principal.subjectId(), query.candidateId()).flatMap(candidate ->
                material(target, principal.subjectId(), candidate.materialId()).flatMap(material -> verifySources(principal, snapshot, material)
                        .then(draft(principal, snapshot, target, material.request().targetDraft()).thenReturn(false)
                                .onErrorReturn(ArticleFailure.class, true))
                        .map(stale -> new CandidateView(candidate, stale, material.request().targetDraft())))));
    }

    @Override
    public Mono<Void> requireRead(TrustedActor actor, TargetRef target) {
        return read(actor, target, Mono::empty);
    }

    @Override
    public Mono<Excerpt> reference(TrustedActor actor, TargetRef target, ResourceVersionRef ref) {
        return read(actor, target, (principal, snapshot) -> sources.previewInSnapshot(principal, snapshot, ref));
    }

    @Override
    public Mono<Material> persistMaterial(TrustedActor actor, Material material) {
        String subject = actor.principal().subjectId();
        if (!subject.equals(material.subjectId())) return Mono.error(new ArticleFailure(ACCESS_DENIED));
        TargetRef target = material.request().target();
        return Mono.fromCallable(() -> ArticleCanvasAiStore.encodeMaterial(material)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(body -> write(actor, principal -> access.requireReadAndEdit(principal, target.target())
                        .onErrorMap(PlatformException.class, denied -> denied.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE ? denied : new ArticleFailure(ACCESS_DENIED))
                        .then(Mono.defer(() -> saveMaterial(target, material, body)))));
    }

    private Mono<Material> saveMaterial(TargetRef target, Material material, String body) {
        String subject = material.subjectId();
        var query = material.preview() == null ? owned(target, subject, """
                INSERT INTO arte_article_canvas_ai_material (id, tenant_id, workspace_id, article_id, subject_id, owner_key,
                    prepare_id, body_json, expires_at, created_at)
                VALUES (:id, :tenant, :space, :article, :subject, :owner, NULL, :body, :expiry, :created)
                """).bind("created", clock.instant()) : owned(target, subject, """
                UPDATE arte_article_canvas_ai_material SET prepare_id = :prepare, body_json = :body, expires_at = :expiry
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND subject_id = :subject
                  AND owner_key = :owner AND id = :id AND prepare_id IS NULL
                """).bind("prepare", material.preview().prepareId());
        return query.bind("id", material.id()).bind("body", body).bind("expiry", material.expiresAt())
                .fetch().rowsUpdated().filter(count -> count == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(IDEMPOTENCY_CONFLICT))).thenReturn(material);
    }

    @Override
    public Flux<Work> pendingWork() {
        return Flux.defer(() -> database.sql("""
                        SELECT t.id, t.subject_id, t.operation_key, t.fencing, m.body_json
                        FROM arte_article_canvas_ai_turn t JOIN arte_article_canvas_ai_material m ON m.id = t.material_id
                        WHERE
                        """ + DUE + " ORDER BY t.created_at LIMIT 20").bind("now", clock.instant())
                .map((row, metadata) -> Tuples.of(row.get("id", String.class), row.get("subject_id", String.class),
                        row.get("operation_key", String.class), row.get("fencing", Long.class), row.get("body_json", String.class)))
                .all().publishOn(Schedulers.boundedElastic()).map(row -> new Work(row.getT1(), row.getT2(),
                        ArticleCanvasAiStore.decodeMaterial(row.getT5()).request().target(), row.getT3(), row.getT4())));
    }

    @Override
    public Mono<Boolean> claimWork(Work work) {
        return transactions.required(() -> {
            var now = clock.instant();
            return work(work, """
                    UPDATE arte_article_canvas_ai_turn t SET lease_until = :until, fencing = fencing + 1
                    WHERE t.tenant_id = :tenant AND t.workspace_id = :space AND t.article_id = :article
                      AND t.subject_id = :subject AND t.owner_key = :owner AND t.id = :id AND t.operation_key = :key
                      AND t.fencing = :fence AND
                    """ + DUE).bind("fence", work.fencing()).bind("now", now).bind("until", now.plusSeconds(30))
                    .fetch().rowsUpdated().map(count -> count == 1);
        });
    }

    @Override
    public Mono<WorkerInput> workerInput(Work work) {
        return Mono.defer(() -> work(work, """
                        SELECT t.body_json AS turn_body, m.body_json AS material_body
                        FROM arte_article_canvas_ai_turn t JOIN arte_article_canvas_ai_material m ON m.id = t.material_id
                        WHERE t.tenant_id = :tenant AND t.workspace_id = :space AND t.article_id = :article
                          AND t.subject_id = :subject AND t.owner_key = :owner AND t.id = :id AND t.operation_key = :key
                          AND t.fencing = :fence AND t.lease_until > :now
                        """).bind("fence", work.fencing() + 1).bind("now", clock.instant())
                .map((row, metadata) -> Tuples.of(row.get("turn_body", String.class), row.get("material_body", String.class))).one()
                .publishOn(Schedulers.boundedElastic()).map(row -> new WorkerInput(ArticleCanvasAiStore.decodeTurn(row.getT1()),
                        ArticleCanvasAiStore.decodeMaterial(row.getT2())))
                .filter(input -> work.turnId().equals(input.turn().id()) && work.operationKey().equals(input.turn().operationKey())
                        && input.turn().materialId().equals(input.material().id()) && work.subjectId().equals(input.material().subjectId())
                        && work.target().equals(input.material().request().target()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(OPERATION_PENDING))));
    }

    @Override
    public Mono<TrustedActor> workerActor(ExecutionContext context) {
        var expected = context.authorization().principal();
        return transactions.readOnly(() -> identities.findExecutionActorInSnapshot(expected.subjectId()).map(current -> current.actor())
                .filter(actor -> expected.sameIdentityAs(actor.principal()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED))));
    }

    @Override
    public Mono<Void> releaseWork(Work work) {
        return transactions.required(() -> work(work, """
                UPDATE arte_article_canvas_ai_turn t SET lease_until = NULL, next_attempt_at = :retry
                WHERE t.tenant_id = :tenant AND t.workspace_id = :space AND t.article_id = :article
                  AND t.subject_id = :subject AND t.owner_key = :owner AND t.id = :id AND t.operation_key = :key AND t.fencing = :fence
                """).bind("fence", work.fencing() + 1).bind("retry", clock.instant().plusSeconds(3)).then());
    }

    private DatabaseClient.GenericExecuteSpec work(Work work, String sql) {
        return owned(work.target(), work.subjectId(), sql).bind("id", work.turnId()).bind("key", work.operationKey());
    }

    @Override
    public Mono<CommandReceipt<Operation>> cancel(TrustedActor actor, CommandMeta meta, Cancel input, String digest) {
        var target = input.target();
        return write(actor, principal -> access.requireActions(principal, target.target(), List.of(ARTICLE_READ)).flatMap(ignored -> {
            String subject = principal.subjectId();
            var identity = new CommandIdentity(subject, new CommandScope(target.scope().tenantId(), target.scope().workspaceId()), CANCEL_COMMAND, meta.operationKey());
            return receipts.findCurrent(identity).flatMap(stored -> replayOperation(stored, meta, target, digest))
                    .switchIfEmpty(Mono.defer(() -> {
                        var accepted = PlatformTimes.businessNow(clock);
                        return requestCancel(target, subject, input).flatMap(value -> {
                            var receipt = new CommandReceipt<>(ids.nextId(), CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                                    value, value.threadVersion(), accepted, PlatformTimes.notBefore(clock, accepted));
                            return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, OPERATION_SCHEMA, receipt, 0))
                                    .filter(Boolean::booleanValue)
                                    .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                                    .thenReturn(receipt);
                        });
                    }));
        }));
    }

    private Mono<Operation> requestCancel(TargetRef target, String subject, Cancel input) {
        return turn(target, subject, input.turnId(), true).flatMap(turn -> thread(target, subject, turn.threadId(), true).flatMap(thread -> {
            if (thread.version() != input.expectedThreadVersion()) return Mono.error(new ArticleFailure(CANVAS_AI_BASE_CHANGED));
            if (settled(turn.executionState(), turn.candidateState())) return Mono.just(new Operation(target, thread.id(), thread.version(), turn));
            var next = new Turn(turn.id(), turn.threadId(), turn.parentTurnId(), turn.materialId(), turn.operationKey(), turn.requestDigest(),
                    turn.invocationId(), "CANCEL_REQUESTED", turn.candidateState(), turn.candidateId(), turn.question(), null, turn.version() + 1,
                    turn.createdAt(), turn.validation());
            return updateTurn(target, subject, next).thenReturn(new Operation(target, thread.id(), thread.version(), next));
        }));
    }

    private Mono<Void> updateTurn(TargetRef target, String subject, Turn turn) {
        return Mono.fromCallable(() -> ArticleCanvasAiStore.encodeTurn(turn)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(body -> owned(target, subject, """
                        UPDATE arte_article_canvas_ai_turn SET execution_state = :state, candidate_state = :candidate, body_json = :body
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND subject_id = :subject AND owner_key = :owner AND id = :id
                        """).bind("state", turn.executionState()).bind("candidate", turn.candidateState()).bind("body", body)
                        .bind("id", turn.id()).fetch().rowsUpdated().filter(count -> count == 1)
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(CANVAS_AI_BASE_CHANGED)))).then();
    }

    private static Mono<CommandReceipt<Operation>> replayOperation(StoredCommandReceipt stored, CommandMeta meta, TargetRef target, String digest) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!OPERATION_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Operation value) || !target.equals(value.target()) || value.threadVersion() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<Void> verifySources(Principal principal, WorkspaceSnapshot snapshot, Material material) {
        return Flux.fromIterable(material.references()).concatMap(ref -> sources.previewInSnapshot(principal, snapshot, ref), 1).then();
    }

    private Mono<R2dbcArticleCanvasWriteStore.CanvasDraft> draft(Principal principal, WorkspaceSnapshot snapshot, TargetRef target, DraftRef draft) {
        if (!canvasEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        return sources.canvasDraftInSnapshot(principal, snapshot, target, draft);
    }

    private Mono<Material> material(TargetRef target, String subject, String id) {
        if (id == null) return Mono.error(new ArticleFailure(NOT_FOUND));
        return owned(target, subject, """
                SELECT body_json FROM arte_article_canvas_ai_material WHERE tenant_id = :tenant AND workspace_id = :space
                  AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND id = :id
                """).bind("id", id).mapValue(String.class).one().publishOn(Schedulers.boundedElastic())
                .map(ArticleCanvasAiStore::decodeMaterial).filter(material -> id.equals(material.id()) && subject.equals(material.subjectId())
                        && target.target().equals(material.request().target().target())
                        && target.branch().key().equals(material.request().target().branch().key()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Candidate> candidate(TargetRef target, String subject, String id) {
        if (id == null) return Mono.error(new ArticleFailure(NOT_FOUND));
        return owned(target, subject, """
                SELECT body_json FROM arte_article_canvas_ai_candidate WHERE tenant_id = :tenant AND workspace_id = :space
                  AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND id = :id
                """).bind("id", id).mapValue(String.class).one().publishOn(Schedulers.boundedElastic())
                .map(ArticleCanvasAiStore::decodeCandidate).filter(candidate -> id.equals(candidate.id()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(candidate -> {
                    if (!candidate.expiresAt().isAfter(clock.instant())) return Mono.error(new ArticleFailure(CANVAS_AI_CANDIDATE_EXPIRED));
                    return threadExists(target, subject, candidate.threadId()).thenReturn(candidate);
                });
    }

    private Mono<Void> threadExists(TargetRef target, String subject, String id) {
        return thread(target, subject, id, false).then();
    }

    private Mono<Thread> thread(TargetRef target, String subject, String id, boolean lock) {
        if (id == null) return Mono.error(new ArticleFailure(NOT_FOUND));
        return owned(target, subject, """
                SELECT body_json FROM arte_article_canvas_ai_thread WHERE tenant_id = :tenant AND workspace_id = :space
                  AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND branch_id = :branch AND id = :id
                """ + (lock ? " FOR UPDATE" : "")).bind("branch", target.branch().key()).bind("id", id).mapValue(String.class).one()
                .publishOn(Schedulers.boundedElastic()).map(ArticleCanvasAiStore::decodeThread)
                .filter(thread -> id.equals(thread.id()) && subject.equals(thread.subjectId())
                        && target.target().equals(thread.target().target()) && target.branch().key().equals(thread.target().branch().key()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Turn> turn(TargetRef target, String subject, String id, boolean lock) {
        return owned(target, subject, """
                SELECT body_json FROM arte_article_canvas_ai_turn WHERE tenant_id = :tenant AND workspace_id = :space
                  AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND id = :id
                """ + (lock ? " FOR UPDATE" : "")).bind("id", id).mapValue(String.class).one()
                .publishOn(Schedulers.boundedElastic()).map(ArticleCanvasAiStore::decodeTurn).filter(turn -> id.equals(turn.id()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private <T> Mono<T> read(TrustedActor actor, TargetRef target, Supplier<Mono<T>> query) {
        return read(actor, target, (principal, snapshot) -> query.get());
    }

    private <T> Mono<T> write(TrustedActor actor, Function<Principal, Mono<T>> action) {
        return transactions.required(() -> identities.requireCurrentExecutionActor(actor.principal().subjectId())
                .map(current -> current.actor().principal()).filter(actor.principal()::equals)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                .onErrorMap(AccessDeniedException.class, ignored -> new ArticleFailure(ACCESS_DENIED)).flatMap(action));
    }

    private <T> Mono<T> read(TrustedActor actor, TargetRef target, BiFunction<Principal, WorkspaceSnapshot, Mono<T>> query) {
        return transactions.readOnly(() -> identities.findExecutionActorInSnapshot(actor.principal().subjectId())
                .map(current -> current.actor().principal()).filter(actor.principal()::equals)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                .flatMap(principal -> workspaces.displaySnapshot(principal, target.scope())
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                        .flatMap(snapshot -> access.requireReadInSnapshot(principal, target.target(), snapshot)
                                .thenReturn(Tuples.of(principal, snapshot))))
                .onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND))
                .flatMap(current -> query.apply(current.getT1(), current.getT2())));
    }

    private DatabaseClient.GenericExecuteSpec owned(TargetRef target, String subject, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("article", target.articleId()).bind("subject", subject).bind("owner", ContentDigests.sha256(subject));
    }
}
