package com.arte.article.application;

import com.arte.article.api.ArticleCommandService;
import com.arte.article.contract.*;
import com.arte.article.contract.ArticleContracts.*;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleWriting.*;
import com.arte.article.infrastructure.ArticleCanvasStore;
import com.arte.article.infrastructure.ArticleDeliveryStore;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleDocumentStore.Head;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.application.platform.CurrentPrincipalResolver;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 处理文章正文、修订、检查点和私有草稿。
 */
public final class ArticleWritingService implements ArticleCommandService {

    private final ArticleDocumentStore store;
    private final ArticleDocumentCodec codec;
    private final ArticleResourceAccess resources;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final ResourceRegistrationService registration;
    private final SynchronousTransactionRunner tx;
    private final DefaultCommandExecutor commands;
    private final CommandReceiptStore receipts;
    private final SynchronousOutboxStore outbox;
    private final AuditSink audit;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final ArticleSharingService sharing;
    private final ArticleAttachmentService attachments;
    private final ArticleDeliveryStore deliveries;
    private final ArticleCanvasStore canvases;
    private final ArticleFeedCursor cursors = new ArticleFeedCursor();
    private final ArticleFeedCursor folderCursors = new ArticleFeedCursor();

    public ArticleWritingService(ArticleDocumentStore store, ArticleDocumentCodec codec, ArticleResourceAccess resources,
                                 AuthorizationService authorization, WorkspaceWriteGuard guard,
                                 ResourceRegistrationService registration, SynchronousTransactionRunner tx,
                                 IdentityProvider identities, CommandReceiptStore receipts, SynchronousOutboxStore outbox,
                                 AuditSink audit, PlatformIdGenerator ids, Clock clock) {
        this(store, codec, resources, authorization, guard, registration, tx, identities, receipts, outbox, audit, ids, clock, null);
    }

    public ArticleWritingService(ArticleDocumentStore store, ArticleDocumentCodec codec, ArticleResourceAccess resources,
                                 AuthorizationService authorization, WorkspaceWriteGuard guard,
                                 ResourceRegistrationService registration, SynchronousTransactionRunner tx,
                                 IdentityProvider identities, CommandReceiptStore receipts, SynchronousOutboxStore outbox,
                                 AuditSink audit, PlatformIdGenerator ids, Clock clock, ArticleSharingService sharing) {
        this(store, codec, resources, authorization, guard, registration, tx, identities, receipts, outbox,
                audit, ids, clock, sharing, null, null);
    }

    public ArticleWritingService(ArticleDocumentStore store, ArticleDocumentCodec codec, ArticleResourceAccess resources,
                                 AuthorizationService authorization, WorkspaceWriteGuard guard,
                                 ResourceRegistrationService registration, SynchronousTransactionRunner tx,
                                 IdentityProvider identities, CommandReceiptStore receipts, SynchronousOutboxStore outbox,
                                 AuditSink audit, PlatformIdGenerator ids, Clock clock, ArticleSharingService sharing,
                                 ArticleAttachmentService attachments, ArticleDeliveryStore deliveries) {
        this(store, codec, resources, authorization, guard, registration, tx, identities, receipts, outbox,
                audit, ids, clock, sharing, attachments, deliveries, null);
    }

    public ArticleWritingService(ArticleDocumentStore store, ArticleDocumentCodec codec, ArticleResourceAccess resources,
                                 AuthorizationService authorization, WorkspaceWriteGuard guard,
                                 ResourceRegistrationService registration, SynchronousTransactionRunner tx,
                                 IdentityProvider identities, CommandReceiptStore receipts, SynchronousOutboxStore outbox,
                                 AuditSink audit, PlatformIdGenerator ids, Clock clock, ArticleSharingService sharing,
                                 ArticleAttachmentService attachments, ArticleDeliveryStore deliveries, ArticleCanvasStore canvases) {
        this.attachments = attachments;
        this.deliveries = deliveries;
        this.canvases = canvases;
        this.store = store;
        this.codec = codec;
        this.resources = resources;
        this.authorization = authorization;
        this.guard = guard;
        this.registration = registration;
        this.tx = tx;
        this.receipts = receipts;
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.sharing = sharing;
        this.commands = new DefaultCommandExecutor(tx, new CurrentPrincipalResolver(identities), receipts, ids, clock);
    }

    @Override
    public CommandReceipt<SaveReceipt> create(TrustedActor actor, Create input) {
        ArticleDocumentCodec.Document content = codec.validate(input.document());
        Scope scope = input.scope();
        ArrayList<AccessRequest> gates = new ArrayList<AccessRequest>();
        gates.add(new AccessRequest(scope, new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId()),
                ARTICLE_CREATE, "article-create"));
        if (input.folderId() != null) {
            ResourceRef folder = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, input.folderId());
            gates.add(new AccessRequest(scope, folder, ARTICLE_FOLDER_READ, "article-create"));
            gates.add(new AccessRequest(scope, folder, ARTICLE_FOLDER_EDIT, "article-create"));
        }
        return tx.required(() -> guard.inCurrentTransaction(actor, gates, () -> commands.execute(actor, input.meta(),
                scope(scope), "article:create", ArticleWriting.SAVE_RESULT_SCHEMA, SaveReceipt.class,
                input.sharingConfirmation() == null ? java.util.Arrays.asList(input.folderId(), input.title(), content.digest())
                        : java.util.Arrays.asList(input.folderId(), input.title(), content.digest(), input.sharingConfirmation()), () -> {
                },
                value -> requireCurrentRead(actor, new Target(scope, value.articleId())),
                operation -> {
                    if (sharing != null && input.folderId() != null) {
                        sharing.verifyJoin(actor, input.scope(), ARTICLE_FOLDER, input.folderId(), input.sharingConfirmation());
                    }
                    Target target = new Target(scope, ids.nextId());
                    Instant now = PlatformTimes.businessNow(clock);
                    store.create(target, input.title(), subject(actor), input.folderId(), now);
                    store.addRevision(target, 1, input.title(), new Metadata("", null), subject(actor), "CREATE", null, content, now);
                    registration.registerCreated(actor, resources.findCurrent(ref(target)).orElseThrow(),
                            new CommandMeta(operation, input.meta().traceId()));
                    if (sharing != null) {
                        sharing.articleCreated(actor, target, input.folderId());
                    }
                    bind(actor, target, content, null, 1, 0, null, null);
                    event(actor, target, 1, 1, operation, "article:create", now);
                    return result(new SaveReceipt(target.articleId(), 1, 1, content.digest(), false), 1);
                })));
    }

    @Override
    public CommandReceipt<SaveReceipt> save(TrustedActor actor, Save input) {
        ArticleDocumentCodec.Document content = codec.validate(input.document());
        Target target = new Target(input.scope(), input.articleId());
        return write(actor, input.meta(), target, "article:save", ArticleWriting.SAVE_RESULT_SCHEMA, SaveReceipt.class,
                List.of(input.title(), Long.toString(input.expectedVersion()), input.reason().name(), content.digest()),
                value -> {
                }, operation -> saveRevision(actor, target, input.expectedVersion(), input.title(),
                        null, content, input.reason().name(), null, false, operation));
    }

    public CommandReceipt<SaveReceipt> updateMetadata(TrustedActor actor, CommandMeta meta, Target target,
                                                      long expected, String title, Metadata metadata) {
        checkedTitle(title);
        ArticleContracts.version(expected);
        Objects.requireNonNull(metadata);
        List<String> fields = new ArrayList<>(java.util.Arrays.asList(Long.toString(expected), title, metadata.summary(),
                metadata.cover(), metadata.articleType()));
        if (metadata.coverAttachmentId() != null) {
            fields.add(metadata.coverAttachmentId());
        }
        return write(actor, meta, target, "article:metadata", ArticleWriting.SAVE_RESULT_SCHEMA, SaveReceipt.class,
                fields,
                value -> {
                }, operation -> {
                    Head head = current(target);
                    ArticleReadData.RevisionData prior = revisionData(target, head.view().revisionNo());
                    return saveRevision(actor, target, expected, title, metadata,
                            document(prior), "METADATA", null, false, operation);
                });
    }

    public CommandReceipt<SaveReceipt> restore(TrustedActor actor, CommandMeta meta, Target target,
                                               long expected, long source) {
        ArticleContracts.version(expected);
        ArticleContracts.version(source);
        return write(actor, meta, target, "article:revision:restore", ArticleWriting.SAVE_RESULT_SCHEMA, SaveReceipt.class,
                List.of(Long.toString(expected), Long.toString(source)), value -> {
                }, operation -> {
                    ArticleReadData.RevisionData prior = revisionData(target, source);
                    return saveRevision(actor, target, expected, prior.view().summary().title(), prior.view().metadata(),
                            document(prior), "RESTORE", source, true, operation);
                });
    }

    public CommandReceipt<Checkpoint> checkpoint(TrustedActor actor, CommandMeta meta, Target target,
                                                 long revisionNo, String name) {
        ArticleContracts.version(revisionNo);
        if (name == null || name.isBlank() || name.length() > 100) {
            throw new IllegalArgumentException("invalid checkpoint name");
        }
        return write(actor, meta, target, "article:revision:checkpoint", ArticleWriting.CHECKPOINT_RESULT_SCHEMA, Checkpoint.class,
                List.of(Long.toString(revisionNo), name), value -> {
                }, operation -> {
                    revisionData(target, revisionNo);
                    String id = ids.nextId();
                    Instant now = PlatformTimes.businessNow(clock);
                    store.checkpoint(target, id, revisionNo, name, subject(actor), now);
                    audit.append(new AuditEntry(ids.nextId(), subject(actor), scope(target.scope()),
                            "article:revision:checkpoint", operation, "", now));
                    return result(new Checkpoint(target.articleId(), id, revisionNo, name), 0);
                });
    }

    public CommandReceipt<DraftReceipt> createDraft(TrustedActor actor, CommandMeta meta, Target target,
                                                    String instance, long baseVersion, long baseRevision,
                                                    DocumentInput document) {
        com.arte.core.utils.platform.PlatformChecks.id(instance, "editorInstance");
        ArticleContracts.version(baseVersion);
        ArticleContracts.version(baseRevision);
        ArticleDocumentCodec.Document content = codec.validate(document);
        return write(actor, meta, target, "article:draft:create", ArticleWriting.DRAFT_RESULT_SCHEMA, DraftReceipt.class,
                List.of(instance, Long.toString(baseVersion), Long.toString(baseRevision), content.digest()),
                value -> ownDraft(actor, target, value.draftId(), true), operation -> {
                    Summary head = current(target).view();
                    if (head.articleVersion() != baseVersion || head.revisionNo() != baseRevision) {
                        throw new ArticleFailure(VERSION_CONFLICT);
                    }
                    String id = ids.nextId();
                    store.createDraft(target, id, subject(actor), instance, baseVersion, baseRevision, content,
                            PlatformTimes.businessNow(clock));
                    bind(actor, target, content, id, 0, baseRevision, null, null);
                    return result(new DraftReceipt(target.articleId(), id, 0, baseVersion, baseRevision, "EDITING"), 0);
                });
    }

    public CommandReceipt<DraftReceipt> syncDraft(TrustedActor actor, SyncDraft input) {
        Target target = new Target(input.scope(), input.articleId());
        ArticleDocumentCodec.Document content = codec.validate(input.document());
        return write(actor, input.meta(), target, "article:draft:save", ArticleWriting.DRAFT_RESULT_SCHEMA, DraftReceipt.class,
                List.of(input.draftId(), input.editorInstance(), Long.toString(input.expectedDraftRevision()),
                        Long.toString(input.baseArticleVersion()), Long.toString(input.baseRevision()), content.digest()),
                value -> ownDraft(actor, target, value.draftId(), true), operation -> {
                    DraftReceipt draft = ownDraft(actor, target, input.draftId(), true).draft();
                    if (draft.baseArticleVersion() != input.baseArticleVersion() || draft.baseRevision() != input.baseRevision()
                            || !store.saveDraft(target, input.draftId(), subject(actor), input.editorInstance(),
                            input.expectedDraftRevision(), content, PlatformTimes.businessNow(clock))) {
                        throw new ArticleFailure(DRAFT_CONFLICT);
                    }
                    long next = increment(input.expectedDraftRevision());
                    bind(actor, target, content, input.draftId(), next, draft.baseRevision(), input.draftId(), input.expectedDraftRevision());
                    return result(new DraftReceipt(target.articleId(), draft.draftId(), next, draft.baseArticleVersion(),
                            draft.baseRevision(), "EDITING"), next);
                });
    }

    public CommandReceipt<DraftReceipt> discardDraft(TrustedActor actor, CommandMeta meta, Target target,
                                                     String draftId, long expectedDraftRevision) {
        ArticleContracts.version(expectedDraftRevision);
        ArticleContracts.resourceId(draftId);
        return write(actor, meta, target, "article:draft:discard", ArticleWriting.DRAFT_RESULT_SCHEMA, DraftReceipt.class,
                List.of(draftId, Long.toString(expectedDraftRevision)),
                value -> ownDraft(actor, target, value.draftId(), true), operation -> {
                    DraftReceipt draft = ownDraft(actor, target, draftId, true).draft();
                    finishDraft(actor, target, draftId, expectedDraftRevision, "DISCARDED");
                    long next = increment(expectedDraftRevision);
                    return result(new DraftReceipt(target.articleId(), draftId, next, draft.baseArticleVersion(),
                            draft.baseRevision(), "DISCARDED"), next);
                });
    }

    public CommandReceipt<SaveReceipt> commitDraft(TrustedActor actor, CommandMeta meta, Target target, String draftId,
                                                   long expectedDraftRevision, long expectedArticleVersion) {
        ArticleContracts.resourceId(draftId);
        ArticleContracts.version(expectedDraftRevision);
        ArticleContracts.version(expectedArticleVersion);
        return write(actor, meta, target, "article:draft:commit", ArticleWriting.SAVE_RESULT_SCHEMA, SaveReceipt.class,
                List.of(draftId, Long.toString(expectedDraftRevision), Long.toString(expectedArticleVersion)),
                value -> ownDraft(actor, target, draftId, true), operation -> {
                    Draft draft = ownDraft(actor, target, draftId, true);
                    if (draft.draft().baseArticleVersion() != expectedArticleVersion) {
                        throw new ArticleFailure(VERSION_CONFLICT);
                    }
                    Summary head = current(target).view();
                    DefaultCommandExecutor.Result<SaveReceipt> saved = saveRevision(actor, target, expectedArticleVersion, head.title(), null,
                            codec.validate(draft.document()), "DRAFT_COMMIT", draft.draft().baseRevision(), false, operation,
                            draftId, expectedDraftRevision);
                    finishDraft(actor, target, draftId, expectedDraftRevision, "COMMITTED");
                    return saved;
                });
    }

    public Detail get(TrustedActor actor, Target target) {
        return tx.readOnly(() -> detail(actor, target));
    }

    /**
     * 在调用方已建立的文章事务中读取，不另开展示快照。
     */
    Detail getInCurrentTransaction(TrustedActor actor, Target target) {
        tx.requireActive();
        return detail(actor, target);
    }

    public Detail locate(TrustedActor actor, String articleId) {
        ArticleContracts.resourceId(articleId);
        return tx.readOnly(() -> {
            Head head = store.locate(articleId).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            return detail(actor, new Target(head.view().scope(), articleId));
        });
    }

    public Feed list(TrustedActor actor, HomeQuery query) {
        return list(actor, query, FeedView.ALL, null);
    }

    public Feed list(TrustedActor actor, HomeQuery query, FeedView view, String tag) {
        return list(actor, query, view, tag, null);
    }

    public Feed list(TrustedActor actor, HomeQuery query, FeedView view, String tag,
                     com.arte.article.contract.ArticleSearch.TagSelection selection) {
        return tx.readOnly(() -> {
            ArticleTagAdapter.requireFilter(store, authorization, actor, selection);
            List<String> fields = new ArrayList<>(List.of(subject(actor), view.name(), Objects.toString(tag, "")));
            ArticleTagAdapter.appendFilterIdentity(fields, selection);
            String cursorSubject = DefaultCommandExecutor.digest(fields);
            ArticleReadData.Cursor cursor = cursors.decode(query.cursor(), cursorSubject, query.workspaceFilters());
            ArrayList<Summary> items = new ArrayList<Summary>();
            for (int batch = 0; batch < 10; batch++) {
                List<ArticleDocumentStore.FeedRow> rows = store.candidates(query.workspaceFilters(), cursor, 100, view, subject(actor), tag, selection);
                List<AccessDecision> decisions = authorization.batchCheck(actor, rows.stream()
                        .map(row -> request(new Target(row.head().view().scope(), row.head().view().articleId()), ARTICLE_READ)).toList());
                for (int i = 0; i < rows.size(); i++) {
                    Summary summary = rows.get(i).head().view();
                    cursor = new ArticleReadData.Cursor(rows.get(i).orderTime(), summary.articleId());
                    if (decisions.get(i).allowed()) {
                        items.add(summary);
                    }
                    if (items.size() == query.limit()) {
                        String next = i + 1 < rows.size() || rows.size() == 100
                                ? cursors.encode(cursor, cursorSubject, query.workspaceFilters()) : null;
                        return new Feed(store.withMetadata(items), next);
                    }
                }
                if (rows.size() < 100) {
                    return new Feed(store.withMetadata(items), null);
                }
            }
            return new Feed(store.withMetadata(items), cursors.encode(cursor, cursorSubject, query.workspaceFilters()));
        });
    }

    public FolderOptions creationFolders(TrustedActor actor, Scope scope, String next) {
        return destinationFolders(actor, scope, next, true);
    }

    public FolderOptions destinationFolders(TrustedActor actor, Scope scope, String next, boolean creating) {
        Objects.requireNonNull(scope);
        return tx.readOnly(() -> {
            if (!authorization.check(actor, new AccessRequest(scope,
                            new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId()),
                            creating ? ARTICLE_CREATE : WORKSPACE_READ, "article-destination"))
                    .allowed()) {
                throw new ArticleFailure(ACCESS_DENIED);
            }
            List<Scope> filters = List.of(scope);
            String subject = (creating ? "create:" : "move:") + subject(actor);
            ArticleReadData.Cursor cursor = folderCursors.decode(next, subject, filters);
            String after = cursor == null ? "" : cursor.articleId();
            ArrayList<FolderOption> items = new ArrayList<FolderOption>();
            for (int batch = 0; batch < 5; batch++) {
                List<FolderOption> rows = store.folderCandidates(scope, after, 50);
                if (rows.isEmpty()) {
                    return new FolderOptions(items, null);
                }
                ArrayList<AccessRequest> checks = new ArrayList<AccessRequest>(rows.size() * 2);
                for (FolderOption folder : rows) {
                    ResourceRef ref = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, folder.id());
                    checks.add(new AccessRequest(scope, ref, ARTICLE_FOLDER_READ, "article-create"));
                    checks.add(new AccessRequest(scope, ref, ARTICLE_FOLDER_EDIT, "article-create"));
                }
                List<AccessDecision> decisions = authorization.batchCheck(actor, checks);
                for (int i = 0; i < rows.size(); i++) {
                    after = rows.get(i).id();
                    if (decisions.get(i * 2).allowed() && decisions.get(i * 2 + 1).allowed()) {
                        items.add(rows.get(i));
                    }
                    if (items.size() == 30) {
                        String cursorValue = i + 1 < rows.size() || rows.size() == 50
                                ? folderCursors.encode(new ArticleReadData.Cursor(Instant.EPOCH, after), subject, filters)
                                : null;
                        return new FolderOptions(items, cursorValue);
                    }
                }
                if (rows.size() < 50) {
                    return new FolderOptions(items, null);
                }
            }
            return new FolderOptions(items,
                    folderCursors.encode(new ArticleReadData.Cursor(Instant.EPOCH, after), subject, filters));
        });
    }

    public List<RevisionSummary> history(TrustedActor actor, Target target, Long before) {
        return tx.readOnly(() -> {
            requireRead(actor, target);
            return store.history(target, before == null ? Long.MAX_VALUE : before, 50);
        });
    }

    public Revision revision(TrustedActor actor, Target target, long version) {
        return tx.readOnly(() -> {
            requireRead(actor, target);
            return revisionData(target, version).view();
        });
    }

    public Draft draft(TrustedActor actor, Target target, String draftId) {
        return tx.readOnly(() -> draftInCurrentTransaction(actor, target, draftId));
    }

    /**
     * 在同一快照中读取本人文章草稿及其固定基准。
     */
    Draft draftInCurrentTransaction(TrustedActor actor, Target target, String draftId) {
        tx.requireActive();
        requireRead(actor, target);
        return ownDraft(actor, target, draftId, false);
    }

    public List<DraftSummary> drafts(TrustedActor actor, Target target) {
        return tx.readOnly(() -> {
            requireRead(actor, target);
            return store.drafts(target, subject(actor));
        });
    }

    public CommandReceipt<?> receipt(TrustedActor actor, Scope scope, String type, String key) {
        requireReceiptType(type);
        return tx.readOnly(() -> {
            StoredCommandReceipt stored = receipts.find(new CommandIdentity(subject(actor), scope(scope), type, key))
                    .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            Object value = stored.receipt().value();
            if (value instanceof SaveReceipt saved) {
                requireRead(actor, new Target(scope, saved.articleId()));
            } else if (value instanceof DraftReceipt draft) {
                Target target = new Target(scope, draft.articleId());
                requireRead(actor, target);
                ownDraft(actor, target, draft.draftId(), false);
            } else if (value instanceof Checkpoint checkpoint) {
                requireRead(actor, new Target(scope, checkpoint.articleId()));
            } else if (value instanceof ArticleEditPlan.Applied applied && scope.equals(applied.target().scope())) {
                requireRead(actor, applied.target());
                if (applied.draftId() != null) {
                    ownDraft(actor, applied.target(), applied.draftId(), false);
                }
            } else {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
            return stored.receipt();
        });
    }

    public static void requireReceiptType(String type) {
        if (!List.of("article:create", "article:save", "article:metadata", "article:revision:restore",
                "article:revision:checkpoint", "article:draft:create", "article:draft:save", "article:draft:commit",
                "article:draft:discard", ArticleEditPlan.COMMAND).contains(type)) {
            throw new IllegalArgumentException("unknown command type");
        }
    }

    private Detail detail(TrustedActor actor, Target target) {
        requireRead(actor, target);
        Head head = store.head(target.scope().tenantId(), target.articleId(), false)
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        Summary view = head.view();
        ArticleReadData.RevisionData revision = revisionData(target, view.revisionNo());
        List<AccessDecision> permissions = authorization.batchCheck(actor, List.of(request(target, ARTICLE_EDIT),
                request(target, ARTICLE_COMMENT), request(target, ARTICLE_SHARE), request(target, RESOURCE_ACCESS_MANAGE),
                request(target, ARTICLE_EXPORT), request(target, ARTICLE_DELETE)));
        boolean editable = permissions.get(0).allowed();
        boolean commentable = permissions.get(1).allowed();
        boolean fullControl = editable && commentable && permissions.get(2).allowed() && permissions.get(3).allowed()
                && permissions.get(5).allowed();
        return new Detail(view.withMetadata(revision.view().metadata()), revision.view().metadata(), revision.view().document(),
                revision.characterCount(), editable, commentable, permissions.get(2).allowed() || permissions.get(3).allowed(),
                permissions.get(4).allowed(), head.createdAt(), fullControl, null, null);
    }

    private <T> CommandReceipt<T> write(TrustedActor actor, CommandMeta meta, Target target, String type, String schema,
                                        Class<T> valueType, List<String> fields, Consumer<T> checkReplay,
                                        Function<String, DefaultCommandExecutor.Result<T>> work) {
        ArrayList<String> digestFields = new ArrayList<String>();
        digestFields.add(target.articleId());
        digestFields.addAll(fields);
        return tx.required(() -> guard.inCurrentTransaction(actor,
                List.of(request(target, ARTICLE_READ), request(target, ARTICLE_EDIT)),
                () -> commands.execute(actor, meta, scope(target.scope()), type, schema, valueType, digestFields,
                        () -> {
                        }, checkReplay, work)));
    }

    private DefaultCommandExecutor.Result<SaveReceipt> saveRevision(TrustedActor actor, Target target, long expected,
                                                                    String title, Metadata metadata,
                                                                    ArticleDocumentCodec.Document content, String origin,
                                                                    Long sourceRevision, boolean force, String operation) {
        return saveRevision(actor, target, expected, title, metadata, content, origin, sourceRevision, force, operation,
                null, null);
    }

    private DefaultCommandExecutor.Result<SaveReceipt> saveRevision(TrustedActor actor, Target target, long expected,
                                                                    String title, Metadata metadata,
                                                                    ArticleDocumentCodec.Document content, String origin,
                                                                    Long sourceRevision, boolean force, String operation,
                                                                    String draftId, Long draftVersion) {
        Summary head = current(target).view();
        if (head.articleVersion() != expected) {
            throw new ArticleFailure(VERSION_CONFLICT);
        }
        ArticleReadData.RevisionData previous = revisionData(target, head.revisionNo());
        if (metadata == null) {
            metadata = previous.view().metadata();
        }
        if (!force && previous.digest().equals(content.digest()) && head.title().equals(title)
                && previous.view().metadata().equals(metadata)) {
            return result(new SaveReceipt(target.articleId(), expected, head.revisionNo(), content.digest(), true), expected);
        }
        long version = increment(expected);
        long revision = increment(head.revisionNo());
        Instant now = PlatformTimes.notBefore(clock, head.updatedAt());
        if (!store.advance(target, expected, revision, title, subject(actor), now)) {
            throw new ArticleFailure(VERSION_CONFLICT);
        }
        store.addRevision(target, revision, title, metadata, subject(actor), origin, sourceRevision, content, now);
        long inherited = "RESTORE".equals(origin) && sourceRevision != null ? sourceRevision : head.revisionNo();
        bind(actor, target, content, null, revision, inherited, draftId, draftVersion);
        if (metadata.coverAttachmentId() != null) {
            if (attachments == null) {
                throw new ArticleFailure(CAPABILITY_NOT_READY);
            }
            attachments.bindCover(actor, target, revision, metadata.coverAttachmentId(), target, inherited);
        }
        event(actor, target, version, revision, operation, "article:save", now);
        return result(new SaveReceipt(target.articleId(), version, revision, content.digest(), false), version);
    }

    private void bind(TrustedActor actor, Target target, ArticleDocumentCodec.Document content, String draft,
                      long version, long inheritedRevision, String inheritedDraft, Long inheritedDraftVersion) {
        if (attachments != null) {
            attachments.bind(actor, target, content, draft, version, inheritedRevision, inheritedDraft, inheritedDraftVersion);
        }
        ArticleCanvasDocument.bind(canvases, target, content, draft, version, inheritedRevision, inheritedDraft, inheritedDraftVersion);
    }

    void saveCanvasFormal(TrustedActor actor, Target target, Summary head, ArticleDocumentCodec.Document content, String operation) {
        saveRevision(actor, target, head.articleVersion(), head.title(), null, content, "CANVAS_SAVE", null, false, operation);
    }

    void saveCanvasDraft(TrustedActor actor, Target target, Draft draft, ArticleDocumentCodec.Document content) {
        DraftReceipt head = draft.draft();
        if (!store.saveDraft(target, head.draftId(), subject(actor), draft.editorInstance(), head.draftRevision(),
                content, PlatformTimes.businessNow(clock))) throw new ArticleFailure(DRAFT_CONFLICT);
        bind(actor, target, content, head.draftId(), increment(head.draftRevision()), head.baseRevision(), head.draftId(), head.draftRevision());
    }

    private void event(TrustedActor actor, Target target, long version, long revision, String operation,
                       String action, Instant now) {
        if (deliveries != null) {
            deliveries.enqueue(target, revision, now);
        }
        outbox.append(new ArticleRevisionCommitted(target.scope(), target.articleId(), version, revision)
                .toPublicEvent(ids.nextId(), now));
        audit.append(new AuditEntry(ids.nextId(), subject(actor), scope(target.scope()), action, operation, "", now));
    }

    private void finishDraft(TrustedActor actor, Target target, String draftId, long expected, String state) {
        increment(expected);
        if (!store.finishDraft(target, draftId, subject(actor), expected, state, PlatformTimes.businessNow(clock))) {
            throw new ArticleFailure(DRAFT_CONFLICT);
        }
    }

    private Draft ownDraft(TrustedActor actor, Target target, String draftId, boolean lock) {
        ArticleContracts.resourceId(draftId);
        return store.draft(target, draftId, subject(actor), lock).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private ArticleReadData.RevisionData revisionData(Target target, long revision) {
        return store.revision(target, revision).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private static ArticleDocumentCodec.Document document(ArticleReadData.RevisionData prior) {
        return new ArticleDocumentCodec.Document(prior.view().document().canonicalJson(), prior.digest(), prior.plainText(),
                prior.view().document().schemaVersion());
    }

    private Head current(Target target) {
        return store.head(target.scope().tenantId(), target.articleId(), true)
                .filter(head -> head.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private void requireRead(TrustedActor actor, Target target) {
        AccessDecision result = authorization.check(actor, request(target, ARTICLE_READ));
        if (!result.allowed()) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    private void requireCurrentRead(TrustedActor actor, Target target) {
        authorization.requireInCurrentTransaction(actor, request(target, ARTICLE_READ));
    }

    private static AccessRequest request(Target target, Action action) {
        return new AccessRequest(target.scope(), ref(target), action, "article-writing");
    }

    private static ResourceRef ref(Target target) {
        return new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
    }

    private static CommandScope scope(Scope scope) {
        return new CommandScope(scope.tenantId(), scope.workspaceId());
    }

    private static String subject(TrustedActor actor) {
        return actor.principal().subjectId();
    }

    private static long increment(long value) {
        long next = value + 1;
        ArticleContracts.version(next);
        return next;
    }

    private static void checkedTitle(String title) {
        if (title == null || title.length() > 500) {
            throw new IllegalArgumentException("invalid article title");
        }
    }

    private static <T> DefaultCommandExecutor.Result<T> result(T value, long version) {
        return new DefaultCommandExecutor.Result<>(value, version);
    }
}
