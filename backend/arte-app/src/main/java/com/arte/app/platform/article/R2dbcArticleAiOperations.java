package com.arte.app.platform.article;

import com.arte.ai.api.entry.ChatResultEvidenceService;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.automation.Automation;
import com.arte.ai.pojo.conversation.ConversationList;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleAiService.*;
import com.arte.article.application.ArticleAutomationDrafts;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.contract.ArticleAi.*;
import com.arte.article.contract.ArticleChatDirectory;
import com.arte.article.contract.ArticleChatProposal;
import com.arte.article.contract.ArticleContracts.*;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAiStore;
import com.arte.article.infrastructure.ArticleAiStore.Plan;
import com.arte.article.infrastructure.ArticleAiStore.Row;
import com.arte.article.infrastructure.ArticleAiStore.TemplateSource;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuples;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleAiAdoptionService.*;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 使用当前文章权限登记、恢复及关联文章 AI 操作。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 03:48 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.ai.enabled"}, havingValue = "true")
public final class R2dbcArticleAiOperations implements ReactiveOperations, ReactiveAdoptions, ArticleAutomationDrafts.ReactiveWrite {
    private static final int COLLECTION_MEMBER_PAGE_SIZE = 100;
    private static final int COLLECTION_REFERENCE_LIMIT = 8;
    private static final String SELECT = """
            SELECT operation_key, request_digest, plan_json, invocation_id, accepted_at FROM arte_article_ai_operation
            WHERE tenant_id = :tenant AND workspace_id = :space AND subject_id = :subject
            """;

    private final DatabaseClient database;
    private final R2dbcArticleAiPreparationStore preparations;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcArticleWriteAccess access;
    private final R2dbcArticleSourceAuthorization sources;
    private final R2dbcArticleRevisionCommands revisions;
    private final R2dbcCommandReceiptStore receipts;
    private final PlatformIdGenerator ids;
    private final R2dbcArticleChatDirectory directory;
    private final ObjectProvider<R2dbcArticleWritingSettingsCommands> writingSettings;
    private final boolean organizationEnabled;
    private final Clock clock;

    @Autowired
    public R2dbcArticleAiOperations(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                    PlatformJson json, R2dbcArticleSourceAuthorization sources, R2dbcArticleRevisionCommands revisions,
                                    R2dbcCommandReceiptStore receipts, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock,
                                    ObjectProvider<R2dbcArticleWritingSettingsCommands> writingSettings) {
        this(database, transactions, identities, json, sources, revisions, receipts, ids, clock, true, writingSettings);
    }

    public R2dbcArticleAiOperations(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                    PlatformJson json, R2dbcArticleSourceAuthorization sources, R2dbcArticleRevisionCommands revisions,
                                    R2dbcCommandReceiptStore receipts, PlatformIdGenerator ids,
                                    Clock clock,
                                    boolean organizationEnabled,
                                    ObjectProvider<R2dbcArticleWritingSettingsCommands> writingSettings) {
        this.database = database;
        this.preparations = new R2dbcArticleAiPreparationStore(database);
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.access = new R2dbcArticleWriteAccess(database, workspaces, json, clock, organizationEnabled);
        this.sources = sources;
        this.revisions = revisions;
        this.receipts = receipts;
        this.ids = ids;
        this.directory = new R2dbcArticleChatDirectory(database);
        this.writingSettings = writingSettings;
        this.organizationEnabled = organizationEnabled;
        this.clock = clock;
    }

    @Override
    public Mono<Row> find(TrustedActor actor, Target target, String key) {
        return read(actor, target, () -> operation(actor.principal().subjectId(), target.scope(), key, false));
    }

    @Override
    public Mono<Row> invocation(TrustedActor actor, Target target, String invocation) {
        return read(actor, target, () -> rows(scoped(actor.principal().subjectId(), target.scope(), SELECT + """
                AND article_id = :article AND invocation_id = :invocation
                """).bind("article", target.articleId()).bind("invocation", invocation)).next());
    }

    @Override
    public Mono<List<Row>> recent(TrustedActor actor, Target target) {
        return read(actor, target, () -> rows(scoped(actor.principal().subjectId(), target.scope(), SELECT + """
                AND article_id = :article ORDER BY created_at DESC, id DESC LIMIT 40
                """).bind("article", target.articleId())).collectList());
    }

    @Override
    public Mono<Row> registerPrepared(TrustedActor actor, Submit request, String key, String digest) {
        return registerPreparedForDispatch(actor, request, key, digest).map(PreparedRegistration::row);
    }

    @Override
    public Mono<PreparedRegistration> registerPreparedForDispatch(TrustedActor actor, Submit request, String key, String digest) {
        Target target = request.target();
        String subject = actor.principal().subjectId();
        return register(actor, target, key, digest, request.task().insertsAtCursor(), () -> preparations.prepared(ArticleAiStore.preparationKey(subject, target, request.prepareId()))
                .publishOn(Schedulers.boundedElastic()).map(ArticleAiStore::decodePlan)
                .filter(plan -> plan.prepared() != null && plan.prepared().expiresAt().isAfter(clock.instant()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(AI_OPERATION_EXPIRED)))
                .flatMap(plan -> {
                    requireDigest(CanonicalJson.digest(plan.request()), digest);
                    return sources.requireCurrentBase(target.scope(), plan.target(), request.selection().base(), subject).thenReturn(plan);
                }));
    }

    @Override
    public Mono<Row> register(TrustedActor actor, String key, String digest, Plan plan) {
        return register(actor, plan.request().target(), key, digest, false, () -> Mono.just(plan))
                .map(PreparedRegistration::row);
    }

    private Mono<PreparedRegistration> register(TrustedActor actor, Target target, String key, String digest,
                                                 boolean edit, Supplier<Mono<Plan>> preparation) {
        return write(actor, principal -> {
            String subject = principal.subjectId();
            var actions = edit ? List.of(ARTICLE_READ, ARTICLE_EDIT) : List.of(ARTICLE_READ);
            return access.requireActions(principal, target, actions)
                    .then(operation(subject, target.scope(), key, true).map(row -> {
                        requireDigest(row.digest(), digest);
                        return new PreparedRegistration(row, false);
                    }))
                    .switchIfEmpty(Mono.defer(preparation).flatMap(plan -> insert(subject, key, digest, plan))
                            .map(row -> new PreparedRegistration(row, true)));
        });
    }

    @Override
    public Mono<Operation> associate(TrustedActor actor, Row row, AcceptedExecution accepted) {
        Target target = row.plan().request().target();
        return write(actor, principal -> access.requireRead(principal, target)
                .then(operation(principal.subjectId(), target.scope(), row.key(), true))
                .filter(stored -> stored.digest().equals(row.digest()) && stored.plan().request().target().equals(target))
                .switchIfEmpty(Mono.error(R2dbcArticleAiOperations::acceptanceMismatch))
                .flatMap(stored -> {
                    if (stored.invocationId() != null) {
                        if (!stored.invocationId().equals(accepted.executionId())) return Mono.error(acceptanceMismatch());
                        return Mono.just(stored.view());
                    }
                    return scoped(principal.subjectId(), target.scope(), """
                            UPDATE arte_article_ai_operation SET invocation_id = :invocation, accepted_at = :accepted
                            WHERE tenant_id = :tenant AND workspace_id = :space AND subject_id = :subject
                              AND id = :id AND article_id = :article AND invocation_id IS NULL
                            """).bind("id", ArticleAiStore.scopedId(principal.subjectId(), target.scope(), row.key()))
                            .bind("article", target.articleId()).bind("invocation", accepted.executionId()).bind("accepted", accepted.acceptedAt())
                            .fetch().rowsUpdated().filter(updated -> updated == 1)
                            .switchIfEmpty(Mono.error(R2dbcArticleAiOperations::acceptanceMismatch))
                            .thenReturn(new Row(stored.key(), stored.digest(), stored.plan(), accepted.executionId(), accepted.acceptedAt()).view());
                }));
    }

    @Override
    public boolean supportsLinkedAcceptance() {
        return true;
    }

    @Override
    public Mono<Void> associateInAdmission(TrustedActor actor, Row row, AcceptedExecution accepted) {
        var target = row.plan().request().target();
        String subject = actor.principal().subjectId();
        // 调用方已在同一事务核验模型、来源和固定目标，关联只允许更新匹配的登记记录。
        return transactions.requireWritable().then(scoped(subject, target.scope(), """
                UPDATE arte_article_ai_operation SET invocation_id = :invocation, accepted_at = :accepted
                WHERE tenant_id = :tenant AND workspace_id = :space AND subject_id = :subject
                  AND id = :id AND article_id = :article AND request_digest = :digest AND invocation_id IS NULL
                """).bind("id", ArticleAiStore.scopedId(subject, target.scope(), row.key()))
                .bind("article", target.articleId()).bind("digest", row.digest())
                .bind("invocation", accepted.executionId()).bind("accepted", accepted.acceptedAt())
                .fetch().rowsUpdated().flatMap(updated -> {
                    if (updated == 1) return Mono.empty();
                    return operation(subject, target.scope(), row.key(), true)
                            .filter(stored -> stored.digest().equals(row.digest()) && stored.plan().request().target().equals(target)
                                    && accepted.executionId().equals(stored.invocationId()))
                            .switchIfEmpty(Mono.error(R2dbcArticleAiOperations::acceptanceMismatch)).then();
                }));
    }

    @Override
    public Mono<Void> savePreparation(TrustedActor actor, Plan plan, boolean requireEdit) {
        Target target = plan.request().target();
        var prepared = plan.prepared();
        return write(actor, principal -> {
            String subject = principal.subjectId();
            var actions = requireEdit ? List.of(ARTICLE_READ, ARTICLE_EDIT) : List.of(ARTICLE_READ);
            return access.requireActions(principal, target, actions)
                    .then(Mono.defer(() -> sources.requireCurrentBase(target.scope(), plan.target(), plan.request().selection().base(), subject)))
                    .then(Mono.defer(() -> insertPreparation(ArticleAiStore.preparationKey(subject, target, prepared.prepareId()),
                            prepared.expiresAt(), () -> ArticleAiStore.encodePlan(plan))));
        });
    }

    @Override
    public Mono<TemplateSource> saveTemplateSource(String sourceId, TemplateSource source, ExecutionContext context) {
        return transactions.required(() -> {
            var target = source.target();
            var scope = target.scope();
            if (!scope.tenantId().equals(context.authorization().tenantId()) || !scope.workspaceId().equals(context.authorization().workspaceId())
                    || !target.articleId().equals(source.selected().resourceId())) {
                return Mono.error(new ArticleFailure(ACCESS_DENIED));
            }
            return sources.requireInReactiveTransaction(source.fixedReferences(), Purpose.PREPARE, context)
                    .then(database.sql("""
                            SELECT metadata_snapshot FROM arte_article_revision
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                            """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("article", target.articleId())
                            .bind("revision", source.selection().base().revisionNo()).mapValue(String.class).one())
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                    .publishOn(Schedulers.boundedElastic()).map(metadata -> source.withTitle(ArticleDocumentCodec.readRevisionMetadata(metadata).title()))
                    .flatMap(fixed -> insertPreparation(ArticleAiStore.templateSourceKey(context.authorization().principal().subjectId(), sourceId),
                            fixed.expiresAt(), () -> ArticleAiStore.encodeTemplateSource(fixed)).thenReturn(fixed));
        });
    }

    @Override
    public Mono<TemplateSource> templateSource(TrustedActor actor, String sourceId) {
        return transactions.readOnly(() -> snapshotPrincipal(actor).then(Mono.defer(() -> preparations.current(ArticleAiStore.templateSourceKey(actor.principal().subjectId(), sourceId),
                        clock.instant().toEpochMilli())))
                .publishOn(Schedulers.boundedElastic()).map(ArticleAiStore::decodeTemplateSource));
    }

    @Override
    public Mono<Void> requireRead(TrustedActor actor, Target target) {
        return read(actor, target, Mono::empty);
    }

    @Override
    public Mono<Void> requirePreparationBase(TrustedActor actor, Plan plan) {
        var request = plan.request();
        var target = request.target();
        return read(actor, target, (principal, snapshot) -> sources.selectionBase(target, request.selection().base(), principal.subjectId(), false)
                .publishOn(Schedulers.boundedElastic())
                .filter(canonical -> plan.target() != null && ContentDigests.sha256(canonical).equals(plan.target().contentDigest()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(STALE_ANCHOR))).then());
    }

    @Override
    public Mono<StoredCommandReceipt> adoptionReceipt(TrustedActor actor, Target target, String command, String key) {
        var identity = new CommandIdentity(actor.principal().subjectId(), new CommandScope(target.scope().tenantId(), target.scope().workspaceId()),
                command, key);
        return read(actor, target, (principal, snapshot) -> receipts.find(identity).flatMap(stored -> {
            var adopted = checkedAdopted(target, stored);
            if (target.equals(adopted.target())) return Mono.just(stored);
            return access.requireReadInSnapshot(principal, adopted.target(), snapshot).thenReturn(stored);
        }));
    }

    private static Adopted checkedAdopted(Target target, StoredCommandReceipt stored) {
        var receipt = stored.receipt();
        if (!SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Adopted adopted) || adopted.target() == null) {
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
        if (!target.equals(adopted.originalTarget()) || !target.scope().equals(adopted.target().scope())) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return adopted;
    }

    @Override
    public Mono<CommandReceipt<Adopted>> applyAdoption(TrustedActor actor, Authentication auth, Apply input, CommandMeta meta, Evidence evidence) {
        return Mono.defer(() -> {
            var proposal = evidence.proposal();
            String text = adoptionText(input, proposal);
            var refs = adoptionReferences(input, proposal);
            String digest = DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(input)));
            var target = input.target();
            return write(actor, principal -> adoptionPermission(principal, input, !refs.isEmpty()).then(Mono.defer(() -> {
                String subject = principal.subjectId();
                var identity = new CommandIdentity(subject, new CommandScope(target.scope().tenantId(), target.scope().workspaceId()),
                        COMMAND, meta.operationKey());
                return receipts.findCurrent(identity).flatMap(stored -> replayAdoption(principal, target, stored, meta, digest))
                        .switchIfEmpty(Mono.defer(() -> {
                            String operation = ids.nextId();
                            var at = PlatformTimes.businessNow(clock);
                            var writeMeta = new CommandMeta(ContentDigests.key("article-ai-adoption-write", operation), meta.traceId());
                            return verifyAdoptionSources(input, evidence, refs).then(Mono.defer(() ->
                                            writeAdoption(auth, subject, input, proposal, evidence.row().plan().target(), text, writeMeta)))
                                    .flatMap(applied -> adoptedDigest(applied, subject)
                                            .flatMap(documentDigest -> saveAdoptionReceipt(identity, meta, digest, operation, at,
                                                    adoptionResult(input, evidence, applied, text, documentDigest))));
                        }));
            })));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<CommandReceipt<Adopted>> undoAdoption(TrustedActor actor, Authentication authentication, Undo input, CommandMeta meta) {
        var target = input.target();
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        String subject = actor.principal().subjectId();
        String digest = DefaultCommandExecutor.digest(List.of(target.articleId(), input.adoptionKey()));
        var identity = new CommandIdentity(subject, scope, UNDO_COMMAND, meta.operationKey());
        var source = new CommandIdentity(subject, scope, COMMAND, input.adoptionKey());
        return write(actor, principal -> access.requireReadAndEdit(principal, target).then(Mono.defer(() ->
                    receipts.findCurrent(identity).flatMap(stored -> replayAdoption(principal, target, stored, meta, digest))
                            .switchIfEmpty(Mono.defer(() -> receipts.findCurrent(source)
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                                    .map(stored -> checkedAdopted(target, stored))
                                    .flatMap(original -> undoAdoption(authentication, subject, input, meta, identity, digest, original)))))));
    }

    private Mono<CommandReceipt<Adopted>> undoAdoption(Authentication authentication, String subject, Undo input, CommandMeta meta,
                                                      CommandIdentity identity, String digest, Adopted original) {
        var target = input.target();
        if (original.continuation() == null || !target.equals(original.target())) return Mono.error(new ArticleFailure(AI_PROPOSAL_NOT_READY));
        String operation = ids.nextId();
        var accepted = PlatformTimes.businessNow(clock);
        var writeMeta = new CommandMeta(ContentDigests.key("article-ai-undo-write", operation), meta.traceId());
        return reversalBase(target, subject, original, input.editorInstance())
                .flatMap(base -> sources.selectionBase(target, base, subject, true).publishOn(Schedulers.boundedElastic())
                        .map(canonical -> inverseContinuationDocument(canonical, original.continuation()))
                        .flatMap(document -> {
                            if (base.draftId() != null) {
                                var sync = new SyncDraft(writeMeta, target.scope(), target.articleId(), base.draftId(), input.editorInstance(),
                                        base.draftRevision(), base.articleVersion(), base.revisionNo(), document);
                                return revisions.syncDraft(authentication, sync).map(written -> appliedDraft(target, written.value()));
                            }
                            return adoptionMetadata(target, base.revisionNo()).flatMap(currentHead -> revisions.save(authentication,
                                            new Save(writeMeta, target.scope(), target.articleId(), base.articleVersion(), SaveReason.MANUAL_SAVE, currentHead.title(), document)))
                                    .map(written -> applied(target, written.value()));
                        }))
                .flatMap(written -> adoptedDigest(written, subject).flatMap(documentDigest -> saveAdoptionReceipt(identity, meta, digest, operation,
                        accepted, reversedContinuation(original, written, documentDigest))));
    }

    private Mono<Base> reversalBase(Target target, String subject, Adopted original, String editor) {
        if (original.draftId() == null) {
            return targetSql(target, """
                            SELECT version, current_revision FROM arte_article_document
                            WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                            """).map((row, metadata) -> new Base(row.get("version", Long.class), row.get("current_revision", Long.class), null, null))
                    .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
        }
        if (editor == null) return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
        return targetSql(target, """
                        SELECT base_article_version, base_revision, draft_revision FROM arte_article_draft
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :draft
                          AND subject_id = :subject AND editor_instance = :editor AND state = 'EDITING' FOR UPDATE
                        """).bind("draft", original.draftId()).bind("subject", subject).bind("editor", editor).map((row, metadata) ->
                        new Base(row.get("base_article_version", Long.class), row.get("base_revision", Long.class),
                                original.draftId(), row.get("draft_revision", Long.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(DRAFT_CONFLICT)));
    }

    private Mono<WorkspaceSnapshot> adoptionPermission(Principal principal, Apply input, boolean sourced) {
        var actions = new ArrayList<>(List.of(ARTICLE_READ));
        if (input.destination() != Destination.NEW_ARTICLE && input.destination() != Destination.EXISTING_ARTICLE) actions.add(ARTICLE_EDIT);
        if (sourced) actions.add(ARTICLE_EXPORT);
        var target = input.target();
        return access.requireActions(principal, target, actions).flatMap(snapshot -> {
            if (input.destination() == Destination.NEW_ARTICLE
                    && DefaultRolePermissions.workspace(ARTICLE_CREATE, snapshot) != AccessReasonEnum.ALLOWED) {
                return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "article-ai-adoption"));
            }
            if (input.destination() == Destination.EXISTING_ARTICLE)
                return access.requireReadAndEdit(principal, input.existing()).thenReturn(snapshot);
            return Mono.just(snapshot);
        });
    }

    private Mono<Void> verifyAdoptionSources(Apply input, Evidence evidence, List<ResourceVersionRef> refs) {
        if (refs.isEmpty()) return Mono.empty();
        return sources.requireInReactiveTransaction(refs, Purpose.REPLAY, evidence.context()).then(Mono.defer(() -> {
            if (input.destination() != Destination.NEW_ARTICLE) return Mono.empty();
            if (refs.stream().anyMatch(ref -> ref.draftId() != null)) return Mono.error(new ArticleFailure(PROPAGATION_DENIED));
            return unrestricted(input.target(), false).filter(Boolean::booleanValue)
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(PROPAGATION_DENIED))).then();
        }));
    }

    private Mono<CommandReceipt<Adopted>> replayAdoption(Principal principal, Target target, StoredCommandReceipt stored, CommandMeta meta, String digest) {
        if (!digest.equals(stored.requestDigest())) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        var adopted = checkedAdopted(target, stored);
        return access.requireActions(principal, adopted.target(), List.of(ARTICLE_READ))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, adopted,
                        receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<Adopted>> saveAdoptionReceipt(CommandIdentity identity, CommandMeta meta, String digest,
                                                              String operation, Instant accepted, Adopted value) {
        long version = value.draftRevision() == null ? value.articleVersion() : value.draftRevision();
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED, value, version,
                accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, SCHEMA, receipt, 0)).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                .thenReturn(receipt);
    }

    private Mono<Applied> writeAdoption(Authentication auth, String subject, Apply input, Proposal proposal, ResourceVersionRef fixed, String text, CommandMeta meta) {
        var target = input.target();
        if (input.destination() == Destination.NEW_ARTICLE) {
            return Mono.fromCallable(() -> new Create(meta, target.scope(), null, input.title() == null ? "AI 写作成果" : input.title(), newAdoptionDocument(text)))
                    .subscribeOn(Schedulers.boundedElastic()).flatMap(create -> revisions.create(auth, create))
                    .map(receipt -> applied(new Target(target.scope(), receipt.value().articleId()), receipt.value()));
        }
        if (input.destination() == Destination.EXISTING_ARTICLE) {
            var existing = input.existing();
            var base = input.existingBase();
            return sources.selectionBase(existing, base, subject, true).flatMap(canonical -> adoptionMetadata(existing, base.revisionNo())
                    .flatMap(metadata -> revisions.save(auth, new Save(meta, existing.scope(), existing.articleId(), base.articleVersion(),
                                    SaveReason.MANUAL_SAVE, metadata.title(), appendAdoptionDocument(canonical, text)))
                            .map(receipt -> applied(existing, receipt.value()))));
        }
        var base = proposal.selection().base();
        if (base.draftId() == null && input.destination() != Destination.PRIVATE_DRAFT
                && proposal.task() != Task.SECTION_SUMMARY && proposal.task() != Task.SUMMARIZE && proposal.task() != Task.TITLE) {
            return revisions.saveAdoptedBody(auth, meta, target, base.articleVersion(), base.revisionNo(), fixed,
                            canonical -> adoptionDocument(input, proposal, canonical, text))
                    .map(written -> {
                        var receipt = written.value();
                        String digest = input.translationPlacement() == TranslationPlacement.INSERT_QUOTE ? receipt.contentDigest() : null;
                        return new Applied(target, receipt.articleVersion(), receipt.revisionNo(), null, null, digest);
                    });
        }
        return sources.selectionBase(target, base, subject, true).publishOn(Schedulers.boundedElastic()).flatMap(canonical -> {
            if (fixed != null && !Objects.equals(fixed.contentDigest(), ContentDigests.sha256(canonical))) {
                return Mono.error(new ArticleFailure(STALE_ANCHOR));
            }
            return writeSelectedAdoption(auth, input, proposal, base, canonical, text, meta);
        });
    }

    private Mono<Applied> writeSelectedAdoption(Authentication auth, Apply input, Proposal proposal, Base base, String canonical, String text, CommandMeta meta) {
        var target = input.target();
        if (proposal.task() == Task.SECTION_SUMMARY && input.destination() != Destination.PRIVATE_DRAFT) {
            requireFormalSection(base);
            String heading = proposal.selection().headingId();
            var section = new SectionSummary(heading, base.revisionNo(), sectionDigest(canonical, heading),
                    ContractChecks.text(text, "section summary", 4000), false);
            return writeSection(target, section, PlatformTimes.businessNow(clock)).thenReturn(new Applied(target, base.articleVersion(), base.revisionNo(), null, null));
        }
        if ((proposal.task() == Task.SUMMARIZE || proposal.task() == Task.TITLE) && base.draftId() == null
                && input.destination() != Destination.PRIVATE_DRAFT) {
            return adoptionMetadata(target, base.revisionNo()).flatMap(current -> {
                var metadata = current.metadata();
                boolean title = proposal.task() == Task.TITLE;
                return revisions.updateMetadata(auth, meta, target, base.articleVersion(), title ? text : current.title(),
                                title ? metadata : new Metadata(text, metadata.cover(), metadata.articleType(), metadata.coverAttachmentId()))
                        .map(receipt -> applied(target, receipt.value()));
            });
        }
        return Mono.fromCallable(() -> adoptionDocument(input, proposal, canonical, text)).subscribeOn(Schedulers.boundedElastic()).flatMap(document -> {
            if (input.destination() == Destination.PRIVATE_DRAFT) {
                return revisions.createDraft(auth, meta, target, editorInstance(input), base.articleVersion(), base.revisionNo(), document)
                        .map(receipt -> appliedDraft(target, receipt.value()));
            }
            var sync = new SyncDraft(meta, target.scope(), target.articleId(), base.draftId(), editorInstance(input), base.draftRevision(),
                    base.articleVersion(), base.revisionNo(), document);
            return revisions.syncDraft(auth, sync).flatMap(receipt -> {
                if (input.destination() == Destination.EDITOR) return Mono.just(appliedDraft(target, receipt.value()));
                var commit = new CommandMeta(ContentDigests.key("commit", meta.operationKey()), meta.traceId());
                return revisions.commitDraft(auth, commit, target, base.draftId(), receipt.value().draftRevision(), base.articleVersion())
                        .map(written -> applied(target, written.value()));
            });
        });
    }

    private Mono<ArticleDocumentCodec.MetadataSnapshot> adoptionMetadata(Target target, long revision) {
        return targetSql(target, """
                        SELECT d.title, r.metadata_snapshot FROM arte_article_document d JOIN arte_article_revision r
                          ON d.tenant_id = r.tenant_id AND d.workspace_id = r.workspace_id AND d.id = r.article_id
                        WHERE r.tenant_id = :tenant AND r.workspace_id = :space AND r.article_id = :article AND r.revision_no = :revision
                        FOR UPDATE
                        """).bind("revision", revision)
                .map((row, metadata) -> Tuples.of(row.get("title", String.class), row.get("metadata_snapshot", String.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).publishOn(Schedulers.boundedElastic())
                .map(row -> new ArticleDocumentCodec.MetadataSnapshot(row.getT1(), ArticleDocumentCodec.readRevisionMetadata(row.getT2()).metadata()));
    }

    private Mono<String> adoptedDigest(Applied written, String subject) {
        if (written.contentDigest() != null) return Mono.just(written.contentDigest());
        var target = written.target();
        var digest = written.draftId() == null ? targetSql(target, """
                SELECT content_digest FROM arte_article_revision
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                """).bind("revision", written.revision()).mapValue(String.class).one() : targetSql(target, """
                SELECT canonical_json FROM arte_article_draft
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :draft AND subject_id = :subject
                """).bind("draft", written.draftId()).bind("subject", subject).mapValue(String.class).one()
                .publishOn(Schedulers.boundedElastic()).map(ContentDigests::sha256);
        return digest.switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private static Applied applied(Target target, SaveReceipt receipt) {
        return new Applied(target, receipt.articleVersion(), receipt.revisionNo(), null, null);
    }

    private static Applied appliedDraft(Target target, com.arte.article.contract.ArticleWriting.DraftReceipt receipt) {
        return new Applied(target, receipt.baseArticleVersion(), receipt.baseRevision(), receipt.draftId(), receipt.draftRevision());
    }

    @Override
    public Mono<CommandReceipt<DraftReceipt>> saveAutomationDraft(TrustedActor actor, Authentication authentication, Target target,
                                                                   long baseVersion, String runId, ResourceVersionRef source,
                                                                   Automation.Output output, ExecutionContext context) {
        var authority = context.authorization();
        if (!actor.principal().subjectId().equals(authority.principal().subjectId())
                || !target.scope().equals(new Scope(authority.tenantId(), authority.workspaceId()))) {
            return Mono.error(new ArticleFailure(ACCESS_DENIED));
        }
        long revision = Long.parseLong(source.version());
        var meta = ArticleAutomationDrafts.draftCommand(runId, output, baseVersion);
        return transactions.required(() -> identities.requireCurrentActor(authentication)
                .filter(current -> current.actor().principal().equals(actor.principal()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                .flatMap(current -> access.requireActions(current.actor().principal(), target, List.of(ARTICLE_READ, ARTICLE_EDIT, ARTICLE_EXPORT)))
                .then(Mono.defer(() -> sources.requireInReactiveTransaction(List.of(source), Purpose.REPLAY, context)))
                .then(Mono.defer(() -> targetSql(target, """
                        SELECT canonical_json FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                        FOR UPDATE
                        """).bind("revision", revision).mapValue(String.class).one()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .publishOn(Schedulers.boundedElastic())
                .map(canonical -> ArticleAutomationDrafts.draftDocument(canonical, runId, output))
                .flatMap(document -> revisions.createDraft(authentication, meta, target, runId, baseVersion, revision, document)));
    }

    @Override
    public Mono<Void> requireLinked(TrustedActor actor, ArticleChatProposal.Locate locate) {
        return read(actor, locate.target(), (principal, snapshot) -> {
            Mono<Void> sourceRead = locate.sourceArticle() == null ? Mono.empty()
                    : access.requireReadInSnapshot(principal, locate.sourceArticle(), snapshot);
            return sourceRead.then(requireLinkedArticle(principal.subjectId(), locate, false));
        });
    }

    private Mono<Void> requireLinkedArticle(String subject, ArticleChatProposal.Locate locate, boolean current) {
        var ownerArticle = locate.sourceArticle() == null ? locate.target() : locate.sourceArticle();
        return linkedArticle(subject, ownerArticle.scope(), locate.candidate().conversationId(), current)
                .filter(ownerArticle.articleId()::equals).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then();
    }

    private Mono<Void> requireCurrentLinked(Principal principal, ArticleChatProposal.Locate locate) {
        Mono<Void> sourceRead = locate.sourceArticle() == null ? Mono.empty() : access.requireRead(principal, locate.sourceArticle());
        return sourceRead.then(requireLinkedArticle(principal.subjectId(), locate, true));
    }

    @Override
    public Mono<Void> saveChatProposal(TrustedActor actor, Target target, String proposalId, ArticleChatProposal.Fixed fixed) {
        var locate = fixed.selection().locate();
        if (!target.equals(locate.target())) return Mono.error(new ArticleFailure(NOT_FOUND));
        return Mono.fromCallable(() -> ArticleAiStore.encodeChatProposal(fixed)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(payload -> write(actor, principal -> access.requireActions(principal, target, List.of(ARTICLE_READ))
                        .then(Mono.defer(() -> requireCurrentLinked(principal, locate)))
                        .then(Mono.defer(this::chatProposalTime)).flatMap(now ->
                                preparations.saveProposal(ArticleAiStore.proposalKey(principal.subjectId(), target, proposalId),
                                        fixed.expiresAt().toEpochMilli(), payload, now))));
    }

    @Override
    public Mono<ArticleChatProposal.Fixed> chatProposal(TrustedActor actor, ArticleChatProposal.Confirm input) {
        var target = input.target();
        return read(actor, target, () -> loadChatProposal(target, actor.principal().subjectId(), input.proposalId(), false));
    }

    @Override
    public Mono<ArticleChatProposal.HistoryCopy> chatHistoryCopy(TrustedActor actor, ArticleChatProposal.HistoryQuery input) {
        var target = input.target();
        return read(actor, target, (principal, snapshot) -> linkedArticle(principal.subjectId(), target.scope(), input.conversationId(), false)
                .filter(target.articleId()::equals)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .then(database.sql("SELECT payload FROM arte_article_chat_history_copy WHERE link_id = :id")
                        .bind("id", ArticleAiStore.scopedId(principal.subjectId(), target.scope(), input.conversationId()))
                        .mapValue(String.class).one())
                .map(ArticleAiStore::decodeChatHistoryCopy));
    }

    @Override
    public Mono<Boolean> hasCopiedHistory(TrustedActor actor, Target target, String conversation) {
        return directory.hasCopiedHistory(actor.principal().subjectId(), target, conversation);
    }

    private Mono<ArticleChatProposal.Fixed> loadChatProposal(Target target, String subject, String proposalId, boolean lock) {
        String id = ArticleAiStore.proposalKey(subject, target, proposalId);
        return chatProposalTime().flatMap(now -> preparations.proposal(id, now, lock)
                .publishOn(Schedulers.boundedElastic()).map(ArticleAiStore::decodeChatProposal)
                .filter(value -> target.equals(value.selection().locate().target()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(AI_OPERATION_EXPIRED))));
    }

    @Override
    public Mono<CommandReceipt<Adopted>> applyChatAdoption(TrustedActor actor, Authentication auth, ArticleChatProposal.Confirm input,
                                                          CommandMeta meta, ArticleChatProposal.Fixed fixed, ChatResultEvidenceService.Evidence evidence,
                                                           Supplier<Mono<Void>> verifyEvidence,
                                                           Function<ArticleChatProposal.HistoryCopy, Mono<String>> createConversation) {
        return Mono.defer(() -> {
            var target = input.target();
            var choice = fixed.selection();
            if (!target.equals(choice.locate().target())) return Mono.error(new ArticleFailure(NOT_FOUND));
            var proposal = chatWritingProposal(choice, evidence);
            var apply = chatAdoptionInput(input, choice, proposal);
            String text = chatAdoptionText(input, evidence);
            String digest = DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(input)));
            String subject = actor.principal().subjectId();
            var identity = new CommandIdentity(subject, new CommandScope(target.scope().tenantId(), target.scope().workspaceId()),
                    CHAT_COMMAND, meta.operationKey());
            return write(actor, principal -> adoptionPermission(principal, apply, false).flatMap(snapshot -> {
                var existing = receipts.findCurrent(identity).flatMap(stored -> {
                    var permission = evidence.sources().isEmpty() ? Mono.<Void>empty()
                            : access.requireActions(principal, target, snapshot, List.of(ARTICLE_EXPORT), true);
                    return permission.then(Mono.defer(() -> replayAdoption(principal, target, stored, meta, digest)));
                });
                var first = Mono.defer(() -> verifyChatAdoption(input, fixed, evidence, principal, snapshot, verifyEvidence).then(Mono.defer(() -> {
                    String operation = ids.nextId();
                    var accepted = PlatformTimes.businessNow(clock);
                    var writeMeta = new CommandMeta(ContentDigests.key("article-chat-adoption-write", operation), meta.traceId());
                    var base = choice.base();
                    var reference = base == null ? null : new ResourceVersionRef("article", target.articleId(),
                            Long.toString(base.revisionNo()), base.draftId(), null, fixed.targetDigest(), base.draftRevision());
                    return writeAdoption(auth, subject, apply, proposal, reference, text, writeMeta)
                            .flatMap(applied -> adoptedDigest(applied, subject).flatMap(documentDigest ->
                                    copyChatHistory(target, subject, fixed.historyCopy(), createConversation).flatMap(copied ->
                                            saveAdoptionReceipt(identity, meta, digest, operation, accepted,
                                                    chatAdoptionResult(apply, proposal, applied, text, documentDigest, copied.orElse(null))))));
                })));
                return existing.switchIfEmpty(first);
            }));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<Optional<String>> copyChatHistory(Target target, String subject, ArticleChatProposal.HistoryCopy history,
                                                   Function<ArticleChatProposal.HistoryCopy, Mono<String>> createConversation) {
        if (history == null) return Mono.just(Optional.empty());
        return Mono.fromCallable(() -> ArticleAiStore.encodeChatHistoryCopy(history))
                .flatMap(payload -> createConversation.apply(history).flatMap(id -> database.sql("""
                                INSERT INTO arte_article_chat_history_copy (link_id, payload) VALUES (:id, :payload)
                                """).bind("id", ArticleAiStore.scopedId(subject, target.scope(), id))
                        .bind("payload", payload).then().thenReturn(Optional.of(id))));
    }

    private Mono<Void> verifyChatAdoption(ArticleChatProposal.Confirm input, ArticleChatProposal.Fixed fixed, ChatResultEvidenceService.Evidence evidence,
                                          Principal principal, WorkspaceSnapshot snapshot, Supplier<Mono<Void>> verifyEvidence) {
        var target = input.target();
        return loadChatProposal(target, principal.subjectId(), input.proposalId(), true)
                .filter(current -> fixed.equals(current) && fixed.result().equals(evidence.result())
                        && fixed.selection().locate().candidate().equals(evidence.query()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(SOURCE_CHANGED)))
                .then(Mono.defer(() -> requireCurrentLinked(principal, fixed.selection().locate())))
                .then(Mono.defer(verifyEvidence))
                .then(Mono.defer(() -> {
                    if (evidence.adoption() != ChatResultEvidenceService.Adoption.ELIGIBLE) {
                        return Mono.error(new ArticleFailure(PROPAGATION_DENIED));
                    }
                    return mayPropagate(principal, snapshot, target, evidence, true).filter(Boolean::booleanValue)
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(PROPAGATION_DENIED))).then();
                }));
    }

    private Mono<Long> chatProposalTime() {
        return database.sql("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000 AS SIGNED)").mapValue(Long.class).one();
    }

    @Override
    public Mono<ArticleChatProposal.Availability> chatAvailability(TrustedActor actor, Target target, ChatResultEvidenceService.Evidence evidence) {
        return read(actor, target, (principal, snapshot) -> chatAvailability(principal, snapshot, target, evidence));
    }

    private Mono<ArticleChatProposal.Availability> chatAvailability(Principal principal, WorkspaceSnapshot snapshot, Target target,
                                                                    ChatResultEvidenceService.Evidence evidence) {
        if (evidence.adoption() != ChatResultEvidenceService.Adoption.ELIGIBLE) {
            return Mono.just(new ArticleChatProposal.Availability(List.of(), evidence.adoption().name()));
        }
        return mayPropagate(principal, snapshot, target, evidence, false).flatMap(allowed -> {
            if (!allowed) return Mono.just(new ArticleChatProposal.Availability(List.of(), PROPAGATION_DENIED.name()));
            boolean create = DefaultRolePermissions.workspace(ARTICLE_CREATE, snapshot) == AccessReasonEnum.ALLOWED
                    && evidence.sources().stream().allMatch(source -> target.articleId().equals(source.resource().resourceId()));
            return mayActOnArticle(principal, snapshot, target, ARTICLE_EDIT, false).map(edit -> availableChatActions(edit, create));
        });
    }

    private Mono<Boolean> mayPropagate(Principal principal, WorkspaceSnapshot snapshot, Target target,
                                       ChatResultEvidenceService.Evidence evidence, boolean lock) {
        if (evidence.sources().isEmpty()) return Mono.just(true);
        if (!hasCurrentArticleAndOnlyFormalSources(target, evidence)) return Mono.just(false);
        return Flux.fromIterable(evidence.sources()).map(source -> source.resource().resourceId()).distinct()
                .map(id -> new Target(target.scope(), id))
                .concatMap(source -> unrestricted(source, lock)
                        .flatMap(mode -> mode ? mayActOnArticle(principal, snapshot, source, ARTICLE_EXPORT, lock) : Mono.just(false)))
                .all(Boolean::booleanValue);
    }

    private Mono<Boolean> unrestricted(Target target, boolean lock) {
        return targetSql(target, """
                        SELECT access_restriction_mode FROM arte_article_document
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """ + (lock ? " FOR UPDATE" : "")).mapValue(String.class).one().map("UNRESTRICTED"::equals).defaultIfEmpty(false);
    }

    private Mono<Boolean> mayActOnArticle(Principal principal, WorkspaceSnapshot snapshot, Target target, Action action, boolean lock) {
        return access.requireActions(principal, target, snapshot, List.of(action), lock).thenReturn(true)
                .onErrorResume(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                        ? Mono.error(failure) : Mono.just(false));
    }

    @Override
    public Mono<ArticleChatProposal.Preview> previewChat(TrustedActor actor, ArticleChatProposal.Prepare input, ChatResultEvidenceService.Evidence evidence) {
        var target = input.locate().target();
        return read(actor, target, (principal, snapshot) -> chatAvailability(principal, snapshot, target, evidence).flatMap(available -> {
            if (!available.actions().contains(input.action())) return Mono.error(new ArticleFailure(PROPAGATION_DENIED));
            var canonical = input.base() == null ? Mono.just(Optional.<String>empty())
                    : sources.selectionBase(target, input.base(), principal.subjectId(), false).singleOptional();
            return canonical.flatMap(body -> currentSummary(input, target).publishOn(Schedulers.boundedElastic()).map(summary ->
                    buildChatPreview(input, evidence, body.orElse(null), summary.orElse(null), ids.nextId(), clock.instant().plusSeconds(900))));
        }));
    }

    private Mono<Optional<String>> currentSummary(ArticleChatProposal.Prepare input, Target target) {
        if (input.action() != ArticleChatProposal.Action.SUMMARY) return Mono.just(Optional.empty());
        return targetSql(target, """
                        SELECT metadata_snapshot FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                        """).bind("revision", input.base().revisionNo()).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).publishOn(Schedulers.boundedElastic())
                .map(metadata -> Optional.ofNullable(ArticleDocumentCodec.readRevisionMetadata(metadata).metadata().summary()));
    }

    @Override
    public Mono<Optional<SectionSummary>> section(TrustedActor actor, Target target, Base base, String heading) {
        return read(actor, target, () -> currentSectionDigest(target, base, heading, actor.principal().subjectId(), false).flatMap(digest ->
                targetSql(target, """
                        SELECT revision_no, section_digest, summary FROM arte_article_section_summary
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND heading_id = :heading AND revision_no <= :revision
                        ORDER BY revision_no DESC LIMIT 1
                        """).bind("heading", heading).bind("revision", base.revisionNo()).map((row, metadata) -> {
                    String savedDigest = row.get("section_digest", String.class);
                    return new SectionSummary(heading, row.get("revision_no", Long.class), savedDigest, row.get("summary", String.class), !digest.equals(savedDigest));
                }).one())).singleOptional();
    }

    @Override
    public Mono<CommandReceipt<SectionSummary>> saveSection(TrustedActor actor, SaveSection input, CommandMeta meta) {
        var target = input.target();
        return Mono.fromCallable(() -> DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(input)))).subscribeOn(Schedulers.boundedElastic())
                .flatMap(digest -> write(actor, principal -> access.requireReadAndEdit(principal, target).flatMap(snapshot -> {
                    var identity = new CommandIdentity(principal.subjectId(), new CommandScope(target.scope().tenantId(), target.scope().workspaceId()),
                            SECTION_COMMAND, meta.operationKey());
                    return receipts.findCurrent(identity).flatMap(stored -> replaySection(stored, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> saveSection(identity, input, meta, digest)));
                })));
    }

    private Mono<CommandReceipt<SectionSummary>> saveSection(CommandIdentity identity, SaveSection input, CommandMeta meta, String digest) {
        var target = input.target();
        return currentSectionDigest(target, input.base(), input.headingId(), identity.actorSubjectId(), true).flatMap(sectionDigest -> {
            String summary = ContractChecks.text(input.summary(), "section summary", 4000);
            var now = PlatformTimes.businessNow(clock);
            var saved = new SectionSummary(input.headingId(), input.base().revisionNo(), sectionDigest, summary, false);
            var receipt = new CommandReceipt<>(ids.nextId(), CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                    saved, saved.revisionNo(), now, PlatformTimes.notBefore(clock, now));
            return writeSection(target, saved, now)
                    .then(receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, SECTION_SCHEMA, receipt, 0)))
                    .filter(Boolean::booleanValue).switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                    .thenReturn(receipt);
        });
    }

    private Mono<Void> writeSection(Target target, SectionSummary saved, Instant now) {
        return targetSql(target, """
                INSERT INTO arte_article_section_summary (article_id, tenant_id, workspace_id, heading_id, revision_no, section_digest, summary, updated_at)
                VALUES (:article, :tenant, :space, :heading, :revision, :digest, :summary, :now)
                ON DUPLICATE KEY UPDATE section_digest = :digest, summary = :summary, updated_at = :now
                """).bind("heading", saved.headingId()).bind("revision", saved.revisionNo())
                .bind("digest", saved.sectionDigest()).bind("summary", saved.summary()).bind("now", now).then();
    }

    private static Mono<CommandReceipt<SectionSummary>> replaySection(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!digest.equals(stored.requestDigest())) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!SECTION_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof SectionSummary saved) || saved.revisionNo() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                saved, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<String> currentSectionDigest(Target target, Base base, String heading, String subject, boolean lock) {
        return Mono.defer(() -> {
            requireFormalSection(base);
            return sources.selectionBase(target, base, subject, lock).publishOn(Schedulers.boundedElastic())
                    .map(canonical -> sectionDigest(canonical, heading));
        });
    }

    private DatabaseClient.GenericExecuteSpec targetSql(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    @Override
    public Mono<SelectionInputs> selectionInputs(TrustedActor actor, Target target, Selection selection, String conversationId,
                                                 CollectionInput collection, List<Reference> references, boolean includeGuidance, boolean personalGuidance) {
        return read(actor, target, (principal, snapshot) -> {
            Mono<Void> linkCheck = conversationId == null ? Mono.empty() : linkedArticle(principal.subjectId(), target.scope(), conversationId, false)
                    .filter(target.articleId()::equals).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then();
            var material = selection.material() == Material.NONE ? Mono.<String>empty()
                    : sources.selectionBase(target, selection.base(), principal.subjectId(), false);
            var fixed = collection == null ? articleReferences(principal, snapshot, target, selection, references)
                    : collectionReferences(principal, snapshot, collection);
            return linkCheck.then(fixed).flatMap(refs -> material.singleOptional().flatMap(canonical ->
                    guidance(principal, snapshot, includeGuidance, personalGuidance).singleOptional().map(guidance ->
                            new SelectionInputs(canonical.orElse(null), refs, guidance.orElse(null)))));
        }).publishOn(Schedulers.boundedElastic());
    }

    private Mono<List<ResourceVersionRef>> articleReferences(Principal principal, WorkspaceSnapshot snapshot, Target target,
                                                              Selection selection, List<Reference> references) {
        return Flux.fromIterable(references).concatMap(reference -> {
            if (target.articleId().equals(reference.articleId()) && selection.material() == Material.NONE) {
                return Mono.error(new ArticleFailure(SOURCE_UNAVAILABLE));
            }
            var other = new Target(target.scope(), reference.articleId());
            return access.requireReadInSnapshot(principal, other, snapshot).then(database.sql("""
                            SELECT content_digest FROM arte_article_revision
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                            """).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                    .bind("article", reference.articleId()).bind("revision", reference.revisionNo()).mapValue(String.class).one())
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                    .map(digest -> new ResourceVersionRef(ARTICLE.value(), reference.articleId(), Long.toString(reference.revisionNo()), null, null, digest));
        }, 1).collectList().map(List::copyOf);
    }

    private Mono<List<ResourceVersionRef>> collectionReferences(Principal principal, WorkspaceSnapshot snapshot, CollectionInput input) {
        if (!organizationEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        var scope = snapshot.workspace().scope();
        var resource = new ResourceRef(scope.tenantId(), COLLECTION, input.collectionId());
        String use = "article-collection-qa";
        return access.requireInSnapshot(principal, snapshot, new AccessRequest(scope, resource, COLLECTION_AI_USE, use))
                .then(access.requireInSnapshot(principal, snapshot, new AccessRequest(scope, resource, COLLECTION_READ, use))
                        .onErrorMap(R2dbcArticleAiOperations::visibilityDenied, ignored -> new ArticleFailure(NOT_FOUND)))
                .then(database.sql("""
                        SELECT membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :collection
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("collection", input.collectionId())
                        .mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))))
                .flatMap(version -> version != input.membershipVersion() ? Mono.error(new ArticleFailure(VERSION_CONFLICT))
                        : collectionMembers(principal, snapshot, input.collectionId(), 0, new ArrayList<>(COLLECTION_MEMBER_PAGE_SIZE)))
                .flatMapMany(members -> Flux.fromIterable(members).concatMap(id -> {
                    var member = new ResourceRef(scope.tenantId(), ARTICLE, id);
                    return access.requireInSnapshot(principal, snapshot, new AccessRequest(scope, member, ARTICLE_EGRESS, use))
                            .thenReturn(id).onErrorResume(R2dbcArticleAiOperations::visibilityDenied, denied -> Mono.empty())
                            .flatMap(allowed -> database.sql("""
                                    SELECT d.current_revision, r.content_digest FROM arte_article_document d
                                    JOIN arte_article_revision r ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id
                                      AND r.article_id = d.id AND r.revision_no = d.current_revision
                                    WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article
                                    """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("article", allowed)
                                    .map((row, metadata) -> new ResourceVersionRef(ARTICLE.value(), allowed, Long.toString(row.get("current_revision", Long.class)),
                                            null, ArticleAiContextAdapter.collectionRange(input), row.get("content_digest", String.class))).one());
                }, 1)).take(COLLECTION_REFERENCE_LIMIT).collectList().filter(refs -> !refs.isEmpty())
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(SOURCE_UNAVAILABLE))).map(List::copyOf);
    }

    private Mono<List<String>> collectionMembers(Principal principal, WorkspaceSnapshot snapshot, String collection, long offset, List<String> readable) {
        var scope = snapshot.workspace().scope();
        return database.sql("""
                        SELECT article_id FROM arte_article_collection_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :collection AND active_slot = 1
                        ORDER BY sort_rank, article_id LIMIT :size OFFSET :offset
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("collection", collection)
                .bind("size", COLLECTION_MEMBER_PAGE_SIZE).bind("offset", offset).mapValue(String.class).all().collectList()
                .flatMap(rows -> Flux.fromIterable(rows).concatMap(id -> access.requireReadInSnapshot(principal, new Target(scope, id), snapshot)
                                .thenReturn(id).onErrorResume(R2dbcArticleAiOperations::visibilityDenied, denied -> Mono.empty()), 1)
                        .take(COLLECTION_MEMBER_PAGE_SIZE - readable.size()).collectList().flatMap(allowed -> {
                            readable.addAll(allowed);
                            if (readable.size() == COLLECTION_MEMBER_PAGE_SIZE || rows.size() < COLLECTION_MEMBER_PAGE_SIZE) return Mono.just(List.copyOf(readable));
                            return collectionMembers(principal, snapshot, collection, offset + COLLECTION_MEMBER_PAGE_SIZE, readable);
                        }));
    }

    private static boolean visibilityDenied(Throwable failure) {
        return failure instanceof PlatformException denied && denied.getCode() != PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
    }

    private Mono<String> guidance(Principal principal, WorkspaceSnapshot snapshot, boolean include, boolean personal) {
        if (!include) return Mono.empty();
        var settings = writingSettings.getIfAvailable();
        if (settings == null) return personal ? Mono.error(new ArticleFailure(CAPABILITY_NOT_READY)) : Mono.empty();
        return settings.guidanceInSnapshot(principal, snapshot, personal);
    }

    @Override
    public Mono<Void> link(TrustedActor actor, Target target, String conversation) {
        return linkConversation(actor, target, conversation, false);
    }

    @Override
    public Mono<Void> requireImageEditor(TrustedActor actor, Target target) {
        return read(actor, target, (principal, snapshot) ->
                access.requireActionsInSnapshot(principal, target, snapshot, List.of(ARTICLE_EDIT)))
                .onErrorMap(PlatformException.class, denied -> new ArticleFailure(ACCESS_DENIED));
    }

    @Override
    public Mono<Void> linkImageConversation(TrustedActor actor, Target target, String conversation) {
        return linkConversation(actor, target, conversation, true);
    }

    private Mono<Void> linkConversation(TrustedActor actor, Target target, String conversation, boolean image) {
        return write(actor, principal -> {
            String subject = principal.subjectId();
            Mono<Void> permission = image ? access.requireReadAndEdit(principal, target).then() : access.requireRead(principal, target);
            return permission.then(scoped(subject, target.scope(), """
                            INSERT INTO arte_article_ai_conversation (id, tenant_id, workspace_id, subject_id, article_id, conversation_id, created_at)
                            VALUES (:id, :tenant, :space, :subject, :article, :conversation, :created)
                            ON DUPLICATE KEY UPDATE id = id
                            """).bind("id", ArticleAiStore.scopedId(subject, target.scope(), conversation))
                    .bind("article", target.articleId()).bind("conversation", conversation).bind("created", clock.instant()).then())
                    .then(linkedArticle(subject, target.scope(), conversation, true)).filter(target.articleId()::equals)
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(IDEMPOTENCY_CONFLICT)))
                    .flatMap(ignored -> {
                        if (!image) {
                            return Mono.empty();
                        }
                        return database.sql("""
                                UPDATE arte_ai_conversation_metadata SET purpose = 'ARTICLE_IMAGE'
                                WHERE id_key = :id AND owner_key = :owner AND active = TRUE AND purpose = 'CHAT'
                                """).bind("id", ContentDigests.key(conversation))
                                .bind("owner", ContentDigests.key(target.scope().tenantId(), target.scope().workspaceId(), subject))
                                .fetch().rowsUpdated().filter(count -> count == 1)
                                .switchIfEmpty(Mono.error(() -> new ArticleFailure(IDEMPOTENCY_CONFLICT))).then();
                    });
        });
    }

    @Override
    public Mono<List<String>> conversationIds(TrustedActor actor, Target target) {
        return read(actor, target, () -> scoped(actor.principal().subjectId(), target.scope(), """
                SELECT r.conversation_id FROM arte_article_ai_conversation r
                LEFT JOIN arte_ai_conversation_metadata m ON m.owner_key = :owner AND m.conversation_id = r.conversation_id
                WHERE r.tenant_id = :tenant AND r.workspace_id = :space AND r.subject_id = :subject AND r.article_id = :article
                  AND COALESCE(m.purpose, 'CHAT') = 'CHAT'
                ORDER BY r.created_at DESC, r.conversation_id DESC LIMIT 50
                """).bind("article", target.articleId())
                .bind("owner", ContentDigests.key(target.scope().tenantId(), target.scope().workspaceId(), actor.principal().subjectId()))
                .mapValue(String.class).all().collectList());
    }

    public Mono<Void> requireImageSession(TrustedActor actor, Target target, String conversation) {
        return requireImageEditor(actor, target)
                .then(imageConversation(actor.principal().subjectId(), target.scope(), conversation, false))
                .filter(link -> link.image() && target.articleId().equals(link.articleId()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then();
    }

    /**
     * 由已验证的会话归属复核关联文章，供上传图片的受理及实际外发使用。
     */
    public Mono<Void> requireChatImageRead(ExecutionOwner owner, String conversation) {
        return requireChatImageAccess(owner, conversation, false);
    }

    public Mono<Void> requireChatImageExecution(ExecutionOwner owner, String conversation) {
        return requireChatImageAccess(owner, conversation, true);
    }

    private Mono<Void> requireChatImageAccess(ExecutionOwner owner, String conversation, boolean generation) {
        Scope scope = new Scope(owner.tenantId(), owner.workspaceId());
        Supplier<Mono<Void>> read = () -> imageConversation(owner.subjectId(), scope, conversation, false)
                .flatMap(link -> identities.findExecutionActorInSnapshot(owner.subjectId())
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                        .flatMap(current -> {
                            Principal principal = current.actor().principal();
                            return workspaces.displaySnapshot(principal, scope)
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                                    .flatMap(snapshot -> access.requireActionsInSnapshot(principal, new Target(scope, link.articleId()), snapshot,
                                            imageActions(generation, link)));
                        }));
        return transactions.isTransactionActive().flatMap(active -> {
            if (!active) {
                return transactions.readOnly(read);
            }
            return transactions.isReadOnly().flatMap(readOnly -> {
                if (readOnly) {
                    return read.get();
                }
                return imageConversation(owner.subjectId(), scope, conversation, true)
                        .flatMap(link -> identities.requireCurrentExecutionActor(owner.subjectId()).flatMap(current ->
                                access.requireActions(current.actor().principal(), new Target(scope, link.articleId()),
                                        imageActions(generation, link)).then()));
            });
        }).onErrorMap(PlatformException.class, denied -> new ArticleFailure(NOT_FOUND));
    }

    private static List<Action> imageActions(boolean generation, ImageConversation link) {
        return generation && link.image() ? List.of(ARTICLE_READ, ARTICLE_EDIT) : List.of(ARTICLE_READ);
    }

    private Mono<ImageConversation> imageConversation(String subject, Scope scope, String conversation, boolean current) {
        return scoped(subject, scope, """
                SELECT r.article_id, m.purpose FROM arte_article_ai_conversation r
                LEFT JOIN arte_ai_conversation_metadata m ON m.id_key = :chat AND m.owner_key = :owner
                WHERE r.tenant_id = :tenant AND r.workspace_id = :space AND r.subject_id = :subject
                  AND r.id = :id AND r.conversation_id = :conversation
                """ + (current ? " FOR UPDATE" : "")).bind("id", ArticleAiStore.scopedId(subject, scope, conversation))
                .bind("conversation", conversation).bind("chat", ContentDigests.key(conversation))
                .bind("owner", ContentDigests.key(scope.tenantId(), scope.workspaceId(), subject))
                .map((row, metadata) -> new ImageConversation(row.get("article_id", String.class),
                        "ARTICLE_IMAGE".equals(row.get("purpose", String.class)))).one();
    }

    /**
     * 会话所属文章及用途，由当前会话归属与文章关联共同解析。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 16:30 ✾
     */
    private record ImageConversation(String articleId, boolean image) {
    }

    @Override
    public Mono<String> linkedArticle(TrustedActor actor, Scope scope, String conversation) {
        return transactions.readOnly(() -> snapshotPrincipal(actor).flatMap(principal -> linkedArticle(principal.subjectId(), scope, conversation, false)));
    }

    private Mono<String> linkedArticle(String subject, Scope scope, String conversation, boolean current) {
        return scoped(subject, scope, """
                SELECT article_id FROM arte_article_ai_conversation
                WHERE tenant_id = :tenant AND workspace_id = :space AND subject_id = :subject AND id = :id AND conversation_id = :conversation
                """ + (current ? " FOR UPDATE" : "")).bind("id", ArticleAiStore.scopedId(subject, scope, conversation))
                .bind("conversation", conversation).mapValue(String.class).one();
    }

    @Override
    public Mono<String> articleTitle(TrustedActor actor, Target target) {
        var scope = target.scope();
        return read(actor, target, () -> database.sql("""
                SELECT title FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("article", target.articleId())
                .mapValue(String.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))));
    }

    @Override
    public Mono<ConversationList.Page> publicPage(TrustedActor actor, ArticleChatDirectory.Page query) {
        return read(actor, query.target(), () -> directory.page(actor.principal().subjectId(), query));
    }

    @Override
    public Mono<ConversationList.Window> publicWindow(TrustedActor actor, ArticleChatDirectory.Window query) {
        return read(actor, query.target(), () -> directory.window(actor.principal().subjectId(), query));
    }

    private Mono<Void> insertPreparation(String key, Instant expiry, Supplier<String> payload) {
        long now = clock.instant().toEpochMilli();
        return Mono.fromCallable(payload::get).subscribeOn(Schedulers.boundedElastic())
                .flatMap(encoded -> preparations.savePreparation(key, expiry.toEpochMilli(), encoded, now));
    }

    private <T> Mono<T> read(TrustedActor actor, Target target, Supplier<Mono<T>> work) {
        return read(actor, target, (principal, snapshot) -> work.get());
    }

    private <T> Mono<T> read(TrustedActor actor, Target target, BiFunction<Principal, WorkspaceSnapshot, Mono<T>> work) {
        return transactions.readOnly(() -> snapshotPrincipal(actor)
                .flatMap(principal -> workspaces.displaySnapshot(principal, target.scope())
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                        .flatMap(snapshot -> access.requireReadInSnapshot(principal, target, snapshot)
                                .thenReturn(reactor.util.function.Tuples.of(principal, snapshot))))
                .onErrorMap(PlatformException.class, denied -> new ArticleFailure(NOT_FOUND))
                .flatMap(current -> work.apply(current.getT1(), current.getT2())));
    }

    private Mono<Principal> snapshotPrincipal(TrustedActor actor) {
        return identities.findExecutionActorInSnapshot(actor.principal().subjectId()).map(current -> current.actor().principal())
                .filter(actor.principal()::equals).switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)));
    }

    private <T> Mono<T> write(TrustedActor actor, Function<Principal, Mono<T>> work) {
        return transactions.required(() -> identities.requireCurrentExecutionActor(actor.principal().subjectId())
                .map(current -> current.actor().principal()).filter(actor.principal()::equals)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED))).flatMap(work));
    }

    private Mono<Row> operation(String subject, Scope scope, String key, boolean lock) {
        return rows(scoped(subject, scope, SELECT + " AND id = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", ArticleAiStore.scopedId(subject, scope, key))).next();
    }

    private Mono<Row> insert(String subject, String key, String digest, Plan plan) {
        Target target = plan.request().target();
        return Mono.fromCallable(() -> ArticleAiStore.encodePlan(plan)).subscribeOn(Schedulers.boundedElastic()).flatMap(encoded ->
                scoped(subject, target.scope(), """
                        INSERT INTO arte_article_ai_operation (id, tenant_id, workspace_id, subject_id, article_id, operation_key,
                            request_digest, plan_json, created_at)
                        VALUES (:id, :tenant, :space, :subject, :article, :key, :digest, :plan, :created)
                        """).bind("id", ArticleAiStore.scopedId(subject, target.scope(), key)).bind("article", target.articleId())
                        .bind("key", key).bind("digest", digest).bind("plan", encoded).bind("created", clock.instant())
                        .fetch().rowsUpdated().filter(updated -> updated == 1)
                        .switchIfEmpty(Mono.error(() -> new IllegalStateException("Article AI operation registration failed")))
                        .thenReturn(new Row(key, digest, plan, null, null)));
    }

    private static Flux<Row> rows(DatabaseClient.GenericExecuteSpec query) {
        return query.map((row, metadata) -> new StoredOperation(row.get("operation_key", String.class), row.get("request_digest", String.class),
                        row.get("plan_json", String.class), row.get("invocation_id", String.class), row.get("accepted_at", Instant.class)))
                .all().publishOn(Schedulers.boundedElastic()).map(stored ->
                        new Row(stored.key(), stored.digest(), ArticleAiStore.decodePlan(stored.plan()), stored.invocation(), stored.acceptedAt()));
    }

    private DatabaseClient.GenericExecuteSpec scoped(String subject, Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("subject", subject);
    }

    private static void requireDigest(String actual, String expected) {
        if (!actual.equals(expected)) throw new ArticleFailure(IDEMPOTENCY_CONFLICT);
    }

    private static IllegalStateException acceptanceMismatch() {
        return new IllegalStateException("Article AI acceptance mismatch");
    }

    /**
     * 文章 AI 操作及其尚未解码的固定计划。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 03:48 ✾
     */
    private record StoredOperation(String key, String digest, String plan, String invocation, Instant acceptedAt) {
    }
}
