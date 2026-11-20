package com.arte.app.platform.article;

import com.arte.ainew.serialization.CanonicalJson;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleGovernance.AccessApplication;
import com.arte.article.contract.ArticleGovernance.ChangeProfile;
import com.arte.article.contract.ArticleGovernance.ChangeTerms;
import com.arte.article.contract.ArticleGovernance.Changed;
import com.arte.article.contract.ArticleGovernance.MarkRead;
import com.arte.article.contract.ArticleGovernance.Maintenance;
import com.arte.article.contract.ArticleGovernance.Notice;
import com.arte.article.contract.ArticleGovernance.NoticeKind;
import com.arte.article.contract.ArticleGovernance.NoticeView;
import com.arte.article.contract.ArticleGovernance.Profile;
import com.arte.article.contract.ArticleGovernance.WorkspaceTerms;
import com.arte.article.contract.ArticleGovernance.WritingSettings;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleGovernanceStore.Versioned;
import com.arte.article.spi.ArticleWritingSettingsCommands;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import io.r2dbc.spi.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.List;

import static com.arte.article.application.ArticleGovernanceService.EMPTY_PROFILE;
import static com.arte.article.application.ArticleGovernanceService.EMPTY_TERMS;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.contract.ArticleGovernance.CHANGE_SCHEMA;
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
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcArticleWriteAccess articleAccess;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private String reminderCursor = "";

    public R2dbcArticleWritingSettingsCommands(DatabaseClient database, PublicTransactionRunner transactions,
                                               R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                               PlatformJson json, PlatformIdGenerator ids, Clock clock) {
        this(database, transactions, identities, receipts, json, ids, clock, false);
    }

    @Autowired
    public R2dbcArticleWritingSettingsCommands(DatabaseClient database, PublicTransactionRunner transactions,
                                               R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                               PlatformJson json, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock,
                                               @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.json = json;
        this.ids = ids;
        this.clock = clock;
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

    private Mono<WorkspaceSnapshot> readableWorkspace(Principal principal, Scope scope) {
        return access.currentSnapshot(principal, scope).flatMap(snapshot -> {
            var reason = DefaultRolePermissions.workspace(WORKSPACE_READ, snapshot);
            if (reason == AccessReasonEnum.ALLOWED) return Mono.just(snapshot);
            var code = reason == AccessReasonEnum.LIFECYCLE_DENIED
                    ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
            return Mono.error(new PlatformException(code, "authorization-check"));
        });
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
                            .filter(Boolean::booleanValue).flatMap(allowed -> currentMaintenance(plan.target()))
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

    private Mono<Maintenance> currentMaintenance(Target target) {
        return article(target, """
                SELECT tenant_id, workspace_id, article_id, owner_id, applicability, verified_revision, verified_at, due_at, version
                FROM arte_article_maintenance WHERE tenant_id = :tenant AND workspace_id = :workspace AND article_id = :article FOR UPDATE
                """).map((row, metadata) -> maintenance(row)).one();
    }

    private static Maintenance maintenance(Row row) {
        var scope = new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
        return new Maintenance(new Target(scope, row.get("article_id", String.class)), row.get("owner_id", String.class),
                row.get("applicability", String.class), row.get("verified_revision", Long.class), row.get("verified_at", Instant.class),
                row.get("due_at", Instant.class), row.get("version", Long.class));
    }

    private Mono<Void> remind(Principal principal, WorkspaceSnapshot snapshot, Maintenance plan) {
        var target = plan.target();
        return article(target, """
                        SELECT current_revision FROM arte_article_document
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND id = :article
                        """).mapValue(Long.class).one()
                .flatMap(revision -> {
                    boolean expired = plan.dueAt() != null && !PlatformTimes.businessNow(clock).isBefore(plan.dueAt());
                    Mono<Boolean> sourceChanged = plan.verifiedAt() == null ? Mono.just(false)
                            : sourceChanged(principal, snapshot, plan, "", INBOX_REFRESH_PAGES);
                    return sourceChanged.flatMap(changed -> {
                        Mono<Void> due = expired ? notice(principal.subjectId(), target, NoticeKind.MAINTENANCE_DUE, plan.dueAt()) : Mono.empty();
                        boolean outdated = !expired && plan.verifiedRevision() != null && !plan.verifiedRevision().equals(revision);
                        return outdated || changed
                                ? due.then(notice(principal.subjectId(), target, NoticeKind.SOURCE_CHANGED, plan.verifiedAt()))
                                : due;
                    });
                });
    }

    private Mono<Boolean> sourceChanged(Principal principal, WorkspaceSnapshot snapshot, Maintenance plan, String after, int pagesLeft) {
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
                                mayRead(principal, reference.source(), snapshot).map(readable -> !readable || reference.changed()), 1)
                        .any(Boolean::booleanValue).flatMap(changed -> !changed && pagesLeft > 1 && page.size() == MAINTENANCE_PAGE_SIZE
                                ? sourceChanged(principal, snapshot, plan, page.getLast().id(), pagesLeft - 1) : Mono.just(changed)));
    }

    /**
     * 维护计划所引用的固定来源与当前修订比较结果。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 12:46 ✾
     */
    private record ReferenceVersion(String id, Target source, boolean changed) { }

    private Mono<Boolean> mayRead(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return articleAccess.requireRead(principal, target, snapshot).thenReturn(true)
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
                || !(receipt.value() instanceof Changed changed) || !changed.id().equals(resultId) || changed.version() != receipt.resultVersion()) {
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
                    return write(scope, settingsId, version, json.write(value)).then(Mono.defer(() -> {
                        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                                new Changed(resultId, nextVersion), nextVersion, accepted, PlatformTimes.notBefore(clock, accepted));
                        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, CHANGE_SCHEMA, receipt, 0))
                                .filter(Boolean::booleanValue)
                                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                                .thenReturn(receipt);
                    }));
                });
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
