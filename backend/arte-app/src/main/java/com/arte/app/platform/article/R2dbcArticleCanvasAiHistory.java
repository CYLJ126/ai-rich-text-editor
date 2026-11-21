package com.arte.app.platform.article;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleAiContextAdapter.Excerpt;
import com.arte.article.application.ArticleCanvasAiService.CandidateView;
import com.arte.article.application.ArticleCanvasAiService.PreparationHistory;
import com.arte.article.application.ArticleCanvasAiService.PreparationInputs;
import com.arte.article.application.ArticleCanvasAiService.PreparationTurn;
import com.arte.article.application.ArticleCanvasAiService.ReactiveHistory;
import com.arte.article.application.ArticleCanvasAiService.TurnUpdate;
import com.arte.article.application.ArticleCanvasAiSource;
import com.arte.article.application.ArticleCanvasService;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleCanvasAi.Adopt;
import com.arte.article.contract.ArticleCanvasAi.Adoption;
import com.arte.article.contract.ArticleCanvasAi.AdoptionQuery;
import com.arte.article.contract.ArticleCanvasAi.DraftRef;
import com.arte.article.contract.ArticleCanvasAi.Cancel;
import com.arte.article.contract.ArticleCanvasAi.Operation;
import com.arte.article.contract.ArticleCanvasAi.Options;
import com.arte.article.contract.ArticleCanvasAi.Prepare;
import com.arte.article.contract.ArticleCanvasAi.Query;
import com.arte.article.contract.ArticleCanvasAi.Submit;
import com.arte.article.contract.ArticleCanvasAi.TargetRef;
import com.arte.article.contract.ArticleCanvasAi.Turn;
import com.arte.article.contract.ArticleCanvasAi.Undo;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Candidate;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Material;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Thread;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Work;
import com.arte.article.infrastructure.ArticleCanvasAiStore.WorkerInput;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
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
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleCanvasAiService.CANCEL_COMMAND;
import static com.arte.article.application.ArticleCanvasAiService.ADOPTION_SCHEMA;
import static com.arte.article.application.ArticleCanvasAiService.ADOPT_COMMAND;
import static com.arte.article.application.ArticleCanvasAiService.OPERATION_SCHEMA;
import static com.arte.article.application.ArticleCanvasAiService.SUBMIT_COMMAND;
import static com.arte.article.application.ArticleCanvasAiService.UNDO_COMMAND;
import static com.arte.article.application.ArticleCanvasAiService.emptyDraftSource;
import static com.arte.article.application.ArticleCanvasAiService.checkPreparationDraft;
import static com.arte.article.application.ArticleCanvasAiService.checkPreparationParent;
import static com.arte.article.application.ArticleCanvasAiService.checkPreparationReference;
import static com.arte.article.application.ArticleCanvasAiService.checkPreparationThread;
import static com.arte.article.application.ArticleCanvasAiService.includePreparationTurn;
import static com.arte.article.application.ArticleCanvasAiService.preparationBasis;
import static com.arte.article.application.ArticleCanvasAiService.preparationHistoryStart;
import static com.arte.article.application.ArticleCanvasAiService.settled;
import static com.arte.article.application.ArticleCanvasAiService.usesCandidateBasis;
import static com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED;
import static com.arte.article.contract.ArticleErrorCode.AI_OPERATION_EXPIRED;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_BASE_CHANGED;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_CANDIDATE_EXPIRED;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_INVALID_OUTPUT;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_AI_THREAD_BUSY;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_TARGET_MISSING;
import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.IDEMPOTENCY_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.OPERATION_PENDING;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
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
    private final R2dbcArticleCanvasWriteStore drafts;
    private final R2dbcArticleRevisionCommands revisions;
    private final R2dbcCommandReceiptStore receipts;
    private final PlatformIdGenerator ids;
    private final PublicOutboxStore outbox;
    private final PlatformJson json;
    private final Clock clock;
    private final boolean canvasEnabled;
    private volatile boolean schemaAvailable;

    public R2dbcArticleCanvasAiHistory(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      PlatformJson json, R2dbcArticleSourceAuthorization sources, R2dbcArticleRevisionCommands revisions, R2dbcCommandReceiptStore receipts,
                                      PlatformIdGenerator ids, PublicOutboxStore outbox, @Qualifier("platformWorkspaceClock") Clock clock,
                                      @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled,
                                      @Value("${arte.article.canvas.enabled:false}") boolean canvasEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.access = new R2dbcArticleWriteAccess(database, workspaces, json, clock, organizationEnabled);
        this.sources = sources;
        this.drafts = new R2dbcArticleCanvasWriteStore(database, json);
        this.revisions = revisions;
        this.receipts = receipts;
        this.ids = ids;
        this.outbox = outbox;
        this.json = json;
        this.clock = clock;
        this.canvasEnabled = canvasEnabled;
    }

    @Override
    public boolean available() {
        return schemaAvailable;
    }

    void markSchemaAvailable() {
        schemaAvailable = true;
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
        return executeOperation(actor, meta, input.target(), CANCEL_COMMAND, digest, List.of(ARTICLE_READ),
                (subject, operationId) -> requestCancel(input.target(), subject, input));
    }

    @Override
    public Mono<CommandReceipt<Operation>> submit(TrustedActor actor, CommandMeta meta, Submit input, String encoded, boolean enabled) {
        String digest = DefaultCommandExecutor.digest(List.of(encoded));
        return executeOperation(actor, meta, input.target(), SUBMIT_COMMAND, digest, List.of(ARTICLE_READ, ARTICLE_EDIT),
                (subject, operationId) -> requestSubmit(subject, operationId, meta.operationKey(), input, ContentDigests.sha256(encoded), enabled));
    }

    @Override
    public Mono<Turn> turnForReceipt(TrustedActor actor, Query query) {
        if (query.operationKey() == null) return Mono.error(new ArticleFailure(NOT_FOUND));
        var target = query.target();
        String subject = actor.principal().subjectId();
        return read(actor, target, () -> owned(target, subject, """
                        SELECT body_json FROM arte_article_canvas_ai_turn WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND operation_key = :key
                        """).bind("key", query.operationKey()).mapValue(String.class).one()
                .publishOn(Schedulers.boundedElastic()).map(ArticleCanvasAiStore::decodeTurn)
                .filter(turn -> query.operationKey().equals(turn.operationKey()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(turn -> threadExists(target, subject, turn.threadId()).thenReturn(turn)));
    }

    @Override
    public Mono<Operation> operation(TrustedActor actor, TargetRef target, String turnId) {
        String subject = actor.principal().subjectId();
        return read(actor, target, () -> turn(target, subject, turnId, false).flatMap(turn -> thread(target, subject, turn.threadId(), false)
                .map(thread -> new Operation(target, thread.id(), thread.version(), turn))));
    }

    @Override
    public Mono<Material> advanceMaterial(TrustedActor actor, TargetRef target, String materialId) {
        return read(actor, target, () -> material(target, actor.principal().subjectId(), materialId));
    }

    @Override
    public Mono<Material> prepareMaterial(TrustedActor actor, Prepare input, Function<PreparationInputs, Material> compose) {
        var target = input.target();
        String subject = actor.principal().subjectId();
        return read(actor, target, (principal, snapshot) -> draft(principal, snapshot, target, input.targetDraft())
                .doOnNext(current -> checkPreparationDraft(input, current.source()))
                .flatMap(current -> prepareThread(input, subject).then(Mono.defer(() ->
                        preparationInputs(principal, snapshot, input, current.source()))))
                .publishOn(Schedulers.boundedElastic()).map(compose)
                .flatMap(material -> Flux.fromIterable(material.references()).filter(ref -> !input.references().contains(ref))
                        .concatMap(ref -> sources.previewInSnapshot(principal, snapshot, ref), 1).then(Mono.just(material))));
    }

    private Mono<Void> prepareThread(Prepare input, String subject) {
        if (input.threadId() == null) return Mono.fromRunnable(() -> checkPreparationThread(input, null));
        return thread(input.target(), subject, input.threadId(), false).doOnNext(value -> checkPreparationThread(input, value)).then();
    }

    private Mono<PreparationInputs> preparationInputs(Principal principal, WorkspaceSnapshot snapshot, Prepare input, ArticleCanvas.Source draft) {
        String subject = principal.subjectId();
        var parent = input.parentTurnId() == null ? Mono.just(Optional.<Turn>empty())
                : turn(input.target(), subject, input.parentTurnId(), false).doOnNext(value -> checkPreparationParent(input, value)).singleOptional();
        return parent.flatMap(prior -> prepareBasis(input, subject, draft).flatMap(basis ->
                prepareHistory(input, subject).flatMap(history -> prepareClarification(input, subject, prior).flatMap(clarification ->
                        preparationExcerpts(principal, snapshot, input).flatMap(excerpts ->
                                baseRevision(input.target(), subject).map(revision ->
                                        new PreparationInputs(basis.getT1(), basis.getT2(), history, clarification.orElse(null), excerpts, revision)))))));
    }

    private Mono<Tuple2<String, List<ResourceVersionRef>>> prepareBasis(Prepare input, String subject, ArticleCanvas.Source draft) {
        if (!usesCandidateBasis(input)) return Mono.fromSupplier(() -> Tuples.of(preparationBasis(input, draft, null), List.of()));
        return candidate(input.target(), subject, input.basis().candidateId()).flatMap(candidate -> {
            String basis = preparationBasis(input, draft, candidate);
            return material(input.target(), subject, candidate.materialId()).map(material -> Tuples.of(basis, material.references()));
        });
    }

    private Mono<Optional<PreparationTurn>> prepareClarification(Prepare input, String subject, Optional<Turn> prior) {
        if (prior.isEmpty() || !"NEEDS_INPUT".equals(prior.get().candidateState())) return Mono.just(Optional.empty());
        Turn turn = prior.orElseThrow();
        return material(input.target(), subject, turn.materialId()).map(material -> new PreparationTurn(turn, material, null)).singleOptional();
    }

    private Mono<List<Excerpt>> preparationExcerpts(Principal principal, WorkspaceSnapshot snapshot, Prepare input) {
        return Flux.fromIterable(input.references()).concatMap(ref -> {
            checkPreparationReference(ref);
            return sources.previewInSnapshot(principal, snapshot, ref);
        }, 1).collectList();
    }

    private Mono<Long> baseRevision(TargetRef target, String subject) {
        if (target.branch().draftId() == null) return Mono.just(target.branch().revisionNo());
        return database.sql("""
                        SELECT base_revision FROM arte_article_draft WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND subject_id = :subject AND id = :id AND state = 'EDITING'
                        """).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("article", target.articleId()).bind("subject", subject).bind("id", target.branch().draftId()).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<PreparationHistory> prepareHistory(Prepare input, String subject) {
        return Mono.defer(() -> {
            String head = preparationHistoryStart(input);
            List<PreparationTurn> turns = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            return prepareAncestors(input, subject, head, new HashSet<>(), turns, notes)
                    .then(Mono.fromSupplier(() -> new PreparationHistory(turns.reversed(), notes)));
        });
    }

    private Mono<Void> prepareAncestors(Prepare input, String subject, String id, Set<String> visited, List<PreparationTurn> accepted, List<String> notes) {
        return Mono.defer(() -> {
            if (id == null) return Mono.empty();
            if (visited.size() >= 100 || accepted.size() >= input.history().maxTurns()) {
                notes.add("较早历史未发送");
                return Mono.empty();
            }
            if (!visited.add(id)) return Mono.error(new ArticleFailure(CANVAS_AI_INVALID_OUTPUT));
            return turn(input.target(), subject, id, false).flatMap(turn -> {
                checkPreparationParent(input, turn);
                Mono<Void> include;
                if (includePreparationTurn(turn)) {
                    include = material(input.target(), subject, turn.materialId()).flatMap(material -> {
                        if (turn.candidateId() == null) return Mono.just(new PreparationTurn(turn, material, null));
                        return storedCandidate(input.target(), subject, turn.candidateId())
                                .map(candidate -> new PreparationTurn(turn, material, candidate.result().path("summary").asString()));
                    }).doOnNext(accepted::add).then();
                } else {
                    notes.add("未发送未完成或失败轮次 " + turn.id());
                    include = Mono.empty();
                }
                return include.then(prepareAncestors(input, subject, turn.parentTurnId(), visited, accepted, notes));
            });
        });
    }

    @Override
    public Mono<CommandReceipt<?>> adoptionReceipt(TrustedActor actor, AdoptionQuery query) {
        var target = query.target();
        String subject = actor.principal().subjectId();
        var identity = new CommandIdentity(subject, commandScope(target), "article:canvas-ai:" + query.command(), query.operationKey());
        return read(actor, target, () -> receipts.find(identity).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(stored -> {
                    var receipt = stored.receipt();
                    if (!ADOPTION_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                            || !(receipt.value() instanceof Adoption adoption) || adoption.threadVersion() != receipt.resultVersion()) {
                        return Mono.error(new ArticleFailure(NOT_FOUND));
                    }
                    return adoption(target, subject, adoption.adoptionId(), false)
                            .flatMap(row -> threadExists(target, subject, row.threadId())).thenReturn(receipt);
                }));
    }

    @Override
    public Mono<CommandReceipt<Adoption>> adopt(TrustedActor actor, CommandMeta meta, Adopt input, String digest) {
        var target = input.target();
        var principal = actor.principal();
        String subject = principal.subjectId();
        return executeAdoption(actor, meta, target, ADOPT_COMMAND, digest, (snapshot, operation) ->
                candidate(target, subject, input.candidateId()).flatMap(candidate -> {
                    if (!candidate.resultDigest().equals(input.resultDigest()) || !candidate.sourceDigest().equals(input.candidateSourceDigest())) {
                        return Mono.error(new ArticleFailure(CANVAS_AI_INVALID_OUTPUT));
                    }
                    return material(target, subject, candidate.materialId()).flatMap(material -> verifySources(principal, snapshot, material)
                            .then(Mono.defer(() -> thread(target, subject, candidate.threadId(), true)))
                            .flatMap(thread -> {
                                if (thread.version() != input.expectedThreadVersion()) return Mono.error(new ArticleFailure(CANVAS_AI_BASE_CHANGED));
                                if (!canvasEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
                                return "NEW_DRAFT".equals(input.destination())
                                        ? adoptAsNewDraft(principal, snapshot, input, operation, candidate, material, thread)
                                        : applyAdoption(target, input, subject, operation, candidate, material, thread);
                            }));
                }));
    }

    private Mono<Adoption> applyAdoption(TargetRef target, Adopt input, String subject, String operation, Candidate candidate, Material material, Thread thread) {
        DraftRef expected = input.targetDraft();
        if (!expected.equals(material.request().targetDraft())) {
            return Mono.error(new ArticleFailure(CANVAS_AI_BASE_CHANGED));
        }
        return sources.lockCanvasDraft(target, expected, subject)
                .onErrorMap(ArticleFailure.class, ignored -> new ArticleFailure(CANVAS_AI_BASE_CHANGED))
                .flatMap(draft -> replaceDraft(target, subject, expected, draft, material.request().canvasType(), candidate.source(), candidate.sourceDigest())
                        .flatMap(saved -> {
                            var prior = draft.source();
                            var stored = new ArticleCanvasAiStore.Adoption(operation, candidate.id(), thread.id(), saved.canvasDraftId(),
                                    draft.editor(), expected, prior.source(), prior.sourceDigest(), saved.sourceDigest(),
                                    saved.canvasDraftVersion(), "APPLIED", saved.updatedAt());
                            return saveAdoption(target, subject, stored, true)
                                    .then(Mono.defer(() -> advanceAdoption(target, thread, operation, ADOPT_COMMAND, saved, candidate.source(), stored, true)));
                        }));
    }

    private Mono<Adoption> adoptAsNewDraft(Principal principal, WorkspaceSnapshot snapshot, Adopt input, String operation,
                                          Candidate candidate, Material material, Thread thread) {
        var target = input.target();
        var position = input.targetDraft().targetNode();
        if ("REPLACE".equals(position.kind())) return Mono.error(new ArticleFailure(CANVAS_TARGET_MISSING));
        String editor = ids.nextId();
        var source = new ArticleCanvas.Source(material.request().canvasType(), "AI 画布", candidate.source(), candidate.sourceDigest(), 1);
        var draft = new ArticleCanvas.SaveDraft(target.scope(), target.articleId(), target.branch(), position, editor, null, 0, source);
        var meta = new CommandMeta(ArticleCanvasAiSource.digest("article-canvas-ai:new-" + operation), operation);
        return revisions.createAiCanvasDraftInTransaction(principal, snapshot, meta, draft).flatMap(receipt -> {
            var saved = receipt.value();
            String before = emptyDraftSource(source.canvasType());
            String beforeDigest = ArticleCanvasAiSource.digest(before);
            var initial = new DraftRef(saved.canvasDraftId(), 0, editor, beforeDigest, position);
            var stored = new ArticleCanvasAiStore.Adoption(operation, candidate.id(), thread.id(), saved.canvasDraftId(), editor, initial,
                    before, beforeDigest, saved.sourceDigest(), saved.canvasDraftVersion(), "APPLIED", saved.updatedAt());
            return saveAdoption(target, principal.subjectId(), stored, true).then(Mono.defer(() ->
                    advanceAdoption(target, thread, operation, ADOPT_COMMAND, saved, candidate.source(), stored, true)));
        });
    }

    @Override
    public Mono<CommandReceipt<Adoption>> undo(TrustedActor actor, CommandMeta meta, Undo input, String digest) {
        var target = input.target();
        String subject = actor.principal().subjectId();
        return executeAdoption(actor, meta, target, UNDO_COMMAND, digest, (snapshot, operation) ->
                adoption(target, subject, input.adoptionId(), true).flatMap(old -> {
                    if (!"APPLIED".equals(old.state()) || !old.editorInstance().equals(input.editorInstance())
                            || old.afterVersion() != input.expectedDraftVersion() || !old.afterDigest().equals(input.expectedSourceDigest())) {
                        return Mono.error(new ArticleFailure(CANVAS_AI_BASE_CHANGED));
                    }
                    return thread(target, subject, old.threadId(), true).flatMap(thread -> undoAdoption(target, old, thread, operation));
                }));
    }

    private Mono<Adoption> undoAdoption(TargetRef target, ArticleCanvasAiStore.Adoption old, Thread thread, String operation) {
        if (!canvasEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        String subject = thread.subjectId();
        var expected = new DraftRef(old.canvasDraftId(), old.afterVersion(), old.editorInstance(), old.afterDigest(), old.targetDraft().targetNode());
        return sources.lockCanvasDraft(target, expected, subject).flatMap(draft ->
                replaceDraft(target, subject, expected, draft, thread.canvasType(), old.beforeSource(), old.beforeDigest())
                        .onErrorMap(ArticleFailure.class, failure -> new ArticleFailure(CANVAS_AI_BASE_CHANGED))
                        .flatMap(saved -> {
                            var undone = new ArticleCanvasAiStore.Adoption(old.id(), old.candidateId(), old.threadId(), old.canvasDraftId(),
                                    old.editorInstance(), old.targetDraft(), old.beforeSource(), old.beforeDigest(), old.afterDigest(),
                                    old.afterVersion(), "UNDONE", old.createdAt());
                            return saveAdoption(target, subject, undone, false)
                                    .then(Mono.defer(() -> advanceAdoption(target, thread, operation, UNDO_COMMAND, saved, old.beforeSource(), undone, false)));
                        }));
    }

    private Mono<ArticleCanvas.DraftReceipt> replaceDraft(TargetRef target, String subject, DraftRef expected,
                                                         R2dbcArticleCanvasWriteStore.CanvasDraft draft, String type, String sourceText, String digest) {
        if (!draft.source().canvasType().equals(type)) return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
        var proof = new ArticleCanvas.Source(type, draft.source().title(), sourceText, digest, 1);
        return Mono.fromCallable(() -> ArticleCanvasService.validateDraftSource(proof)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(pages -> {
                    int cover = Math.min(draft.source().coverPage(), pages.size());
                    var source = new ArticleCanvas.Source(type, proof.title(), sourceText, digest, cover);
                    var now = PlatformTimes.businessNow(clock);
                    return drafts.replaceDraft(target.target(), subject, expected.canvasDraftId(), expected.canvasDraftVersion(), source, pages, now)
                            .thenReturn(new ArticleCanvas.DraftReceipt(expected.canvasDraftId(), expected.canvasDraftVersion() + 1, digest, now));
                });
    }

    private Mono<Adoption> advanceAdoption(TargetRef target, Thread thread, String operation, String command, ArticleCanvas.DraftReceipt draft,
                                          String sourceText, ArticleCanvasAiStore.Adoption row, boolean undoAvailable) {
        long version = thread.version() + 1;
        var next = new Thread(thread.id(), thread.target(), thread.subjectId(), thread.canvasType(), thread.canvasDraftId(), version,
                thread.headTurnId(), thread.activeTurnId(), PlatformTimes.businessNow(clock));
        return saveThread(target, next, thread.version(), false).then(Mono.defer(() -> changed(target, thread.subjectId(), command, operation,
                        draft.canvasDraftId(), draft.canvasDraftVersion(), draft.updatedAt())))
                .thenReturn(new Adoption(row.id(), version, draft.canvasDraftId(), draft.canvasDraftVersion(), draft.sourceDigest(), sourceText,
                        row.editorInstance(), undoAvailable));
    }

    private Mono<CommandReceipt<Adoption>> executeAdoption(TrustedActor actor, CommandMeta meta, TargetRef target, String type, String digest,
                                                            BiFunction<WorkspaceSnapshot, String, Mono<Adoption>> apply) {
        String subject = actor.principal().subjectId();
        return write(actor, principal -> access.requireReadAndEdit(principal, target.target()).flatMap(snapshot -> {
            var identity = new CommandIdentity(subject, commandScope(target), type, meta.operationKey());
            return receipts.findCurrent(identity).flatMap(stored -> {
                if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                var receipt = stored.receipt();
                if (!ADOPTION_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                        || !(receipt.value() instanceof Adoption value) || value.threadVersion() != receipt.resultVersion()) {
                    return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
                }
                return adoption(target, subject, value.adoptionId(), false).flatMap(row -> threadExists(target, subject, row.threadId()))
                        .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
            }).switchIfEmpty(Mono.defer(() -> {
                String operation = ids.nextId();
                var accepted = PlatformTimes.businessNow(clock);
                return apply.apply(snapshot, operation).flatMap(value -> saveReceipt(identity, meta, digest, ADOPTION_SCHEMA, operation,
                        accepted, value, value.threadVersion()));
            }));
        }));
    }

    private Mono<Void> saveAdoption(TargetRef target, String subject, ArticleCanvasAiStore.Adoption adoption, boolean create) {
        return Mono.fromCallable(() -> ArticleCanvasAiStore.encodeAdoption(adoption)).subscribeOn(Schedulers.boundedElastic()).flatMap(body -> {
            var query = create ? owned(target, subject, """
                    INSERT INTO arte_article_canvas_ai_adoption (id, candidate_id, tenant_id, workspace_id, article_id, subject_id, owner_key, body_json)
                    VALUES (:id, :candidate, :tenant, :space, :article, :subject, :owner, :body)
                    """) : owned(target, subject, """
                    UPDATE arte_article_canvas_ai_adoption SET body_json = :body
                    WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND subject_id = :subject
                      AND owner_key = :owner AND id = :id AND candidate_id = :candidate
                    """);
            return written(query.bind("id", adoption.id()).bind("candidate", adoption.candidateId()).bind("body", body));
        });
    }

    private Mono<ArticleCanvasAiStore.Adoption> adoption(TargetRef target, String subject, String id, boolean lock) {
        return owned(target, subject, """
                        SELECT candidate_id, body_json FROM arte_article_canvas_ai_adoption WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND id = :id
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id)
                .map((row, metadata) -> Tuples.of(row.get("candidate_id", String.class), row.get("body_json", String.class))).one()
                .publishOn(Schedulers.boundedElastic()).map(row -> {
                    var adoption = ArticleCanvasAiStore.decodeAdoption(row.getT2());
                    if (!id.equals(adoption.id()) || !row.getT1().equals(adoption.candidateId())) throw new IllegalStateException("Canvas AI adoption identity mismatch");
                    return adoption;
                }).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    @Override
    public Mono<Operation> changeTurn(TrustedActor actor, TargetRef target, String turnId, Work lease, Function<Turn, TurnUpdate> change) {
        String subject = actor.principal().subjectId();
        if (lease != null && (!turnId.equals(lease.turnId()) || !subject.equals(lease.subjectId()) || !target.equals(lease.target()))) {
            return Mono.error(new ArticleFailure(OPERATION_PENDING));
        }
        return write(actor, principal -> access.requireActions(principal, target.target(), List.of(ARTICLE_READ))
                .then(Mono.defer(() -> turn(target, subject, turnId, true, lease)))
                .flatMap(current -> thread(target, subject, current.threadId(), true).flatMap(thread -> {
                    var revised = change.apply(current);
                    if (revised.turn() == current) return Mono.just(new Operation(target, thread.id(), thread.version(), current));
                    var candidate = revised.candidate();
                    var saveCandidate = candidate == null ? Mono.<Void>empty() : insertCandidate(target, subject, revised.turn(), candidate);
                    return saveCandidate.then(Mono.defer(() -> updateTurn(target, subject, revised.turn()))).then(Mono.defer(() -> {
                        if (!revised.finished() || !turnId.equals(thread.activeTurnId())) {
                            return Mono.just(new Operation(target, thread.id(), thread.version(), revised.turn()));
                        }
                        long version = thread.version() + 1;
                        var released = new Thread(thread.id(), thread.target(), subject, thread.canvasType(), thread.canvasDraftId(), version,
                                thread.headTurnId(), null, PlatformTimes.businessNow(clock));
                        return saveThread(target, released, thread.version(), false).thenReturn(new Operation(target, thread.id(), version, revised.turn()));
                    }));
                })));
    }

    private Mono<Void> insertCandidate(TargetRef target, String subject, Turn turn, Candidate candidate) {
        if (!candidate.id().equals(turn.candidateId()) || !candidate.turnId().equals(turn.id()) || !candidate.threadId().equals(turn.threadId())
                || !candidate.materialId().equals(turn.materialId())) return Mono.error(new IllegalStateException("Canvas AI candidate identity mismatch"));
        return Mono.fromCallable(() -> ArticleCanvasAiStore.encodeCandidate(candidate)).subscribeOn(Schedulers.boundedElastic()).flatMap(body -> written(
                owned(target, subject, """
                        INSERT INTO arte_article_canvas_ai_candidate (id, turn_id, tenant_id, workspace_id, article_id, subject_id, owner_key, body_json, expires_at)
                        VALUES (:id, :turn, :tenant, :space, :article, :subject, :owner, :body, :expires)
                        """).bind("id", candidate.id()).bind("turn", turn.id()).bind("body", body).bind("expires", candidate.expiresAt())));
    }

    private Mono<CommandReceipt<Operation>> executeOperation(TrustedActor actor, CommandMeta meta, TargetRef target, String type, String digest,
                                                              List<Action> actions, BiFunction<String, String, Mono<Operation>> apply) {
        return write(actor, principal -> access.requireActions(principal, target.target(), actions).flatMap(ignored -> {
            String subject = principal.subjectId();
            var identity = new CommandIdentity(subject, commandScope(target), type, meta.operationKey());
            return receipts.findCurrent(identity).flatMap(stored -> replayOperation(stored, meta, target, digest))
                    .switchIfEmpty(Mono.defer(() -> {
                        var accepted = PlatformTimes.businessNow(clock);
                        String operationId = ids.nextId();
                        return apply.apply(subject, operationId).flatMap(value -> saveReceipt(identity, meta, digest, OPERATION_SCHEMA,
                                operationId, accepted, value, value.threadVersion()));
                    }));
        }));
    }

    private <T> Mono<CommandReceipt<T>> saveReceipt(CommandIdentity identity, CommandMeta meta, String digest, String schema,
                                                    String operation, Instant accepted, T value, long version) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                value, version, accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, receipt, 0)).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                .thenReturn(receipt);
    }

    private Mono<Operation> requestSubmit(String subject, String operationId, String key, Submit input, String digest, boolean enabled) {
        var target = input.target();
        return preparedMaterial(target, subject, input.prepareId()).flatMap(material -> {
            if (!enabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
            return owned(target, subject, """
                            SELECT id FROM arte_article_canvas_ai_turn WHERE tenant_id = :tenant AND workspace_id = :space
                              AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND material_id = :material FOR UPDATE
                            """).bind("material", material.id()).mapValue(String.class).one().hasElement().flatMap(used -> {
                if (used) return Mono.error(new ArticleFailure(IDEMPOTENCY_CONFLICT));
                if (!material.expiresAt().isAfter(clock.instant()) || !material.preview().contentDigest().equals(input.contentDigest())
                        || input.expectedThreadVersion() != material.request().expectedThreadVersion()) {
                    return Mono.error(new ArticleFailure(AI_OPERATION_EXPIRED));
                }
                return sources.lockCanvasDraft(target, material.request().targetDraft(), subject)
                        .then(Mono.defer(() -> registerTurn(target, subject, material, operationId, key, digest)));
            });
        });
    }

    private Mono<Material> preparedMaterial(TargetRef target, String subject, String prepareId) {
        return owned(target, subject, """
                        SELECT id, body_json FROM arte_article_canvas_ai_material WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND prepare_id = :prepare FOR UPDATE
                        """).bind("prepare", prepareId)
                .map((row, metadata) -> Tuples.of(row.get("id", String.class), row.get("body_json", String.class))).one()
                .publishOn(Schedulers.boundedElastic()).map(row -> {
                    var material = ArticleCanvasAiStore.decodeMaterial(row.getT2());
                    if (!row.getT1().equals(material.id()) || !subject.equals(material.subjectId()) || material.preview() == null
                            || !prepareId.equals(material.preview().prepareId())) throw new IllegalStateException("Canvas AI prepared material mismatch");
                    return material;
                }).filter(material -> target.equals(material.request().target()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Operation> registerTurn(TargetRef target, String subject, Material material, String operationId, String key, String digest) {
        var request = material.request();
        var now = PlatformTimes.businessNow(clock);
        boolean fresh = request.threadId() == null;
        var current = fresh ? Mono.just(new Thread(ids.nextId(), target, subject, request.canvasType(), request.targetDraft().canvasDraftId(),
                0, null, null, now)) : thread(target, subject, request.threadId(), true);
        return current.flatMap(thread -> {
            if (thread.version() != request.expectedThreadVersion()) return Mono.error(new ArticleFailure(CANVAS_AI_BASE_CHANGED));
            if (thread.activeTurnId() != null) return Mono.error(new ArticleFailure(CANVAS_AI_THREAD_BUSY));
            var turn = new Turn(operationId, thread.id(), request.parentTurnId(), material.id(), key, digest,
                    null, "SUBMITTING", "PENDING", null, null, null, 1, now);
            var next = new Thread(thread.id(), thread.target(), subject, thread.canvasType(), thread.canvasDraftId(),
                    thread.version() + 1, turn.id(), turn.id(), now);
            return saveThread(target, next, thread.version(), fresh).then(Mono.defer(() -> insertTurn(target, subject, turn)))
                    .then(Mono.defer(() -> submitted(target, subject, turn, next))).thenReturn(new Operation(target, thread.id(), next.version(), turn));
        });
    }

    private Mono<Void> saveThread(TargetRef target, Thread thread, long expected, boolean fresh) {
        return Mono.fromCallable(() -> ArticleCanvasAiStore.encodeThread(thread)).subscribeOn(Schedulers.boundedElastic()).flatMap(body -> {
            var update = fresh ? owned(target, thread.subjectId(), """
                    INSERT INTO arte_article_canvas_ai_thread (id, tenant_id, workspace_id, article_id, subject_id, owner_key, branch_id,
                        version, active_turn_id, body_json, updated_at)
                    VALUES (:id, :tenant, :space, :article, :subject, :owner, :branch, :version, :active, :body, :now)
                    """).bind("branch", thread.target().branch().key()) : owned(target, thread.subjectId(), """
                    UPDATE arte_article_canvas_ai_thread SET version = :version, active_turn_id = :active, body_json = :body, updated_at = :now
                    WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND subject_id = :subject
                      AND owner_key = :owner AND id = :id AND version = :expected
                    """).bind("expected", expected);
            update = thread.activeTurnId() == null ? update.bindNull("active", String.class) : update.bind("active", thread.activeTurnId());
            return written(update.bind("id", thread.id()).bind("version", thread.version()).bind("body", body).bind("now", thread.updatedAt()));
        });
    }

    private Mono<Void> insertTurn(TargetRef target, String subject, Turn turn) {
        return Mono.fromCallable(() -> ArticleCanvasAiStore.encodeTurn(turn)).subscribeOn(Schedulers.boundedElastic()).flatMap(body -> written(
                owned(target, subject, """
                        INSERT INTO arte_article_canvas_ai_turn (id, tenant_id, workspace_id, article_id, subject_id, owner_key, thread_id,
                            material_id, operation_key, request_digest, execution_state, candidate_state, body_json, created_at)
                        VALUES (:id, :tenant, :space, :article, :subject, :owner, :thread, :material, :key, :digest, :state, :candidate, :body, :now)
                        """).bind("id", turn.id()).bind("thread", turn.threadId()).bind("material", turn.materialId()).bind("key", turn.operationKey())
                        .bind("digest", turn.requestDigest()).bind("state", turn.executionState()).bind("candidate", turn.candidateState())
                        .bind("body", body).bind("now", turn.createdAt())));
    }

    private Mono<Void> submitted(TargetRef target, String subject, Turn turn, Thread thread) {
        return changed(target, subject, SUBMIT_COMMAND, turn.id(), turn.id(), thread.version(), turn.createdAt());
    }

    private Mono<Void> changed(TargetRef target, String subject, String type, String operation, String resource, long version, Instant at) {
        var audit = database.sql("""
                INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                VALUES (:id, :subject, :tenant, :space, :action, :operation, :reason, :second, :nano)
                """).bind("id", ids.nextId()).bind("subject", subject).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("action", type).bind("operation", operation).bind("reason", resource).bind("second", at.getEpochSecond()).bind("nano", at.getNano());
        return audit.then().then(outbox.append(new PublicEvent(ids.nextId(), commandScope(target), type, 1, version, at, Map.of("resourceId", resource))));
    }

    private static CommandScope commandScope(TargetRef target) {
        return new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
    }

    private static Mono<Void> written(DatabaseClient.GenericExecuteSpec sql) {
        return sql.fetch().rowsUpdated().filter(count -> count == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(CANVAS_AI_BASE_CHANGED))).then();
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
                .flatMap(body -> written(owned(target, subject, """
                        UPDATE arte_article_canvas_ai_turn SET execution_state = :state, candidate_state = :candidate, body_json = :body
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND subject_id = :subject AND owner_key = :owner AND id = :id
                        """).bind("state", turn.executionState()).bind("candidate", turn.candidateState()).bind("body", body)
                        .bind("id", turn.id())));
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
        return storedCandidate(target, subject, id).flatMap(candidate -> {
            if (!candidate.expiresAt().isAfter(clock.instant())) return Mono.error(new ArticleFailure(CANVAS_AI_CANDIDATE_EXPIRED));
            return threadExists(target, subject, candidate.threadId()).thenReturn(candidate);
        });
    }

    private Mono<Candidate> storedCandidate(TargetRef target, String subject, String id) {
        if (id == null) return Mono.error(new ArticleFailure(NOT_FOUND));
        return owned(target, subject, """
                SELECT body_json FROM arte_article_canvas_ai_candidate WHERE tenant_id = :tenant AND workspace_id = :space
                  AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND id = :id
                """).bind("id", id).mapValue(String.class).one().publishOn(Schedulers.boundedElastic())
                .map(ArticleCanvasAiStore::decodeCandidate).filter(candidate -> id.equals(candidate.id()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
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
        return turn(target, subject, id, lock, null);
    }

    private Mono<Turn> turn(TargetRef target, String subject, String id, boolean lock, Work lease) {
        var query = owned(target, subject, """
                SELECT body_json FROM arte_article_canvas_ai_turn WHERE tenant_id = :tenant AND workspace_id = :space
                  AND article_id = :article AND subject_id = :subject AND owner_key = :owner AND id = :id
                """ + (lease == null ? "" : " AND operation_key = :key AND fencing = :fence AND lease_until > :now") + (lock ? " FOR UPDATE" : ""))
                .bind("id", id);
        if (lease != null) query = query.bind("key", lease.operationKey()).bind("fence", lease.fencing() + 1).bind("now", clock.instant());
        return query.mapValue(String.class).one().publishOn(Schedulers.boundedElastic()).map(ArticleCanvasAiStore::decodeTurn)
                .filter(turn -> id.equals(turn.id()) && (lease == null || lease.operationKey().equals(turn.operationKey())))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(lease == null ? NOT_FOUND : OPERATION_PENDING)));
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
