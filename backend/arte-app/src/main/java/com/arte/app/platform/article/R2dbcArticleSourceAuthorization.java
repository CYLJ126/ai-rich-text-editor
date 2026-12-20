package com.arte.app.platform.article;

import com.arte.ai.application.context.ResourceContexts;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.app.platform.ai.R2dbcLockedExecutionWorkspace;
import com.arte.app.platform.article.R2dbcArticleCanvasWriteStore.CanvasDraft;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleAiContextAdapter.Excerpt;
import com.arte.article.application.ArticleCanvasAiService;
import com.arte.article.application.ArticleCanvasDocument;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.contract.ArticleAi;
import com.arte.article.contract.ArticleCanvasAi;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasAiStore;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Material;
import com.arte.article.infrastructure.ArticleCanvasAiStore.Work;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 使用当前成员、策略和资源授权读取并复核固定文章资料。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:01 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.ai.enabled"}, havingValue = "true")
public final class R2dbcArticleSourceAuthorization implements ArticleAiContextAdapter.ReactiveSources {
    private static final String CANVAS_MATERIAL = "canvas-material-";
    private static final Comparator<ResourceVersionRef> SOURCE_ORDER = Comparator.comparing(ResourceVersionRef::resourceId)
            .thenComparing(ref -> Objects.toString(ref.draftId(), ""));

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcArticleWriteAccess access;
    private final R2dbcArticleCanvasWriteStore canvases;
    private final ObjectProvider<ArticleCanvasAiService.ReactiveHistory> canvasHistory;
    private final Clock clock;
    @Value("${arte.article.search.qa-enabled:false}")
    private boolean searchQaEnabled;

    @Autowired
    public R2dbcArticleSourceAuthorization(DatabaseClient database, PublicTransactionRunner transactions,
                                          R2dbcRbacIdentityService identities, PlatformJson json,
                                          @Qualifier("platformWorkspaceClock") Clock clock,
                                           ObjectProvider<ArticleCanvasAiService.ReactiveHistory> canvasHistory) {
        this(database, transactions, identities, json, clock, true, canvasHistory);
    }

    public R2dbcArticleSourceAuthorization(DatabaseClient database, PublicTransactionRunner transactions,
                                           R2dbcRbacIdentityService identities, PlatformJson json,
                                           Clock clock,
                                           boolean organizationEnabled,
                                          ObjectProvider<ArticleCanvasAiService.ReactiveHistory> canvasHistory) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.access = new R2dbcArticleWriteAccess(database, workspaces, json, clock, organizationEnabled);
        this.canvases = new R2dbcArticleCanvasWriteStore(database, json);
        this.canvasHistory = canvasHistory;
        this.clock = clock;
    }

    @Override
    public Mono<Excerpt> preview(Authentication authentication, Scope scope, ResourceVersionRef ref) {
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current -> {
            var principal = current.actor().principal();
            return transactions.readOnly(() -> identities.displayName(principal.subjectId())
                    .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable))
                    .then(workspaces.displaySnapshot(principal, scope).switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable)))
                    .flatMap(snapshot -> previewInSnapshot(principal, snapshot, ref)));
        }).onErrorMap(PlatformException.class, cause -> new AccessDeniedException("AI source unavailable", cause))
                .onErrorMap(IllegalArgumentException.class, cause -> new AccessDeniedException("AI source unavailable", cause));
    }

    Mono<Excerpt> previewInSnapshot(Principal principal, WorkspaceSnapshot snapshot, ResourceVersionRef ref) {
        if (!sourceScope(snapshot, ref).equals(snapshot.workspace().scope())) return Mono.error(unavailable());
        return requireAccess(principal, snapshot, List.of(ref), Purpose.REPLAY, false, false)
                .then(Mono.defer(() -> readExcerpt(principal, snapshot, ref)))
                .onErrorMap(PlatformException.class, cause -> new AccessDeniedException("AI source unavailable", cause))
                .onErrorMap(IllegalArgumentException.class, cause -> new AccessDeniedException("AI source unavailable", cause));
    }

    Mono<Excerpt> mcpExcerpt(Principal principal, WorkspaceSnapshot snapshot, ResourceVersionRef ref) {
        return requireAccess(principal, snapshot, List.of(ref), Purpose.EXTERNAL_SEND, false, false)
                .then(Mono.defer(() -> readExcerpt(principal, snapshot, ref)));
    }

    private Mono<Excerpt> readExcerpt(Principal principal, WorkspaceSnapshot snapshot, ResourceVersionRef ref) {
        Scope scope = snapshot.workspace().scope();
        long version = ArticleAiContextAdapter.fixedVersion(ref.version());
        return article(scope, ref, """
                SELECT metadata_snapshot, canonical_json, plain_text FROM arte_article_revision
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :version
                """).bind("version", version)
                .map((row, metadata) -> new SourceRevision(row.get("metadata_snapshot", String.class),
                        row.get("canonical_json", String.class), row.get("plain_text", String.class))).one()
                .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable))
                .flatMap(revision -> readContent(principal, snapshot, ref, Mono.just(revision.canonical()))
                        .map(text -> ArticleAiContextAdapter.excerpt(ArticleDocumentCodec.readRevisionMetadata(revision.metadata()).title(),
                                ref, revision.plainText(), text)));
    }

    private Mono<String> draftText(Principal principal, Scope scope, ResourceVersionRef ref, Long version) {
        String sql = """
                SELECT canonical_json FROM arte_article_draft
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id
                  AND subject_id = :subject AND state = 'EDITING'
                """;
        if (version != null) sql += " AND base_revision = :version";
        if (ref.draftRevision() != null) sql += " AND draft_revision = :draftRevision";
        var query = article(scope, ref, sql).bind("id", ref.draftId()).bind("subject", principal.subjectId());
        if (version != null) query = query.bind("version", version);
        if (ref.draftRevision() != null) query = query.bind("draftRevision", ref.draftRevision());
        return query.mapValue(String.class).one().switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable));
    }

    @Override
    public Mono<ResourceVersionRef> pin(ResourceSelection selection, ExecutionContext context) {
        return inExecutionSnapshot(context, (principal, snapshot) -> {
            var probe = new ResourceVersionRef(selection.resourceType(), selection.resourceId(), selection.version(), selection.draftId(),
                    selection.rangeRef(), selection.draftId() == null ? null : "0".repeat(64), selection.draftRevision());
            return requireAccess(principal, snapshot, List.of(probe), Purpose.PREPARE, false, false).then(Mono.defer(() -> {
                Scope scope = snapshot.workspace().scope();
                long version = ArticleAiContextAdapter.fixedVersion(selection.version());
                var readDigest = probe.draftId() == null ? article(scope, probe, """
                        SELECT content_digest FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :version
                        """).bind("version", version).mapValue(String.class).one()
                        : draftText(principal, scope, probe, version).publishOn(Schedulers.boundedElastic()).map(ContentDigests::sha256);
                return readDigest.switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable))
                        .map(digest -> new ResourceVersionRef(probe.resourceType(), probe.resourceId(), probe.version(), probe.draftId(),
                                probe.rangeRef(), digest, probe.draftRevision()));
            }));
        });
    }

    @Override
    public Mono<String> content(ResourceVersionRef ref, ExecutionContext context) {
        return inExecutionSnapshot(context, (principal, snapshot) -> sourceSnapshot(principal, snapshot, sourceScope(snapshot, ref), false)
                .flatMap(source -> requireAccess(principal, source, List.of(ref), Purpose.PREPARE, false, false)
                        .then(Mono.defer(() -> {
                            var scope = source.workspace().scope();
                            var formal = ArticleAiContextAdapter.preparedCanonical(scope, ref, context).switchIfEmpty(formalText(scope, ref));
                            return readContent(principal, source, ref, formal);
                        }))));
    }

    @Override
    public Mono<List<String>> contents(List<ResourceVersionRef> refs, ExecutionContext context) {
        var groups = refs.stream().filter(ArticleAiContextAdapter::selectsEvidence)
                .collect(java.util.stream.Collectors.groupingBy(R2dbcArticleSourceAuthorization::evidenceRevision,
                        java.util.LinkedHashMap::new, java.util.stream.Collectors.toList()));
        if (groups.isEmpty()) return ArticleAiContextAdapter.ReactiveSources.super.contents(refs, context);
        return Flux.fromIterable(groups.values()).concatMap(group -> readEvidence(group, context)
                        .flatMapMany(texts -> Flux.range(0, group.size()).map(i -> java.util.Map.entry(group.get(i), texts.get(i)))))
                .collectMap(java.util.Map.Entry::getKey, java.util.Map.Entry::getValue)
                .flatMapMany(prepared -> Flux.fromIterable(refs).concatMap(ref -> prepared.containsKey(ref)
                        ? Mono.just(prepared.get(ref)) : content(ref, context)))
                .collectList();
    }

    private Mono<List<String>> readEvidence(List<ResourceVersionRef> refs, ExecutionContext context) {
        ResourceVersionRef first = refs.getFirst();
        return Mono.deferContextual(values -> {
            var prepared = com.arte.ai.application.context.ChatMaterialPreparation.current(values);
            var texts = prepared == null ? List.<String>of() : prepared.find(context, refs);
            if (!texts.isEmpty()) return Mono.just(texts);
            return inExecutionSnapshot(context, (principal, snapshot) ->
                    requireAccess(principal, snapshot, refs, Purpose.PREPARE, false, false)
                            .then(first.draftId() == null ? formalText(snapshot.workspace().scope(), first)
                                    : draftText(principal, snapshot.workspace().scope(), first, ArticleAiContextAdapter.fixedVersion(first.version()))))
                    .publishOn(Schedulers.boundedElastic()).map(canonical -> ArticleAiContextAdapter.fixedEvidence(refs, canonical));
        });
    }

    private static ResourceVersionRef evidenceRevision(ResourceVersionRef ref) {
        return new ResourceVersionRef(ref.resourceType(), ref.resourceId(), ref.version(), ref.draftId(), null, ref.contentDigest(), ref.draftRevision());
    }

    @Override
    public Mono<String> admissionContent(ResourceVersionRef ref, ExecutionContext context) {
        if (ref.draftId() != null || ref.version() == null || ref.contentDigest() == null || isCanvasMaterial(ref)
                || ArticleAiContextAdapter.searchScope(ref) != null) {
            return ArticleAiContextAdapter.ReactiveSources.super.admissionContent(ref, context);
        }
        return inExecutionSnapshot(context, (principal, snapshot) -> {
            var scope = snapshot.workspace().scope();
            if (ArticleAiContextAdapter.requests(scope, List.of(ref), Purpose.ADMISSION).size() != 2) {
                return ArticleAiContextAdapter.ReactiveSources.super.admissionContent(ref, context);
            }
            // 同一正式版本读取同时验证固定摘要及正文，外发授权仍在当前快照内核对。
            var fixed = article(scope, ref, """
                    SELECT canonical_json FROM arte_article_revision
                    WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                      AND revision_no = :version AND content_digest = :digest
                    """).bind("version", ArticleAiContextAdapter.fixedVersion(ref.version())).bind("digest", ref.contentDigest())
                    .mapValue(String.class).one().switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable));
            return requireAccess(principal, snapshot, List.of(ref), Purpose.ADMISSION, false, false)
                    .then(readContent(principal, snapshot, ref, fixed));
        });
    }

    /**
     * Keeps search order while discarding sources the caller may not send to a model.
     */
    public Mono<RankedSource> pinSearchHit(Authentication authentication, Scope executionScope, ArticleSearch.Match hit) {
        if (hit.rankedPassage() == null) return Mono.empty();
        var summary = hit.article();
        Scope scope = summary.scope();
        Target target = new Target(scope, summary.articleId());
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current -> {
            Principal principal = current.actor().principal();
            return transactions.readOnly(() -> workspaces.displaySnapshot(principal, executionScope)
                    .flatMap(execution -> workspaces.displaySnapshot(principal, scope).filter(source -> permitsRoutes(source, execution)))
                    .flatMap(snapshot ->
                            access.requireActionsInSnapshot(principal, target, snapshot, List.of(ARTICLE_READ, ARTICLE_EGRESS))
                                    .then(article(scope, summary.articleId(), """
                                            SELECT r.canonical_json, r.content_digest
                                            FROM arte_article_document d JOIN arte_article_revision r
                                              ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id
                                              AND r.article_id = d.id AND r.revision_no = d.current_revision
                                            WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article
                                              AND d.state = 'ACTIVE' AND d.current_revision = :revision
                                            """).bind("revision", summary.revisionNo()).map((row, metadata) ->
                                            new RankedRevision(row.get("canonical_json", String.class), row.get("content_digest", String.class))).one())
                                    .publishOn(Schedulers.boundedElastic()).map(revision -> {
                                        var pinned = ArticleAiContextAdapter.pinSearchPassage(hit, revision.canonical(), revision.digest(), true);
                                        return new RankedSource(hit, pinned.reference(), hit.rankedPassage().chunkId(),
                                                pinned.evidence(), pinned.input());
                                    })));
        }).onErrorResume(PlatformException.class, failure -> switch (failure.getCode()) {
            case ACCESS_DENIED, POLICY_DENIED, NOT_FOUND -> Mono.empty();
            default -> Mono.error(failure);
        });
    }

    private record RankedRevision(String canonical, String digest) {
    }

    public record RankedSource(ArticleSearch.Match match, ResourceVersionRef reference, String chunkId, String passage,
                               String modelPassage) {
    }

    private Scope sourceScope(WorkspaceSnapshot snapshot, ResourceVersionRef reference) {
        Scope selected = ArticleAiContextAdapter.searchScope(reference);
        if (selected != null && !searchQaEnabled) throw unavailable();
        return selected == null ? snapshot.workspace().scope() : selected;
    }

    private Mono<WorkspaceSnapshot> sourceSnapshot(Principal principal, WorkspaceSnapshot original, Scope scope, boolean lock) {
        if (original.workspace().scope().equals(scope)) return Mono.just(original);
        return (lock ? workspaces.currentSnapshot(principal, scope) : workspaces.displaySnapshot(principal, scope))
                .filter(source -> permitsRoutes(source, original))
                .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable));
    }

    /**
     * A different workspace must allow every route the execution workspace can choose. The runtime
     * still checks the selected model and connection against its own policy and global egress rules.
     */
    private static boolean permitsRoutes(WorkspaceSnapshot source, WorkspaceSnapshot execution) {
        PolicyRules tenant = execution.tenant().policy().rules();
        PolicyRules workspace = execution.policy().rules();
        return permitsRoutes(source.tenant().policy().rules(), tenant, workspace)
                && permitsRoutes(source.policy().rules(), tenant, workspace);
    }

    private static boolean permitsRoutes(PolicyRules source, PolicyRules tenant, PolicyRules workspace) {
        return (source.personalCredentialsAllowed() || !tenant.personalCredentialsAllowed() || !workspace.personalCredentialsAllowed())
                && (Boolean.TRUE.equals(source.workspaceCredentialsAllowed()) || !Boolean.TRUE.equals(tenant.workspaceCredentialsAllowed())
                || !Boolean.TRUE.equals(workspace.workspaceCredentialsAllowed()))
                && coversRoutes(source.allowedProtocols(), tenant.allowedProtocols(), workspace.allowedProtocols())
                && coversRoutes(source.allowedProviders(), tenant.allowedProviders(), workspace.allowedProviders())
                && coversRoutes(source.allowedDestinations(), tenant.allowedDestinations(), workspace.allowedDestinations());
    }

    private static boolean coversRoutes(Set<String> source, Set<String> tenant, Set<String> workspace) {
        return tenant.stream().filter(workspace::contains).allMatch(source::contains);
    }

    private Mono<String> readContent(Principal principal, WorkspaceSnapshot snapshot, ResourceVersionRef ref, Mono<String> formal) {
        Scope scope = snapshot.workspace().scope();
        if (isCanvasMaterial(ref)) {
            return canvasMaterial(principal, scope, ref, false).flatMap(material ->
                    requireReferences(principal, snapshot, material.references(), Purpose.REPLAY, false, false, Set.of(ref))
                            .thenReturn(material.inputJson())).publishOn(Schedulers.boundedElastic());
        }
        var canonical = ref.draftId() == null ? formal : draftText(principal, scope, ref,
                ref.version() == null ? null : ArticleAiContextAdapter.fixedVersion(ref.version()));
        if (ArticleAiContextAdapter.selectsSavedSummary(ref)) {
            if (ref.draftId() != null || ref.version() == null) return Mono.error(unavailable());
            return canonical.flatMap(text -> article(scope, ref, """
                    SELECT metadata_snapshot FROM arte_article_revision
                    WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :version
                    """).bind("version", ArticleAiContextAdapter.fixedVersion(ref.version())).mapValue(String.class).one()
                    .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable))
                    .publishOn(Schedulers.boundedElastic()).map(metadata -> ArticleAiContextAdapter.fixedText(ref, text,
                            ArticleDocumentCodec.readRevisionMetadata(metadata).metadata().summary())));
        }
        return canonical.publishOn(Schedulers.boundedElastic()).map(text -> ArticleAiContextAdapter.fixedText(ref, text));
    }

    private Mono<String> formalText(Scope scope, ResourceVersionRef ref) {
        return Mono.defer(() -> article(scope, ref, """
                SELECT canonical_json FROM arte_article_revision
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :version
                """).bind("version", ArticleAiContextAdapter.fixedVersion(ref.version())).mapValue(String.class).one())
                .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable));
    }

    private <T> Mono<T> inExecutionSnapshot(ExecutionContext context, BiFunction<Principal, WorkspaceSnapshot, Mono<T>> work) {
        Supplier<Mono<T>> operation = () -> {
            var actor = context.authorization().principal();
            var scope = new Scope(context.authorization().tenantId(), context.authorization().workspaceId());
            return identities.requireExecutionPrincipalInSnapshot(actor)
                    .flatMap(principal -> workspaces.displaySnapshot(principal, scope)
                            .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable))
                            .flatMap(snapshot -> work.apply(principal, snapshot)));
        };
        return transactions.isTransactionActive().flatMap(active -> active ? operation.get() : transactions.readOnly(operation))
                .onErrorMap(PlatformException.class, cause -> new AccessDeniedException("AI source unavailable", cause))
                .onErrorMap(IllegalArgumentException.class, cause -> new AccessDeniedException("AI source unavailable", cause));
    }

    @Override
    public Mono<Void> check(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        if (purpose == Purpose.DISPATCH || purpose == Purpose.EXTERNAL_SEND) {
            return transactions.required(() -> checkLocked(refs, purpose, context, purpose == Purpose.EXTERNAL_SEND));
        }
        if (refs.isEmpty()) return Mono.empty();
        return inExecutionSnapshot(context, (principal, snapshot) -> {
            if (purpose != Purpose.CONVERSATION) return requireReferences(principal, snapshot, refs, purpose, false, false, Set.of());
            return Flux.fromIterable(refs).concatMap(ref -> {
                Scope scope = sourceScope(snapshot, ref);
                return sourceSnapshot(principal, snapshot, scope, false).flatMap(source ->
                        requireAccess(principal, source, List.of(ref), purpose, false, false)
                                .then(Mono.defer(() -> readContent(principal, source, ref, formalText(scope, ref)))));
            }).then();
        });
    }

    @Override
    public Mono<Void> requireInReactiveTransaction(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context) {
        return checkLocked(refs, purpose, context, true);
    }

    @Override
    public Mono<Void> requireCurrentTarget(ArticleAi.Submit request, ResourceVersionRef ref, ExecutionContext context) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            var target = request.target();
            var scope = target.scope();
            if (!sameScope(scope, context) || !target.articleId().equals(ref.resourceId())) {
                return Mono.error(new ArticleFailure(ACCESS_DENIED));
            }
            var actions = request.task().insertsAtCursor() ? List.of(ARTICLE_READ, ARTICLE_EDIT) : List.of(ARTICLE_READ);
            return lockedWorkspace(context, request.task() == ArticleAi.Task.TRANSLATE)
                    .flatMap(snapshot -> {
                        var principal = snapshot.tenant().principal();
                        return access.requireActions(principal, target, snapshot, actions, true)
                                .then(Mono.defer(() -> requireCurrentBase(scope, ref, request.selection().base(), principal.subjectId())));
                    });
        }));
    }

    Mono<Void> requireCurrentBase(Scope scope, ResourceVersionRef ref, ArticleAi.Base base, String subject) {
        var target = new Target(scope, ref.resourceId());
        if (base == null || base.draftId() != null) return requireCanonicalDigest(target, ref, base, subject);
        return formalBase(target, base, true, "r.revision_no, r.digest_version, r.content_digest")
                .map((row, metadata) -> {
                    requireMatchingFormalBase(row, base);
                    return new RevisionDigest(row.get("digest_version", String.class), row.get("content_digest", String.class));
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(digest -> {
                    if (!ArticleDocumentCodec.DIGEST_VERSION.equals(digest.version())) {
                        return requireCanonicalDigest(target, ref, base, subject);
                    }
                    return digest.value() != null && digest.value().equals(ref.contentDigest())
                            ? Mono.empty() : Mono.error(new ArticleFailure(STALE_ANCHOR));
                });
    }

    private record RevisionDigest(String version, String value) {
    }

    private Mono<Void> requireCanonicalDigest(Target target, ResourceVersionRef ref, ArticleAi.Base base, String subject) {
        return selectionBase(target, base, subject, true)
                .publishOn(Schedulers.boundedElastic())
                .filter(content -> ContentDigests.sha256(content).equals(ref.contentDigest()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(STALE_ANCHOR))).then();
    }

    Mono<String> selectionBase(Target target, ArticleAi.Base base, String subject, boolean lock) {
        if (base == null) return Mono.error(new ArticleFailure(STALE_ANCHOR));
        if (base.draftId() == null) {
            return formalBase(target, base, lock, "r.revision_no, r.canonical_json")
                    .map((row, metadata) -> {
                        requireMatchingFormalBase(row, base);
                        var canonical = row.get("canonical_json", String.class);
                        if (canonical == null) throw new ArticleFailure(NOT_FOUND);
                        return canonical;
                    }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
        }
        return article(target.scope(), target.articleId(), """
                SELECT version, current_revision FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """ + (lock ? " FOR UPDATE" : "")).map((row, metadata) -> !lock
                        || row.get("version", Long.class) == base.articleVersion() && row.get("current_revision", Long.class) == base.revisionNo()).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(matches -> matches ? targetContent(target, base, subject, lock) : Mono.error(new ArticleFailure(VERSION_CONFLICT)));
    }

    private DatabaseClient.GenericExecuteSpec formalBase(Target target, ArticleAi.Base base, boolean lock, String revisionColumns) {
        return article(target.scope(), target.articleId(), "SELECT d.version, d.current_revision, " + revisionColumns + """

                FROM arte_article_document d LEFT JOIN arte_article_revision r
                  ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id AND r.article_id = d.id
                  AND r.revision_no = :revision
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article
                """ + (lock ? " FOR UPDATE OF d" : "")).bind("revision", base.revisionNo());
    }

    private static void requireMatchingFormalBase(Row row, ArticleAi.Base base) {
        if (row.get("version", Long.class) != base.articleVersion() || row.get("current_revision", Long.class) != base.revisionNo()) {
            throw new ArticleFailure(VERSION_CONFLICT);
        }
        if (row.get("revision_no", Long.class) == null) throw new ArticleFailure(NOT_FOUND);
    }

    private Mono<String> targetContent(Target target, ArticleAi.Base base, String subject, boolean lock) {
        return article(target.scope(), target.articleId(), """
                SELECT canonical_json FROM arte_article_draft
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                  AND id = :draft AND subject_id = :subject AND state = 'EDITING' AND draft_revision = :draftRevision
                  AND base_article_version = :version AND base_revision = :revision
                """ + (lock ? " FOR UPDATE" : "")).bind("draft", base.draftId()).bind("subject", subject).bind("draftRevision", base.draftRevision())
                .bind("version", base.articleVersion()).bind("revision", base.revisionNo()).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(DRAFT_CONFLICT)));
    }

    @Override
    public Mono<Void> requireCanvasTarget(ArticleCanvasAi.TargetRef target, ArticleCanvasAi.DraftRef draft, String turnId,
                                          Work lease, ExecutionContext context) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            if (!sameScope(target.scope(), context)) return Mono.error(new ArticleFailure(ACCESS_DENIED));
            return identities.requireCurrentExecutionPrincipal(context.authorization().principal()).flatMap(principal -> {
                String subject = principal.subjectId();
                return access.requireReadAndEdit(principal, target.target())
                        .then(Mono.defer(() -> requireCanvasTurn(target, turnId, subject, lease)))
                        .then(Mono.defer(() -> lockCanvasDraft(target, draft, subject))).then();
            });
        }));
    }

    Mono<CanvasDraft> canvasDraftInSnapshot(Principal principal, WorkspaceSnapshot snapshot, ArticleCanvasAi.TargetRef target,
                                          ArticleCanvasAi.DraftRef draft) {
        return access.requireActionsInSnapshot(principal, target.target(), snapshot, List.of(ARTICLE_EDIT))
                .onErrorMap(PlatformException.class, denied -> denied.getCode() == com.arte.core.enums.platform.PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                        ? denied : new ArticleFailure(ACCESS_DENIED))
                .then(Mono.defer(() -> matchingCanvasDraft(target, draft, principal.subjectId(), false)));
    }

    Mono<CanvasDraft> lockCanvasDraft(ArticleCanvasAi.TargetRef target, ArticleCanvasAi.DraftRef draft, String subject) {
        return transactions.requireWritable().then(Mono.defer(() -> matchingCanvasDraft(target, draft, subject, true)));
    }

    private Mono<CanvasDraft> matchingCanvasDraft(ArticleCanvasAi.TargetRef target, ArticleCanvasAi.DraftRef draft, String subject, boolean lock) {
        return canvasBranchContent(target, subject, lock).flatMap(content -> (lock
                        ? canvases.draft(target.target(), subject, target.branch(), draft.canvasDraftId(), NOT_FOUND)
                        : canvases.readDraft(target.target(), subject, target.branch(), draft.canvasDraftId()))
                .filter(current -> current.version() == draft.canvasDraftVersion() && current.source().sourceDigest().equals(draft.sourceDigest())
                        && current.editor().equals(draft.editorInstance()) && current.position().equals(draft.targetNode()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(DRAFT_CONFLICT)))
                .publishOn(Schedulers.boundedElastic()).doOnNext(current -> {
                    if (!ArticleCanvasDocument.positionPathDigest(content, draft.targetNode()).equals(current.path())) {
                        throw new ArticleFailure(CANVAS_CONFLICT);
                    }
                }));
    }

    private Mono<Void> requireCanvasTurn(ArticleCanvasAi.TargetRef target, String turnId, String subject, Work lease) {
        return article(target.scope(), target.articleId(), """
                SELECT operation_key, execution_state, candidate_state, fencing, lease_until > :now AS lease_current
                FROM arte_article_canvas_ai_turn
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                  AND id = :turn AND subject_id = :subject AND owner_key = :owner FOR UPDATE
                """).bind("turn", turnId).bind("subject", subject).bind("owner", ContentDigests.sha256(subject)).bind("now", clock.instant())
                .map((row, metadata) -> {
                    if (lease != null) {
                        if (!lease.turnId().equals(turnId) || !lease.subjectId().equals(subject) || !lease.target().equals(target)
                                || !lease.operationKey().equals(row.get("operation_key", String.class))
                                || row.get("fencing", Long.class) != lease.fencing() + 1 || !Long.valueOf(1L).equals(row.get("lease_current", Long.class))) {
                            throw new ArticleFailure(OPERATION_PENDING);
                        }
                    }
                    String state = row.get("execution_state", String.class);
                    if ("CANCEL_REQUESTED".equals(state) || ArticleCanvasAiService.settled(state, row.get("candidate_state", String.class))) {
                        throw new ArticleFailure(CANVAS_AI_BASE_CHANGED);
                    }
                    return true;
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(lease == null ? NOT_FOUND : OPERATION_PENDING))).then();
    }

    private Mono<DocumentInput> canvasBranchContent(ArticleCanvasAi.TargetRef target, String subject, boolean lock) {
        var query = target.branch().draftId() == null ? article(target.scope(), target.articleId(), """
                SELECT r.document_schema, r.canonical_json FROM arte_article_document d JOIN arte_article_revision r
                  ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id AND r.article_id = d.id
                  AND r.revision_no = d.current_revision
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article AND d.state = 'ACTIVE'
                """ + (lock ? " FOR UPDATE" : "")) : article(target.scope(), target.articleId(), """
                SELECT document_schema, canonical_json FROM arte_article_draft
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                  AND id = :draft AND subject_id = :subject AND state = 'EDITING'
                """ + (lock ? " FOR UPDATE" : "")).bind("draft", target.branch().draftId()).bind("subject", subject);
        return query.map((row, metadata) -> new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private static boolean sameScope(Scope scope, ExecutionContext context) {
        return scope.tenantId().equals(context.authorization().tenantId()) && scope.workspaceId().equals(context.authorization().workspaceId());
    }

    private Mono<Void> checkLocked(List<ResourceVersionRef> refs, Purpose purpose, ExecutionContext context, boolean finalCheck) {
        boolean reuseLockedWorkspace = purpose == Purpose.ADMISSION || finalCheck && purpose == Purpose.DISPATCH;
        return transactions.requireWritable()
                .then(lockedWorkspace(context, reuseLockedWorkspace))
                .flatMap(snapshot -> requireReferences(snapshot.tenant().principal(), snapshot, refs, purpose, finalCheck, true, Set.of()))
                .onErrorMap(PlatformException.class, cause -> new AccessDeniedException("AI source unavailable", cause))
                .onErrorMap(IllegalArgumentException.class, cause -> new AccessDeniedException("AI source unavailable", cause));
    }

    private Mono<WorkspaceSnapshot> lockedWorkspace(ExecutionContext context, boolean reuseLockedWorkspace) {
        var scope = new Scope(context.authorization().tenantId(), context.authorization().workspaceId());
        var current = Mono.defer(() -> identities.requireCurrentExecutionPrincipal(context.authorization().principal())
                .flatMap(principal -> workspaces.currentSnapshot(principal, scope)));
        return reuseLockedWorkspace ? R2dbcLockedExecutionWorkspace.find(transactions, context).switchIfEmpty(current) : current;
    }

    private Mono<Void> requireReferences(Principal principal, WorkspaceSnapshot snapshot, List<ResourceVersionRef> refs,
                                         Purpose purpose, boolean finalCheck, boolean lock, Set<ResourceVersionRef> parents) {
        if (refs.isEmpty()) return Mono.empty();
        if (finalCheck && ArticleAiContextAdapter.requests(snapshot.workspace().scope(), refs, purpose).size() > 100) {
            return Mono.error(unavailable());
        }
        var scoped = new TreeMap<Scope, List<ResourceVersionRef>>(Comparator.comparing(Scope::tenantId).thenComparing(Scope::workspaceId));
        for (ResourceVersionRef ref : refs)
            scoped.computeIfAbsent(sourceScope(snapshot, ref), ignored -> new ArrayList<>()).add(ref);
        return Flux.fromIterable(scoped.entrySet()).concatMap(group ->
                sourceSnapshot(principal, snapshot, group.getKey(), lock).flatMap(source ->
                        requireAccess(principal, source, group.getValue(), purpose, finalCheck, lock)
                                .thenMany(Flux.fromIterable(group.getValue().stream().map(ref ->
                                                ArticleAiContextAdapter.selectsEvidence(ref) ? evidenceRevision(ref) : ref)
                                        .distinct().sorted(SOURCE_ORDER).toList())
                                        .concatMap(ref -> requireFixed(principal, source, ref, finalCheck, lock, parents))).then())).then();
    }

    private Mono<Void> requireAccess(Principal principal, WorkspaceSnapshot snapshot, List<ResourceVersionRef> refs,
                                     Purpose purpose, boolean finalCheck, boolean lock) {
        var scope = snapshot.workspace().scope();
        var requests = ArticleAiContextAdapter.requests(scope, refs, purpose);
        // 保持现有最终写门控的单批请求容量。
        if (finalCheck && requests.size() > 100) return Mono.error(unavailable());
        if (!requests.isEmpty()) {
            var resource = requests.getFirst().resource();
            if (resource.type().equals(ARTICLE) && requests.stream().allMatch(request -> resource.equals(request.resource()))) {
                return access.requireActions(principal, new Target(scope, resource.resourceId()), snapshot,
                        requests.stream().map(AccessRequest::action).toList(), lock);
            }
        }
        return Flux.fromIterable(requests).concatMap(request -> lock ? access.require(principal, snapshot, request)
                : access.requireInSnapshot(principal, snapshot, request)).then();
    }

    private Mono<Void> requireFixed(Principal principal, WorkspaceSnapshot snapshot, ResourceVersionRef ref, boolean finalCheck,
                                    boolean lock, Set<ResourceVersionRef> parents) {
        if (ref.contentDigest() == null) return Mono.error(unavailable());
        Scope scope = snapshot.workspace().scope();
        if (isCanvasMaterial(ref)) {
            if (parents.contains(ref) || parents.size() >= ResourceContexts.MAX_REFERENCES) {
                return Mono.error(unavailable());
            }
            return canvasMaterial(principal, scope, ref, lock)
                    .flatMap(material -> {
                        Set<ResourceVersionRef> path = new HashSet<>(parents);
                        path.add(ref);
                        return requireReferences(principal, snapshot, material.references(),
                                finalCheck ? Purpose.EXTERNAL_SEND : Purpose.REPLAY, finalCheck, lock, path);
                    });
        }
        if (ArticleAiContextAdapter.searchScope(ref) != null) {
            return article(scope, ref, """
                    SELECT r.revision_no FROM arte_article_document d JOIN arte_article_revision r
                      ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id
                      AND r.article_id = d.id AND r.revision_no = d.current_revision
                    WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article
                      AND d.state = 'ACTIVE' AND r.revision_no = :version AND r.content_digest = :digest
                    """ + (lock ? " FOR UPDATE" : "")).bind("version", ArticleAiContextAdapter.fixedVersion(ref.version()))
                    .bind("digest", ref.contentDigest()).mapValue(Long.class).one()
                    .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable)).then();
        }
        if (ref.draftId() == null) {
            if (ref.version() == null) return Mono.error(unavailable());
            return article(scope, ref, """
                    SELECT revision_no FROM arte_article_revision
                    WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                      AND revision_no = :version AND content_digest = :digest
                    """ + (lock ? " FOR UPDATE" : "")).bind("version", ArticleAiContextAdapter.fixedVersion(ref.version()))
                    .bind("digest", ref.contentDigest()).mapValue(Long.class).one()
                    .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable)).then();
        }
        String sql = """
                SELECT draft_revision FROM arte_article_draft
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                  AND id = :id AND subject_id = :subject AND state = 'EDITING' AND digest = :digest
                """;
        if (ref.version() != null) sql += " AND base_revision = :base";
        if (ref.draftRevision() != null) sql += " AND draft_revision = :draftRevision";
        var query = article(scope, ref, sql + (lock ? " FOR UPDATE" : "")).bind("id", ref.draftId())
                .bind("subject", principal.subjectId()).bind("digest", ref.contentDigest());
        if (ref.version() != null) query = query.bind("base", ArticleAiContextAdapter.fixedVersion(ref.version()));
        if (ref.draftRevision() != null) query = query.bind("draftRevision", ref.draftRevision());
        return query.mapValue(Long.class).one().switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable)).then();
    }

    private Mono<Material> canvasMaterial(Principal principal, Scope scope, ResourceVersionRef ref, boolean lock) {
        var canvas = canvasHistory.getIfAvailable();
        if (canvas == null || !canvas.available()) return Mono.error(unavailable());
        String subject = principal.subjectId();
        return article(scope, ref, """
                SELECT body_json FROM arte_article_canvas_ai_material
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                  AND subject_id = :subject AND owner_key = :owner AND id = :id
                """ + (lock ? " FOR UPDATE" : "")).bind("subject", subject).bind("owner", ContentDigests.sha256(subject))
                .bind("id", ref.rangeRef().substring(CANVAS_MATERIAL.length())).mapValue(String.class).one()
                .publishOn(Schedulers.boundedElastic()).map(ArticleCanvasAiStore::decodeMaterial)
                .filter(material -> ref.equals(material.reference()) && material.inputDigest().equals(ContentDigests.sha256(material.inputJson())))
                .switchIfEmpty(Mono.error(R2dbcArticleSourceAuthorization::unavailable));
    }

    private static boolean isCanvasMaterial(ResourceVersionRef ref) {
        return ref.rangeRef() != null && ref.rangeRef().startsWith(CANVAS_MATERIAL);
    }

    private DatabaseClient.GenericExecuteSpec article(Scope scope, ResourceVersionRef ref, String sql) {
        return article(scope, ref.resourceId(), sql);
    }

    private DatabaseClient.GenericExecuteSpec article(Scope scope, String articleId, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("article", articleId);
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("AI source unavailable");
    }

    /**
     * 固定修订的来源标题快照及正文。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 20:24 ✾
     */
    private record SourceRevision(String metadata, String canonical, String plainText) {
    }
}
