package com.arte.app.platform.article;

import com.arte.ainew.serialization.CanonicalJson;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.application.ArticleAnchors;
import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleGovernance.AccessApplication;
import com.arte.article.contract.ArticleGovernance.ChangeMaintenance;
import com.arte.article.contract.ArticleGovernance.ChangeProfile;
import com.arte.article.contract.ArticleGovernance.ChangeTerms;
import com.arte.article.contract.ArticleGovernance.Changed;
import com.arte.article.contract.ArticleGovernance.CreateLink;
import com.arte.article.contract.ArticleGovernance.CreateTemplate;
import com.arte.article.contract.ArticleGovernance.DisableTemplate;
import com.arte.article.contract.ArticleGovernance.Fixed;
import com.arte.article.contract.ArticleGovernance.Link;
import com.arte.article.contract.ArticleGovernance.Links;
import com.arte.article.contract.ArticleGovernance.LinkState;
import com.arte.article.contract.ArticleGovernance.LinkView;
import com.arte.article.contract.ArticleGovernance.MarkRead;
import com.arte.article.contract.ArticleGovernance.Maintenance;
import com.arte.article.contract.ArticleGovernance.MaintenanceState;
import com.arte.article.contract.ArticleGovernance.MaintenanceView;
import com.arte.article.contract.ArticleGovernance.Notice;
import com.arte.article.contract.ArticleGovernance.NoticeKind;
import com.arte.article.contract.ArticleGovernance.NoticeView;
import com.arte.article.contract.ArticleGovernance.Profile;
import com.arte.article.contract.ArticleGovernance.RequestReview;
import com.arte.article.contract.ArticleGovernance.Review;
import com.arte.article.contract.ArticleGovernance.ReviewAction;
import com.arte.article.contract.ArticleGovernance.ReviewNote;
import com.arte.article.contract.ArticleGovernance.ReviewState;
import com.arte.article.contract.ArticleGovernance.ReviewView;
import com.arte.article.contract.ArticleGovernance.Template;
import com.arte.article.contract.ArticleGovernance.UpdateReview;
import com.arte.article.contract.ArticleGovernance.UseTemplate;
import com.arte.article.contract.ArticleGovernance.WorkspaceTerms;
import com.arte.article.contract.ArticleGovernance.WritingSettings;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleGovernanceStore.Versioned;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.spi.ArticleWritingSettingsCommands;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.platform.PlatformChecks;
import io.r2dbc.spi.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleGovernanceService.EMPTY_PROFILE;
import static com.arte.article.application.ArticleGovernanceService.EMPTY_TERMS;
import static com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.PROPAGATION_DENIED;
import static com.arte.article.contract.ArticleErrorCode.STALE_ANCHOR;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.contract.ArticleGovernance.CHANGE_SCHEMA;
import static com.arte.article.contract.ArticleWriting.SAVE_RESULT_SCHEMA;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_CREATE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_COMMENT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EXPORT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;

/**
 * 读写文章治理的写作设置及通知状态，沿用既有存储标识和命令回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 16:22 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.governance", name = "enabled", havingValue = "true")
public final class R2dbcArticleWritingSettingsCommands implements ArticleWritingSettingsCommands {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcArticleWritingSettingsCommands.class);
    private static final int MAINTENANCE_PAGE_SIZE = 50;
    private static final int INBOX_REFRESH_PAGES = 10;
    private static final int LINKS_PAGE_SIZE = 50;
    private static final int LINKS_SCAN_PAGES = 10;
    private static final int TEMPLATE_PAGE_SIZE = 50;
    private static final int TEMPLATE_SCAN_PAGES = 10;
    private static final int REVIEW_PAGE_SIZE = 50;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcArticleWriteAccess articleAccess;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final PublicOutboxStore outbox;
    private final ArticleDocumentCodec codec;
    private final R2dbcArticleRevisionCommands revisions;
    private final Clock clock;
    private String reminderCursor = "";

    public R2dbcArticleWritingSettingsCommands(DatabaseClient database, PublicTransactionRunner transactions,
                                               R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                               PlatformJson json, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock,
                                               @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled,
                                               PublicOutboxStore outbox, ArticleDocumentCodec codec, R2dbcArticleRevisionCommands revisions) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.json = json;
        this.ids = ids;
        this.clock = clock;
        this.outbox = outbox;
        this.codec = codec;
        this.revisions = revisions;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.articleAccess = new R2dbcArticleWriteAccess(database, access, json, clock, organizationEnabled);
    }

    @Override
    public Mono<Void> markNoticeRead(Authentication authentication, MarkRead input) {
        if (input.id() == null || !input.id().matches("[a-f0-9]{64}")) {
            return Mono.error(new IllegalArgumentException("Invalid notice"));
        }
        var scope = input.scope();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return readableWorkspace(principal, scope).then(database.sql("""
                        UPDATE arte_article_inbox SET read_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND recipient = :recipient
                          AND id = :id AND read_at IS NULL
                        """).bind("now", PlatformTimes.businessNow(clock)).bind("tenant", scope.tenantId())
                        .bind("workspace", scope.workspaceId()).bind("recipient", principal.subjectId())
                        .bind("id", input.id()).fetch().rowsUpdated().then());
        }));
    }

    @Override
    public Mono<List<NoticeView>> inbox(Authentication authentication, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return readableWorkspace(principal, scope).flatMap(snapshot -> muted(scope, principal.subjectId()).flatMap(muted ->
                    muted ? Mono.just(List.of())
                            : refreshMaintenance(principal, snapshot, "", INBOX_REFRESH_PAGES).then(inbox(principal, snapshot))));
        }));
    }

    @Override
    public Mono<Void> requestAccess(Authentication authentication, AccessApplication input) {
        var target = new Target(input.scope(), input.articleId());
        return transactions.required(() -> identities.requireCurrentActor(authentication,
                subject -> activeAuthor(target, false).defaultIfEmpty(subject)).flatMap(pair -> {
            var actor = pair.current().actor().principal();
            return readableWorkspace(actor, target.scope()).flatMap(snapshot -> activeAuthor(target, true)
                    .filter(author -> author.equals(pair.relatedSubject()))
                    .flatMap(author -> Mono.justOrEmpty(pair.related()))
                    .filter(author -> author.status() == PrincipalStatusEnum.ACTIVE)
                    .flatMap(author -> mayRead(actor, target, snapshot).filter(readable -> !readable)
                            .flatMap(ignored -> readableWorkspace(author, target.scope())
                                    .flatMap(ownerScope -> mayRead(author, target, ownerScope))
                                    .onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, denied -> Mono.just(false)))
                            .filter(Boolean::booleanValue)
                            .flatMap(readable -> muted(target.scope(), author.subjectId()))
                            .filter(muted -> !muted)
                            .flatMap(ignored -> notice(author.subjectId(), target, NoticeKind.ACCESS_REQUEST, actor.subjectId(), actor.subjectId()))));
        }));
    }

    private Mono<String> activeAuthor(Target target, boolean lock) {
        return article(target, """
                SELECT created_by FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :article AND state = 'ACTIVE'
                """ + (lock ? " FOR UPDATE" : "")).mapValue(String.class).one();
    }

    @Override
    public Mono<MaintenanceView> maintenance(Authentication authentication, Target target) {
        return inArticleSnapshot(authentication, target, (principal, snapshot) ->
                maintenance(target, false).flatMap(plan -> maintenanceView(principal, snapshot, plan, false)));
    }

    @Override
    public Mono<Links> links(Authentication authentication, Target target) {
        return inArticleSnapshot(authentication, target, (principal, snapshot) ->
                links(principal, snapshot, target, false, "", LINKS_SCAN_PAGES, new ArrayList<>())
                        .flatMap(outgoing -> links(principal, snapshot, target, true, "", LINKS_SCAN_PAGES, new ArrayList<>())
                                .map(incoming -> new Links(outgoing, incoming))));
    }

    @Override
    public Mono<List<Template>> templates(Authentication authentication, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current -> {
            var principal = current.actor().principal();
            return transactions.readOnly(() -> identities.displayName(principal.subjectId())
                    .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.UNAUTHENTICATED, "article-template")))
                    .then(access.displaySnapshot(principal, scope))
                    .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "article-template")))
                    .flatMap(R2dbcArticleWritingSettingsCommands::requireWorkspaceRead)
                    .flatMap(snapshot -> templates(principal, snapshot, "", TEMPLATE_SCAN_PAGES, new ArrayList<>())));
        });
    }

    private Mono<List<Template>> templates(Principal principal, WorkspaceSnapshot snapshot, String after, int pagesLeft,
                                           List<Template> visible) {
        var scope = snapshot.workspace().scope();
        return range(scope, """
                        SELECT id, article_id, revision_no, name, active, version FROM arte_article_template
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND active = TRUE AND id > :after
                        ORDER BY id LIMIT :limit
                        """).bind("after", after).bind("limit", TEMPLATE_PAGE_SIZE).map((row, metadata) -> template(scope, row)).all().collectList()
                .flatMap(rows -> Flux.fromIterable(rows).concatMap(template -> mayRead(principal, template.source().target(), snapshot, false)
                                .filter(Boolean::booleanValue).map(allowed -> template), 1)
                        .take(TEMPLATE_PAGE_SIZE - visible.size()).collectList().flatMap(selected -> {
                            visible.addAll(selected);
                            if (visible.size() == TEMPLATE_PAGE_SIZE || rows.size() < TEMPLATE_PAGE_SIZE || pagesLeft == 1) {
                                return Mono.just(List.copyOf(visible));
                            }
                            return templates(principal, snapshot, rows.getLast().id(), pagesLeft - 1, visible);
                        }));
    }

    private static Template template(Scope scope, Row row) {
        var source = new Fixed(new Target(scope, row.get("article_id", String.class)), row.get("revision_no", Long.class), null);
        return new Template(row.get("id", String.class), source, row.get("name", String.class), row.get("active", Boolean.class),
                row.get("version", Long.class));
    }

    @Override
    public Mono<CommandReceipt<Changed>> registerTemplate(Authentication authentication, CommandMeta meta, CreateTemplate input) {
        String name = ArticleGovernanceService.normalizeTemplateName(input.name());
        var source = input.source();
        if (source.nodeId() != null) return Mono.error(new IllegalArgumentException("Template requires a full revision"));
        var target = source.target();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return articleAccess.requireActions(principal, target, List.of(ARTICLE_READ, ARTICLE_EDIT, ARTICLE_EXPORT))
                    .then(Mono.defer(() -> executeChange(principal, meta, target, "article:template:create", "article:template:created",
                            input, null, ignored -> reusableRevision(source).then(Mono.defer(() -> insertTemplate(source, name))))));
        }));
    }

    @Override
    public Mono<CommandReceipt<Changed>> disableTemplate(Authentication authentication, CommandMeta meta, DisableTemplate input) {
        ArticleContracts.resourceId(input.id());
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return readableTemplate(principal, input.scope(), input.id())
                    .flatMap(existing -> {
                        var target = existing.source().target();
                        return articleAccess.requireReadAndEdit(principal, target)
                                .then(Mono.defer(() -> executeChange(principal, meta, target, "article:template:disable",
                                        "article:template:disabled", input, input.id(), ignored -> disableTemplate(input, target))));
                    });
        }));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> useTemplate(Authentication authentication, CommandMeta meta, UseTemplate input) {
        ArticleContracts.resourceId(input.id());
        var scope = input.scope();
        String digest = DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(input)));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:template:use", meta.operationKey());
            return readableTemplate(principal, scope, input.id()).flatMap(selected -> articleAccess
                    .requireActions(principal, selected.source().target(), List.of(ARTICLE_READ, ARTICLE_EXPORT))
                    .then(articleAccess.requireWorkspaceAction(principal, scope, ARTICLE_CREATE))
                    .then(receipts.findCurrent(identity)).flatMap(saved -> replayTemplateCopy(principal, identity, saved, digest, scope, meta))
                    .switchIfEmpty(Mono.defer(() -> template(scope, input.id(), true)
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                            .filter(locked -> locked.active() && locked.version() == input.version() && locked.source().equals(selected.source()))
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                            .flatMap(locked -> copyTemplate(authentication, locked, input.title(), identity, digest, meta)))));
        }));
    }

    private Mono<CommandReceipt<SaveReceipt>> copyTemplate(Authentication authentication, Template template, String title,
                                                           CommandIdentity identity, String digest, CommandMeta meta) {
        var source = template.source();
        var scope = source.target().scope();
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        String chosenTitle = ArticleGovernanceService.templateCopyTitle(title, template.name());
        return reusableRevision(source).flatMap(reusable -> {
            var document = reusable.document();
            var copied = codec.copy(document);
            var creation = new ArticleContracts.Create(new CommandMeta(ContentDigests.key("template-create", operation), meta.traceId()),
                    scope, null, chosenTitle, new DocumentInput(document.schemaVersion(), copied.json()));
            return revisions.create(authentication, creation).flatMap(created -> {
                var value = created.value();
                var target = new Target(scope, value.articleId());
                return database.sql("""
                                INSERT INTO arte_article_copy_decision (article_id, template_id, source_id, revision_no, source_digest,
                                    decision, audience, approved_by, approved_at)
                                VALUES (:article, :template, :source, :revision, :digest, 'COPY_APPROVED', 'TARGET_ACL', :actor, :approved)
                                """).bind("article", target.articleId()).bind("template", template.id()).bind("source", source.target().articleId())
                        .bind("revision", source.revisionNo()).bind("digest", reusable.digest()).bind("actor", identity.actorSubjectId())
                        .bind("approved", PlatformTimes.businessNow(clock)).then()
                        .then(Mono.defer(() -> emitChange(target, identity, operation, "article:template:copied", accepted, value.articleVersion())))
                        .then(Mono.defer(() -> storeReceipt(identity, digest, operation, SAVE_RESULT_SCHEMA, value, value.articleVersion(), accepted, meta)));
            });
        });
    }

    private Mono<CommandReceipt<SaveReceipt>> replayTemplateCopy(Principal principal, CommandIdentity identity, StoredCommandReceipt saved,
                                                                 String digest, Scope scope, CommandMeta meta) {
        if (!saved.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = saved.receipt();
        if (!identity.equals(saved.identity()) || !SAVE_RESULT_SCHEMA.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof SaveReceipt value) || value.articleVersion() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return articleAccess.requireRead(principal, new Target(scope, value.articleId()))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                        receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<Template> readableTemplate(Principal principal, Scope scope, String id) {
        return template(scope, id, false).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(template -> articleAccess.requireRead(principal, template.source().target())
                        .onErrorMap(R2dbcArticleWritingSettingsCommands::visibilityFailure, ignored -> new ArticleFailure(NOT_FOUND))
                        .thenReturn(template));
    }

    private Mono<Template> template(Scope scope, String id, boolean lock) {
        return range(scope, """
                        SELECT id, article_id, revision_no, name, active, version FROM arte_article_template
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :id
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id).map((row, metadata) -> template(scope, row)).one();
    }

    private Mono<ReusableRevision> reusableRevision(Fixed source) {
        return article(source.target(), """
                        SELECT d.access_restriction_mode, r.document_schema, r.canonical_json, r.content_digest
                        FROM arte_article_document d JOIN arte_article_revision r
                          ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id AND r.article_id = d.id
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :workspace AND d.id = :article AND r.revision_no = :revision
                        FOR UPDATE
                        """).bind("revision", source.revisionNo()).map((row, metadata) -> {
                    String canonical = row.get("canonical_json", String.class);
                    if (!"UNRESTRICTED".equals(row.get("access_restriction_mode", String.class))
                            || !ArticleAttachmentService.locatedReferences(canonical).isEmpty()) throw new ArticleFailure(PROPAGATION_DENIED);
                    return new ReusableRevision(new DocumentInput(row.get("document_schema", String.class), canonical), row.get("content_digest", String.class));
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    /**
     * 已通过传播检查的固定来源正文和摘要。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 13:12 ✾
     */
    private record ReusableRevision(DocumentInput document, String digest) { }

    private Mono<Changed> insertTemplate(Fixed source, String name) {
        String id = ids.nextId();
        return article(source.target(), """
                INSERT INTO arte_article_template (id, tenant_id, workspace_id, article_id, revision_no, name, active, version, created_at)
                VALUES (:id, :tenant, :workspace, :article, :revision, :name, TRUE, 1, :now)
                """).bind("id", id).bind("revision", source.revisionNo()).bind("name", name).bind("now", PlatformTimes.businessNow(clock))
                .then().thenReturn(new Changed(id, 1));
    }

    private Mono<Changed> disableTemplate(DisableTemplate input, Target target) {
        return article(target, """
                        UPDATE arte_article_template SET active = FALSE, version = version + 1
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article
                          AND id = :id AND version = :version AND active = TRUE
                        """).bind("id", input.id()).bind("version", input.version()).fetch().rowsUpdated()
                .filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .thenReturn(new Changed(input.id(), Math.incrementExact(input.version())));
    }

    private <T> Mono<T> inArticleSnapshot(Authentication authentication, Target target,
                                          BiFunction<Principal, WorkspaceSnapshot, Mono<T>> read) {
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current -> {
            var principal = current.actor().principal();
            return transactions.readOnly(() -> identities.displayName(principal.subjectId())
                    .flatMap(ignored -> access.displaySnapshot(principal, target.scope()))
                    .filterWhen(snapshot -> mayRead(principal, target, snapshot, false))
                    .onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, ignored -> Mono.empty())
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                    .flatMap(snapshot -> read.apply(principal, snapshot)));
        });
    }

    @Override
    public Mono<List<String>> reviewers(Authentication authentication, Target target, long page) {
        return inArticleSnapshot(authentication, target, (principal, snapshot) -> {
            var pagination = new PageQuery(page, REVIEW_PAGE_SIZE);
            long offset = Math.multiplyExact(pagination.current() - 1, pagination.size());
            return range(target.scope(), """
                        SELECT subject_id FROM arte_platform_workspace_member
                        WHERE tenant_id = :tenant AND workspace_id = :workspace ORDER BY id LIMIT :limit OFFSET :offset
                        """).bind("limit", pagination.size()).bind("offset", offset).mapValue(String.class).all().collectList()
                    .flatMapMany(Flux::fromIterable).concatMap(subject -> eligibleReviewer(subject, target)
                            .filter(Boolean::booleanValue).map(allowed -> subject), 1).collectList().map(List::copyOf);
        });
    }

    @Override
    public Mono<List<ReviewView>> reviews(Authentication authentication, Target target) {
        return inArticleSnapshot(authentication, target, (principal, snapshot) -> currentRevision(target, false).flatMap(revision ->
                articleAccess.requireActionsInSnapshot(principal, target, snapshot, List.of(ARTICLE_EDIT)).thenReturn(true)
                        .onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, ignored -> Mono.just(false))
                        .flatMap(editable -> reviews(target, principal.subjectId(), revision, editable))));
    }

    private Mono<List<ReviewView>> reviews(Target target, String subject, long revision, boolean editable) {
        return article(target, """
                        SELECT id, revision_no, requester, reviewer, instruction, state, version, updated_at
                        FROM arte_article_review WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article
                        ORDER BY updated_at DESC, id LIMIT :limit
                        """).bind("limit", REVIEW_PAGE_SIZE).map((row, metadata) -> review(target, row))
                .all().collectList().flatMapMany(Flux::fromIterable).filter(review ->
                        editable || subject.equals(review.requester()) || subject.equals(review.reviewer()))
                .concatMap(review -> eligibleReviewer(review.reviewer(), target).flatMap(eligible ->
                        reviewNotes(review.id()).map(notes -> new ReviewView(review, review.fixed().revisionNo() == revision, eligible, notes))), 1)
                .collectList().map(List::copyOf);
    }

    private static Review review(Target target, Row row) {
        return new Review(row.get("id", String.class), new Fixed(target, row.get("revision_no", Long.class), null),
                row.get("requester", String.class), row.get("reviewer", String.class), row.get("instruction", String.class),
                ReviewState.valueOf(row.get("state", String.class)), row.get("version", Long.class), row.get("updated_at", Instant.class));
    }

    private Mono<List<ReviewNote>> reviewNotes(String review) {
        return database.sql("""
                        SELECT id, author, body, created_at FROM arte_article_review_note
                        WHERE review_id = :review ORDER BY created_at DESC, id LIMIT :limit
                        """).bind("review", review).bind("limit", REVIEW_PAGE_SIZE).map((row, metadata) ->
                        new ReviewNote(row.get("id", String.class), row.get("author", String.class), row.get("body", String.class),
                                row.get("created_at", Instant.class)))
                .all().collectList().map(List::copyOf);
    }

    private Mono<Boolean> eligibleReviewer(String subject, Target target) {
        return activeSubject(subject).flatMap(principal -> access.displaySnapshot(principal, target.scope())
                        .flatMap(snapshot -> articleAccess.requireActionsInSnapshot(principal, target, snapshot,
                                List.of(ARTICLE_READ, ARTICLE_COMMENT)).thenReturn(true)))
                .onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, ignored -> Mono.just(false)).defaultIfEmpty(false);
    }

    private Mono<Principal> activeSubject(String subject) {
        return identities.displayName(subject).map(ignored -> new Principal(subject, PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE));
    }

    @Override
    public Mono<CommandReceipt<Changed>> requestReview(Authentication authentication, CommandMeta meta, RequestReview input) {
        var fixed = input.fixed();
        var target = fixed.target();
        PlatformChecks.id(input.reviewer(), "reviewer");
        String instruction = ArticleGovernanceService.normalizeReviewInstruction(input.instruction());
        if (fixed.nodeId() != null) return Mono.error(new IllegalArgumentException("Invalid review request"));
        return transactions.required(() -> identities.requireCurrentActor(authentication, input.reviewer()).flatMap(pair -> {
            var principal = pair.current().actor().principal();
            if (principal.subjectId().equals(input.reviewer())) return Mono.error(new IllegalArgumentException("Invalid review request"));
            return articleAccess.requireReadAndEdit(principal, target)
                    .then(Mono.defer(() -> executeChange(principal, meta, target, "article:review:create", "article:review:requested",
                            input, null, operation -> fixedTitle(fixed).then(requireReviewer(pair, target))
                                    .then(Mono.defer(() -> createReview(principal, fixed, input.reviewer(), instruction, operation))))));
        }));
    }

    private Mono<Void> requireReviewer(R2dbcRbacIdentityService.PairedActor pair, Target target) {
        return Mono.justOrEmpty(pair.related()).filter(reviewer -> reviewer.status() == PrincipalStatusEnum.ACTIVE)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                .flatMap(reviewer -> articleAccess.requireActions(reviewer, target, List.of(ARTICLE_READ, ARTICLE_COMMENT))).then();
    }

    private Mono<Changed> createReview(Principal principal, Fixed fixed, String reviewer, String instruction, String operation) {
        var target = fixed.target();
        String id = ids.nextId();
        return article(target, """
                        INSERT INTO arte_article_review (id, tenant_id, workspace_id, article_id, revision_no,
                            requester, reviewer, instruction, state, version, updated_at)
                        VALUES (:id, :tenant, :workspace, :article, :revision, :requester, :reviewer, :instruction, 'REQUESTED', 1, :now)
                        """).bind("id", id).bind("revision", fixed.revisionNo()).bind("requester", principal.subjectId()).bind("reviewer", reviewer)
                .bind("instruction", instruction).bind("now", PlatformTimes.businessNow(clock)).then()
                .then(Mono.defer(() -> muted(target.scope(), reviewer).filter(muted -> !muted)
                        .flatMap(ignored -> notice(reviewer, target, NoticeKind.REVIEW_REQUEST, id, operation))))
                .thenReturn(new Changed(id, 1));
    }

    @Override
    public Mono<CommandReceipt<Changed>> updateReview(Authentication authentication, CommandMeta meta, UpdateReview input) {
        ArticleContracts.resourceId(input.id());
        var action = Objects.requireNonNull(input.action());
        String note = ArticleGovernanceService.normalizeReviewNote(input.note(), action);
        if (action == ReviewAction.REASSIGN) {
            PlatformChecks.id(input.reviewer(), "reviewer");
            return transactions.required(() -> identities.requireCurrentActor(authentication, input.reviewer()).flatMap(pair ->
                    updateReview(pair.current().actor().principal(), meta, input, note, true, requireReviewer(pair, input.target()))));
        }
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current ->
                updateReview(current.actor().principal(), meta, input, note, action == ReviewAction.CANCEL, Mono.empty())));
    }

    private Mono<CommandReceipt<Changed>> updateReview(Principal principal, CommandMeta meta, UpdateReview input, String note,
                                                       boolean managing, Mono<Void> reviewerPermission) {
        var target = input.target();
        return articleAccess.requireActions(principal, target, List.of(ARTICLE_READ, managing ? ARTICLE_EDIT : ARTICLE_COMMENT))
                .then(Mono.defer(() -> executeChange(principal, meta, target, "article:review:update", "article:review:changed",
                        input, input.id(), operation -> currentReview(target, input.id()).flatMap(previous ->
                                updateReview(principal, input, note, managing, previous, reviewerPermission, operation)))));
    }

    private Mono<Review> currentReview(Target target, String id) {
        return article(target, """
                        SELECT id, revision_no, requester, reviewer, instruction, state, version, updated_at
                        FROM arte_article_review WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND id = :id
                        FOR UPDATE
                        """).bind("id", id).map((row, metadata) -> review(target, row)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Changed> updateReview(Principal principal, UpdateReview input, String note, boolean managing, Review previous,
                                       Mono<Void> reviewerPermission, String operation) {
        String subject = principal.subjectId();
        var action = input.action();
        boolean comment = action == ReviewAction.COMMENT;
        if (!managing && !subject.equals(previous.reviewer()) && (!comment || !subject.equals(previous.requester()))) {
            return Mono.error(new ArticleFailure(ACCESS_DENIED));
        }
        if (previous.version() != input.version() || previous.state() == ReviewState.CANCELLED
                || !comment && previous.state() != ReviewState.REQUESTED && previous.state() != ReviewState.CHANGES_REQUESTED) {
            return Mono.error(new ArticleFailure(VERSION_CONFLICT));
        }
        boolean reassign = action == ReviewAction.REASSIGN;
        String reviewer = reassign ? input.reviewer() : previous.reviewer();
        if (reassign && previous.requester().equals(reviewer)) {
            return Mono.error(new IllegalArgumentException("Reviewer cannot be the requester"));
        }
        var state = switch (action) {
            case APPROVE -> ReviewState.APPROVED;
            case REQUEST_CHANGES -> ReviewState.CHANGES_REQUESTED;
            case CANCEL -> ReviewState.CANCELLED;
            case REASSIGN -> ReviewState.REQUESTED;
            case COMMENT -> previous.state();
        };
        var target = input.target();
        long version = Math.incrementExact(previous.version());
        var update = article(target, """
                        UPDATE arte_article_review SET reviewer = :reviewer, state = :state, version = :next, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article
                          AND id = :id AND version = :previous
                        """).bind("reviewer", reviewer).bind("state", state.name()).bind("next", version).bind("now", PlatformTimes.businessNow(clock))
                .bind("id", previous.id()).bind("previous", previous.version()).fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)));
        String recipient = reassign ? reviewer : subject.equals(previous.reviewer()) ? previous.requester() : previous.reviewer();
        var kind = reassign ? NoticeKind.REVIEW_REASSIGNED : NoticeKind.REVIEW_UPDATE;
        return reviewerPermission.then(update)
                .then(Mono.defer(() -> note.isEmpty() ? Mono.empty() : appendReviewNote(previous.id(), subject, note)))
                .then(Mono.defer(() -> reviewUpdateNotice(target, recipient, kind, previous.id(), operation, reassign)))
                .thenReturn(new Changed(previous.id(), version));
    }

    private Mono<Void> appendReviewNote(String review, String subject, String note) {
        return database.sql("""
                        INSERT INTO arte_article_review_note (id, review_id, author, body, created_at)
                        VALUES (:id, :review, :subject, :body, :now)
                        """).bind("id", ids.nextId()).bind("review", review).bind("subject", subject).bind("body", note)
                .bind("now", PlatformTimes.businessNow(clock)).then();
    }

    private Mono<Void> reviewUpdateNotice(Target target, String recipient, NoticeKind kind, String review, String operation, boolean reassign) {
        Mono<Boolean> visible = reassign ? Mono.just(true) : activeSubject(recipient).flatMap(principal ->
                access.displaySnapshot(principal, target.scope()).flatMap(snapshot -> mayRead(principal, target, snapshot, false)))
                .onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, denied -> Mono.just(false));
        return visible.filter(Boolean::booleanValue).flatMap(ignored -> muted(target.scope(), recipient))
                .filter(muted -> !muted).flatMap(ignored -> notice(recipient, target, kind, review, operation));
    }

    private Mono<List<LinkView>> links(Principal principal, WorkspaceSnapshot snapshot, Target target, boolean incoming,
                                       String after, int pagesLeft, List<LinkView> visible) {
        String column = incoming ? "source_id" : "article_id";
        return article(target, """
                        SELECT id, article_id, article_revision, article_node, source_id, source_revision, source_node, created_at
                        FROM arte_article_reference WHERE tenant_id = :tenant AND workspace_id = :workspace AND
                        """ + column + " = :article AND id > :after ORDER BY id LIMIT :limit")
                .bind("after", after).bind("limit", LINKS_PAGE_SIZE).map((row, metadata) -> link(target.scope(), row)).all().collectList()
                .flatMap(rows -> Flux.fromIterable(rows).concatMap(link -> visibleLink(principal, snapshot, link, incoming), 1)
                        .take(LINKS_PAGE_SIZE - visible.size()).collectList().flatMap(selected -> {
                            visible.addAll(selected);
                            if (visible.size() == LINKS_PAGE_SIZE || rows.size() < LINKS_PAGE_SIZE || pagesLeft == 1) {
                                return Mono.just(List.copyOf(visible));
                            }
                            return links(principal, snapshot, target, incoming, rows.getLast().id(), pagesLeft - 1, visible);
                        }));
    }

    private static Link link(Scope scope, Row row) {
        return new Link(row.get("id", String.class),
                new Fixed(new Target(scope, row.get("article_id", String.class)), row.get("article_revision", Long.class),
                        row.get("article_node", String.class)),
                new Fixed(new Target(scope, row.get("source_id", String.class)), row.get("source_revision", Long.class),
                        row.get("source_node", String.class)), row.get("created_at", Instant.class));
    }

    private Mono<LinkView> visibleLink(Principal principal, WorkspaceSnapshot snapshot, Link link, boolean incoming) {
        var other = incoming ? link.article() : link.source();
        return mayRead(principal, other.target(), snapshot, false).flatMap(readable -> {
            if (!readable) return incoming ? Mono.empty() : Mono.just(new LinkView(link.id(), link.article(), null, null, LinkState.UNAVAILABLE));
            return currentRevision(other.target(), false).flatMap(current -> {
                Mono<Boolean> anchor = other.nodeId() == null ? Mono.just(true) : article(other.target(), """
                        SELECT canonical_json FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND revision_no = :revision
                        """).bind("revision", current).mapValue(String.class).one()
                        .map(document -> ArticleAnchors.hasNode(document, other.nodeId())).defaultIfEmpty(false);
                return anchor.flatMap(valid -> fixedTitle(other).map(title -> new LinkView(link.id(), link.article(), link.source(), title,
                        !valid ? LinkState.ANCHOR_UNAVAILABLE : current == other.revisionNo() ? LinkState.CURRENT : LinkState.SOURCE_UPDATED)));
            }).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
        });
    }

    private Mono<String> fixedTitle(Fixed fixed) {
        return article(fixed.target(), """
                        SELECT metadata_snapshot, CASE WHEN :anchor THEN canonical_json ELSE NULL END AS anchored_document
                        FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND revision_no = :revision
                        """).bind("revision", fixed.revisionNo()).bind("anchor", fixed.nodeId() != null)
                .map((row, metadata) -> {
                    if (fixed.nodeId() != null && !ArticleAnchors.hasNode(row.get("anchored_document", String.class), fixed.nodeId())) {
                        throw new ArticleFailure(STALE_ANCHOR);
                    }
                    return ArticleJdbcStore.readRevisionMetadata(row.get("metadata_snapshot", String.class)).title();
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    @Override
    public Mono<CommandReceipt<Changed>> link(Authentication authentication, CommandMeta meta, CreateLink input) {
        var origin = input.article();
        var target = origin.target();
        var source = input.source();
        if (!target.scope().equals(source.target().scope()) || target.equals(source.target())) {
            return Mono.error(new IllegalArgumentException("Invalid link scope"));
        }
        return changeReference(authentication, meta, target, "article:reference:create", "article:reference:created", input,
                null, principal -> articleAccess.requireRead(principal, source.target()), () ->
                        currentRevision(target, true).filter(revision -> revision == origin.revisionNo())
                                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                                .then(fixedTitle(origin)).then(fixedTitle(source))
                                .then(Mono.defer(() -> insertLink(origin, source))));
    }

    @Override
    public Mono<CommandReceipt<Changed>> unlink(Authentication authentication, CommandMeta meta, Target target, String id) {
        ArticleContracts.resourceId(id);
        return changeReference(authentication, meta, target, "article:reference:delete", "article:reference:removed", List.of(target, id),
                id, principal -> Mono.empty(), () -> article(target, """
                        DELETE FROM arte_article_reference
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND id = :id
                        """).bind("id", id).fetch().rowsUpdated().filter(rows -> rows == 1)
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).thenReturn(new Changed(id, 2)));
    }

    private Mono<CommandReceipt<Changed>> changeReference(Authentication authentication, CommandMeta meta, Target target,
                                                           String type, String event, Object body, String resultId,
                                                           Function<Principal, Mono<Void>> checkSource, Supplier<Mono<Changed>> change) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return articleAccess.requireReadAndEdit(principal, target)
                    .then(Mono.defer(() -> checkSource.apply(principal)))
                    .then(Mono.defer(() -> executeChange(principal, meta, target, type, event, body, resultId, ignored -> change.get())));
        }));
    }

    private Mono<CommandReceipt<Changed>> executeChange(Principal principal, CommandMeta meta, Target target,
                                                         String type, String event, Object body, String resultId,
                                                         Function<String, Mono<Changed>> change) {
        var scope = target.scope();
        String digest = DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(body)));
        var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                type, meta.operationKey());
        return receipts.findCurrent(identity).flatMap(saved -> replay(saved, digest, resultId, meta))
                .switchIfEmpty(Mono.defer(() -> {
                    var accepted = PlatformTimes.businessNow(clock);
                    var operation = ids.nextId();
                    return change.apply(operation).flatMap(changed -> finishChange(target, identity, digest, meta, operation, event, accepted, changed));
                }));
    }

    private Mono<Changed> insertLink(Fixed origin, Fixed source) {
        String id = ids.nextId();
        var insert = article(origin.target(), """
                INSERT INTO arte_article_reference (id, tenant_id, workspace_id, article_id, article_revision, article_node, source_id,
                    source_revision, source_node, created_at)
                VALUES (:id, :tenant, :workspace, :article, :originRevision, :originNode, :source, :sourceRevision, :sourceNode, :now)
                """).bind("id", id).bind("originRevision", origin.revisionNo()).bind("source", source.target().articleId())
                .bind("sourceRevision", source.revisionNo()).bind("now", PlatformTimes.businessNow(clock));
        insert = origin.nodeId() == null ? insert.bindNull("originNode", String.class) : insert.bind("originNode", origin.nodeId());
        return (source.nodeId() == null ? insert.bindNull("sourceNode", String.class) : insert.bind("sourceNode", source.nodeId()))
                .then().thenReturn(new Changed(id, 1));
    }

    @Override
    public Mono<CommandReceipt<Changed>> maintain(Authentication authentication, CommandMeta meta, ChangeMaintenance input) {
        PlatformChecks.id(input.owner(), "owner");
        String applicability = ArticleGovernanceService.normalizeMaintenanceApplicability(input.applicability());
        String digest = DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(input)));
        var target = input.target();
        var scope = target.scope();
        return transactions.required(() -> identities.requireCurrentActor(authentication, input.owner()).flatMap(pair -> {
            var principal = pair.current().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:maintenance:save", meta.operationKey());
            return articleAccess.requireReadAndEdit(principal, target)
                    .then(receipts.findCurrent(identity)).flatMap(saved -> replay(saved, digest, target.articleId(), meta))
                    .switchIfEmpty(Mono.defer(() -> Mono.justOrEmpty(pair.related())
                            .filter(owner -> owner.status() == PrincipalStatusEnum.ACTIVE)
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                            .flatMap(owner -> articleAccess.requireRead(owner, target))
                            .then(maintenance(target, true).singleOptional())
                            .flatMap(previous -> applyMaintenance(input, previous.orElse(null), applicability, identity, digest, meta))));
        }));
    }

    private Mono<CommandReceipt<Changed>> applyMaintenance(ChangeMaintenance input, Maintenance previous, String applicability,
                                                           CommandIdentity identity, String digest, CommandMeta meta) {
        var target = input.target();
        long version = previous == null ? 0 : previous.version();
        if (input.version() != version) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
        var accepted = PlatformTimes.businessNow(clock);
        Mono<Void> verified = input.verifyRevision() == null ? Mono.empty()
                : currentRevision(target, true).filter(input.verifyRevision()::equals)
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
        Long verifiedRevision = input.verifyRevision() != null ? input.verifyRevision() : previous == null ? null : previous.verifiedRevision();
        Instant verifiedAt = input.verifyRevision() != null ? accepted : previous == null ? null : previous.verifiedAt();
        var plan = new Maintenance(target, input.owner(), applicability, verifiedRevision, verifiedAt, input.dueAt(),
                Math.incrementExact(version));
        String operation = ids.nextId();
        String event = "article:maintenance:changed";
        return verified.then(writeMaintenance(plan, version)).then(Mono.defer(() ->
                finishChange(target, identity, digest, meta, operation, event, accepted, new Changed(target.articleId(), plan.version()))));
    }

    private Mono<CommandReceipt<Changed>> finishChange(Target target, CommandIdentity identity, String digest, CommandMeta meta,
                                                       String operation, String event, Instant accepted, Changed changed) {
        return emitChange(target, identity, operation, event, accepted, changed.version())
                .then(Mono.defer(() -> storeReceipt(identity, digest, operation, changed, accepted, meta)));
    }

    private Mono<Void> emitChange(Target target, CommandIdentity identity, String operation, String event, Instant accepted, long version) {
        return range(target.scope(), """
                        INSERT INTO arte_platform_audit
                            (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                        VALUES (:id, :actor, :tenant, :workspace, :action, :operation, :resource, :sec, :nanos)
                        """).bind("id", ids.nextId()).bind("actor", identity.actorSubjectId()).bind("action", event)
                        .bind("operation", operation).bind("resource", target.articleId()).bind("sec", accepted.getEpochSecond())
                        .bind("nanos", accepted.getNano()).then()
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), event, 1, version, accepted,
                        Map.of("resourceId", target.articleId())))));
    }

    private Mono<Void> writeMaintenance(Maintenance plan, long previous) {
        var write = previous == 0 ? article(plan.target(), """
                INSERT INTO arte_article_maintenance (tenant_id, workspace_id, article_id, owner_id, applicability,
                    verified_revision, verified_at, due_at, version)
                VALUES (:tenant, :workspace, :article, :owner, :applicability, :revision, :verified, :due, :version)
                """) : article(plan.target(), """
                UPDATE arte_article_maintenance SET owner_id = :owner, applicability = :applicability, verified_revision = :revision,
                    verified_at = :verified, due_at = :due, version = :version
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND version = :previous
                """).bind("previous", previous);
        write = write.bind("owner", plan.owner()).bind("applicability", plan.applicability()).bind("version", plan.version());
        write = plan.verifiedRevision() == null ? write.bindNull("revision", Long.class) : write.bind("revision", plan.verifiedRevision());
        write = plan.verifiedAt() == null ? write.bindNull("verified", Instant.class) : write.bind("verified", plan.verifiedAt());
        return (plan.dueAt() == null ? write.bindNull("due", Instant.class) : write.bind("due", plan.dueAt())).fetch().rowsUpdated()
                .filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, failure -> new ArticleFailure(VERSION_CONFLICT)).then();
    }

    private Mono<WorkspaceSnapshot> readableWorkspace(Principal principal, Scope scope) {
        return access.currentSnapshot(principal, scope).flatMap(R2dbcArticleWritingSettingsCommands::requireWorkspaceRead);
    }

    private static Mono<WorkspaceSnapshot> requireWorkspaceRead(WorkspaceSnapshot snapshot) {
        var reason = DefaultRolePermissions.workspace(WORKSPACE_READ, snapshot);
        if (reason == AccessReasonEnum.ALLOWED) return Mono.just(snapshot);
        var code = reason == AccessReasonEnum.LIFECYCLE_DENIED
                ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
        return Mono.error(new PlatformException(code, "authorization-check"));
    }

    private Mono<Boolean> muted(Scope scope, String subject) {
        return read(scope, subject, Profile.class, EMPTY_PROFILE, true).map(profile -> profile.value().muted());
    }

    private Mono<List<NoticeView>> inbox(Principal principal, WorkspaceSnapshot snapshot) {
        var scope = snapshot.workspace().scope();
        var subject = principal.subjectId();
        return range(scope, """
                        SELECT id, article_id, kind, reference_id, created_at, read_at FROM arte_article_inbox
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND recipient = :subject
                        ORDER BY created_at DESC, id LIMIT 100
                        """).bind("subject", subject).map((row, metadata) -> new Notice(row.get("id", String.class), scope,
                        subject, row.get("article_id", String.class), NoticeKind.valueOf(row.get("kind", String.class)),
                        row.get("reference_id", String.class), row.get("created_at", Instant.class), row.get("read_at", Instant.class)))
                .all().collectList().flatMapMany(Flux::fromIterable).concatMap(notice -> {
                    var target = new Target(scope, notice.articleId());
                    return mayRead(principal, target, snapshot)
                            .filter(Boolean::booleanValue).flatMap(allowed -> canSeeNotice(principal, snapshot, target, notice))
                            .filter(Boolean::booleanValue)
                            .flatMap(ignored -> article(target, """
                                    SELECT title FROM arte_article_document
                                    WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :article
                                    """).mapValue(String.class).one())
                            .map(title -> new NoticeView(notice.id(), target, title, notice.kind(), notice.referenceId(), notice.createdAt(),
                                    notice.readAt()));
                }, 1).collectList().map(List::copyOf);
    }

    private Mono<Boolean> canSeeNotice(Principal principal, WorkspaceSnapshot snapshot, Target target, Notice notice) {
        return switch (notice.kind()) {
            case REVIEW_REQUEST, REVIEW_UPDATE, REVIEW_REASSIGNED -> {
                if (notice.referenceId() == null) yield Mono.just(false);
                yield article(target, """
                        SELECT requester, reviewer FROM arte_article_review
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article AND id = :review
                        """).bind("review", notice.referenceId()).map((row, metadata) -> principal.subjectId().equals(row.get("requester", String.class))
                                || principal.subjectId().equals(row.get("reviewer", String.class))).one()
                        .flatMap(participant -> participant ? Mono.just(true)
                                : articleAccess.requireReadAndEdit(principal, target, snapshot).thenReturn(true)
                                        .onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, ignored -> Mono.just(false)))
                        .defaultIfEmpty(false);
            }
            default -> Mono.just(true);
        };
    }

    private Mono<Void> refreshMaintenance(Principal principal, WorkspaceSnapshot snapshot, String after, int pagesLeft) {
        return range(snapshot.workspace().scope(), """
                        SELECT tenant_id, workspace_id, article_id, owner_id, applicability, verified_revision, verified_at, due_at, version
                        FROM arte_article_maintenance WHERE tenant_id = :tenant AND workspace_id = :workspace
                          AND owner_id = :owner AND article_id > :after ORDER BY article_id LIMIT :limit
                        """).bind("owner", principal.subjectId()).bind("after", after).bind("limit", MAINTENANCE_PAGE_SIZE)
                .map((row, metadata) -> maintenance(row)).all().collectList().flatMap(page ->
                        Flux.fromIterable(page).concatMap(plan -> mayRead(principal, plan.target(), snapshot)
                                .filter(Boolean::booleanValue).flatMap(allowed -> remind(principal, snapshot, plan)), 1).then(Mono.defer(() ->
                                pagesLeft > 1 && page.size() == MAINTENANCE_PAGE_SIZE
                                        ? refreshMaintenance(principal, snapshot, page.getLast().target().articleId(), pagesLeft - 1)
                                        : Mono.empty())));
    }

    @Scheduled(fixedDelay = 60000)
    public Mono<Void> processMaintenanceReminders() {
        return Mono.defer(() -> transactions.readOnly(() -> database.sql("""
                                SELECT tenant_id, workspace_id, article_id, owner_id, applicability, verified_revision, verified_at, due_at, version
                                FROM arte_article_maintenance WHERE article_id > :after AND (verified_at IS NOT NULL OR due_at <= :now)
                                ORDER BY article_id LIMIT :limit
                                """).bind("after", reminderCursor).bind("now", PlatformTimes.businessNow(clock))
                        .bind("limit", MAINTENANCE_PAGE_SIZE).map((row, metadata) -> maintenance(row)).all().collectList())
                .flatMapMany(page -> {
                    reminderCursor = page.isEmpty() ? "" : page.getLast().target().articleId();
                    return Flux.fromIterable(page);
                }).concatMap(plan -> transactions.required(() -> identities.requireCurrentExecutionActor(plan.owner()).flatMap(current -> {
                    var principal = current.actor().principal();
                    var scope = plan.target().scope();
                    return readableWorkspace(principal, scope).flatMap(snapshot -> mayRead(principal, plan.target(), snapshot)
                            .filter(Boolean::booleanValue).flatMap(allowed -> maintenance(plan.target(), true))
                            .filter(currentPlan -> currentPlan.owner().equals(principal.subjectId()))
                            .flatMap(currentPlan -> muted(scope, principal.subjectId()).flatMap(muted -> muted ? Mono.empty()
                                    : remind(principal, snapshot, currentPlan))));
                })).onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, ignored -> Mono.empty())
                        .onErrorResume(AccessDeniedException.class, ignored -> Mono.empty())
                        .onErrorResume(failure -> {
                            LOG.warn("Article maintenance reminder could not be processed", failure);
                            return Mono.empty();
                        }), 1).then());
    }

    private Mono<Maintenance> maintenance(Target target, boolean lock) {
        return article(target, """
                SELECT tenant_id, workspace_id, article_id, owner_id, applicability, verified_revision, verified_at, due_at, version
                FROM arte_article_maintenance WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article
                """ + (lock ? " FOR UPDATE" : "")).map((row, metadata) -> maintenance(row)).one();
    }

    private static Maintenance maintenance(Row row) {
        var scope = new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
        return new Maintenance(new Target(scope, row.get("article_id", String.class)), row.get("owner_id", String.class),
                row.get("applicability", String.class), row.get("verified_revision", Long.class), row.get("verified_at", Instant.class),
                row.get("due_at", Instant.class), row.get("version", Long.class));
    }

    private Mono<Void> remind(Principal principal, WorkspaceSnapshot snapshot, Maintenance plan) {
        return maintenanceView(principal, snapshot, plan, true).flatMap(view -> {
            var target = plan.target();
            var subject = principal.subjectId();
            Mono<Void> due = view.state() == MaintenanceState.EXPIRED
                    ? notice(subject, target, NoticeKind.MAINTENANCE_DUE, plan.dueAt()) : Mono.empty();
            return view.state() == MaintenanceState.NEEDS_UPDATE || view.sourceChanged()
                    ? due.then(notice(subject, target, NoticeKind.SOURCE_CHANGED, plan.verifiedAt())) : due;
        });
    }

    private Mono<MaintenanceView> maintenanceView(Principal principal, WorkspaceSnapshot snapshot, Maintenance plan, boolean lock) {
        return currentRevision(plan.target(), lock).flatMap(revision -> {
            Mono<Boolean> changed = plan.verifiedAt() == null ? Mono.just(false)
                    : sourceChanged(principal, snapshot, plan, "", INBOX_REFRESH_PAGES, lock);
            return changed.map(sourceChanged -> {
                boolean expired = plan.dueAt() != null && !PlatformTimes.businessNow(clock).isBefore(plan.dueAt());
                var state = expired ? MaintenanceState.EXPIRED : plan.verifiedRevision() == null ? MaintenanceState.UNVERIFIED
                        : !plan.verifiedRevision().equals(revision) || sourceChanged ? MaintenanceState.NEEDS_UPDATE : MaintenanceState.VERIFIED;
                return new MaintenanceView(plan, state, sourceChanged);
            });
        });
    }

    private Mono<Long> currentRevision(Target target, boolean lock) {
        return article(target, """
                SELECT current_revision FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :article
                """ + (lock ? " FOR UPDATE" : "")).mapValue(Long.class).one();
    }

    private Mono<Boolean> sourceChanged(Principal principal, WorkspaceSnapshot snapshot, Maintenance plan, String after, int pagesLeft, boolean lock) {
        var target = plan.target();
        return article(target, """
                        SELECT ref.id, ref.source_id, ref.source_revision, doc.current_revision, doc.updated_at
                        FROM arte_article_reference ref LEFT JOIN arte_article_document doc ON doc.tenant_id = ref.tenant_id
                          AND doc.workspace_id = ref.workspace_id AND doc.id = ref.source_id
                        WHERE ref.tenant_id = :tenant AND ref.workspace_id = :workspace AND ref.article_id = :article AND ref.id > :after
                        ORDER BY ref.id LIMIT :limit
                        """).bind("after", after).bind("limit", MAINTENANCE_PAGE_SIZE).map((row, metadata) -> {
                    var source = new Target(target.scope(), row.get("source_id", String.class));
                    var updated = row.get("updated_at", Instant.class);
                    boolean changed = updated != null && updated.isAfter(plan.verifiedAt())
                            && !row.get("source_revision", Long.class).equals(row.get("current_revision", Long.class));
                    return new ReferenceVersion(row.get("id", String.class), source, changed);
                }).all().collectList().flatMap(page -> Flux.fromIterable(page).concatMap(reference ->
                                mayRead(principal, reference.source(), snapshot, lock).map(readable -> !readable || reference.changed()), 1)
                        .any(Boolean::booleanValue).flatMap(changed -> !changed && pagesLeft > 1 && page.size() == MAINTENANCE_PAGE_SIZE
                                ? sourceChanged(principal, snapshot, plan, page.getLast().id(), pagesLeft - 1, lock) : Mono.just(changed)));
    }

    /**
     * 维护计划所引用的固定来源与当前修订比较结果。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 12:46 ✾
     */
    private record ReferenceVersion(String id, Target source, boolean changed) { }

    private Mono<Boolean> mayRead(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return mayRead(principal, target, snapshot, true);
    }

    private Mono<Boolean> mayRead(Principal principal, Target target, WorkspaceSnapshot snapshot, boolean lock) {
        return (lock ? articleAccess.requireRead(principal, target, snapshot) : articleAccess.requireReadInSnapshot(principal, target, snapshot))
                .thenReturn(true)
                .onErrorResume(R2dbcArticleWritingSettingsCommands::visibilityFailure, ignored -> Mono.just(false));
    }

    private static boolean visibilityFailure(Throwable error) {
        return error instanceof PlatformException failure && failure.getCode() != PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
    }

    private Mono<Void> notice(String subject, Target target, NoticeKind kind, Instant fact) {
        return notice(subject, target, kind, null, fact.toString());
    }

    private Mono<Void> notice(String subject, Target target, NoticeKind kind, String reference, String fact) {
        var scope = target.scope();
        String id = ContentDigests.key(scope.tenantId(), scope.workspaceId(), target.articleId(), subject, kind.name(), fact);
        var insert = article(target, """
                INSERT INTO arte_article_inbox (id, tenant_id, workspace_id, article_id, recipient, kind, reference_id, created_at)
                VALUES (:id, :tenant, :workspace, :article, :recipient, :kind, :reference, :created)
                ON DUPLICATE KEY UPDATE id = id
                """).bind("id", id).bind("recipient", subject).bind("kind", kind.name()).bind("created", PlatformTimes.businessNow(clock));
        return (reference == null ? insert.bindNull("reference", String.class) : insert.bind("reference", reference)).then();
    }

    private DatabaseClient.GenericExecuteSpec article(Target target, String sql) {
        return range(target.scope(), sql).bind("article", target.articleId());
    }

    private DatabaseClient.GenericExecuteSpec range(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    @Override
    public Mono<WritingSettings> settings(Authentication authentication, Scope scope) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return access.currentSnapshot(principal, scope).flatMap(snapshot -> {
                boolean canManageTerms = DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED;
                return read(scope, principal.subjectId(), Profile.class, EMPTY_PROFILE)
                        .flatMap(personal -> read(scope, null, WorkspaceTerms.class, EMPTY_TERMS)
                                .map(terms -> new WritingSettings(personal.version(), personal.value(),
                                        terms.version(), terms.value(), canManageTerms)));
            });
        }));
    }

    private <T> Mono<Versioned<T>> read(Scope scope, String subject, Class<T> type, T defaultValue) {
        return read(scope, subject, type, defaultValue, false);
    }

    private <T> Mono<Versioned<T>> read(Scope scope, String subject, Class<T> type, T defaultValue, boolean lock) {
        return database.sql("SELECT version, profile_json FROM arte_article_writing_profile WHERE id = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", ArticleGovernanceStore.profileId(scope, subject))
                .map((row, metadata) -> new Versioned<>(row.get("version", Long.class),
                        ArticleGovernanceStore.readProfile(row.get("profile_json", String.class), type)))
                .one().defaultIfEmpty(new Versioned<>(0, defaultValue));
    }

    @Override
    public Mono<CommandReceipt<Changed>> saveProfile(Authentication authentication, ChangeProfile input, CommandMeta meta) {
        return save(authentication, input.scope(), input.version(), ArticleGovernanceService.normalizeProfile(input.profile()), false, meta);
    }

    @Override
    public Mono<CommandReceipt<Changed>> saveTerms(Authentication authentication, ChangeTerms input, CommandMeta meta) {
        return save(authentication, input.scope(), input.version(), ArticleGovernanceService.normalizeTerms(input.terms()), true, meta);
    }

    private Mono<CommandReceipt<Changed>> save(Authentication authentication, Scope scope, long expected, Object value, boolean terms, CommandMeta meta) {
        var actor = identities.requireCurrentActor(authentication);
        String digest = DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(List.of(expected, value))));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return access.currentSnapshot(principal, scope).flatMap(snapshot -> {
                var permission = DefaultRolePermissions.workspace(terms ? WORKSPACE_POLICY_WRITE : WORKSPACE_READ, snapshot);
                if (permission != AccessReasonEnum.ALLOWED) {
                    var code = permission == AccessReasonEnum.LIFECYCLE_DENIED
                            ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
                    return Mono.error(new PlatformException(code, "authorization-check"));
                }
                String type = terms ? "article:terms:save" : "article:profile:save";
                String resultId = terms ? "workspace" : "personal";
                var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()), type, meta.operationKey());
                String settingsId = ArticleGovernanceStore.profileId(scope, terms ? null : principal.subjectId());
                return receipts.findCurrent(identity).flatMap(saved -> replay(saved, digest, resultId, meta))
                        .switchIfEmpty(Mono.defer(() -> apply(scope, settingsId, expected, value, resultId, identity, digest, meta)));
            });
        }));
    }

    private Mono<CommandReceipt<Changed>> replay(StoredCommandReceipt saved, String digest, String resultId, CommandMeta meta) {
        if (!saved.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = saved.receipt();
        if (!CHANGE_SCHEMA.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Changed changed) || (resultId != null && !changed.id().equals(resultId))
                || changed.version() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                changed, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<Changed>> apply(Scope scope, String settingsId, long expected, Object value, String resultId,
                                                CommandIdentity identity, String digest, CommandMeta meta) {
        return database.sql("SELECT version, profile_json FROM arte_article_writing_profile WHERE id = :id FOR UPDATE")
                .bind("id", settingsId).map((row, metadata) -> {
                    ArticleGovernanceStore.readProfile(row.get("profile_json", String.class), value.getClass());
                    return row.get("version", Long.class);
                }).one().defaultIfEmpty(0L).flatMap(version -> {
                    if (version != expected) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    long nextVersion = Math.incrementExact(version);
                    var accepted = PlatformTimes.businessNow(clock);
                    String operation = ids.nextId();
                    return write(scope, settingsId, version, json.write(value)).then(Mono.defer(() ->
                            storeReceipt(identity, digest, operation, new Changed(resultId, nextVersion), accepted, meta)));
                });
    }

    private Mono<CommandReceipt<Changed>> storeReceipt(CommandIdentity identity, String digest, String operation, Changed changed,
                                                       Instant accepted, CommandMeta meta) {
        return storeReceipt(identity, digest, operation, CHANGE_SCHEMA, changed, changed.version(), accepted, meta);
    }

    private <T> Mono<CommandReceipt<T>> storeReceipt(CommandIdentity identity, String digest, String operation, String schema, T value,
                                                     long version, Instant accepted, CommandMeta meta) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                value, version, accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, receipt, 0))
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                .thenReturn(receipt);
    }

    private Mono<Void> write(Scope scope, String id, long previous, String payload) {
        var statement = previous == 0
                ? database.sql("""
                        INSERT INTO arte_article_writing_profile (id, tenant_id, workspace_id, version, profile_json)
                        VALUES (:id, :tenant, :workspace, 1, :payload)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                : database.sql("""
                        UPDATE arte_article_writing_profile SET version = version + 1, profile_json = :payload
                        WHERE id = :id AND version = :previous
                        """).bind("previous", previous);
        return statement.bind("id", id).bind("payload", payload).fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, failure -> new ArticleFailure(VERSION_CONFLICT)).then();
    }
}
