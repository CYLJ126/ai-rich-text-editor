package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleRevisionCommitted;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleDeliveryStore;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleOrganizationStore;
import com.arte.article.infrastructure.ArticleOrganizationStore.CatalogCandidate;
import com.arte.article.infrastructure.ArticleOrganizationStore.FolderRow;
import com.arte.article.infrastructure.ArticleOrganizationStore.Relation;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceAccessService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.workspace.WorkspaceMembershipStore;
import com.arte.core.utils.platform.PlatformChecks;

import java.text.Normalizer;
import java.time.Instant;
import java.util.*;

import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.article.contract.ArticleOrganization.*;
import static com.arte.article.contract.ArticleWriting.SAVE_RESULT_SCHEMA;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 管理目录位置、文章标签、个人收藏和访问限制。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 22:40 ✾
 */
public final class ArticleOrganizationService {

    private static final int MAX_DEPTH = 32;
    private static final int BATCH = 100;
    private static final int CATALOG_BATCHES = 5;
    private final ArticleOrganizationStore store;
    private final ArticleJdbcStore articles;
    private final ArticleResourceAccess descriptors;
    private final AuthorizationService authorization;
    private final ResourceRegistrationService registration;
    private final ResourceAccessService acl;
    private final ContainerGrantService grants;
    private final WorkspaceMembershipStore members;
    private final ArticleSharingService sharing;
    private final ArticleOrganizationCommands commands;
    private final PublicTransactionRunner transactions;
    private final ArticleDocumentCodec codec;
    private final PublicOutboxStore outbox;
    private final ArticleAttachmentService attachments;
    private final ArticleDeliveryStore deliveries;
    private final ArticleGovernanceStore governance;
    private final ArticleFeedCursor catalogCursors = new ArticleFeedCursor();

    public ArticleOrganizationService(ArticleOrganizationStore store, ArticleJdbcStore articles, ArticleResourceAccess descriptors,
                                      AuthorizationService authorization, ResourceRegistrationService registration, ResourceAccessService acl,
                                      ContainerGrantService grants, WorkspaceMembershipStore members, ArticleSharingService sharing,
                                      ArticleOrganizationCommands commands, PublicTransactionRunner transactions,
                                      ArticleDocumentCodec codec, PublicOutboxStore outbox) {
        this(store, articles, descriptors, authorization, registration, acl, grants, members, sharing, commands,
                transactions, codec, outbox, null, null);
    }

    public ArticleOrganizationService(ArticleOrganizationStore store, ArticleJdbcStore articles, ArticleResourceAccess descriptors,
                                      AuthorizationService authorization, ResourceRegistrationService registration, ResourceAccessService acl,
                                      ContainerGrantService grants, WorkspaceMembershipStore members, ArticleSharingService sharing,
                                      ArticleOrganizationCommands commands, PublicTransactionRunner transactions,
                                      ArticleDocumentCodec codec, PublicOutboxStore outbox,
                                      ArticleAttachmentService attachments, ArticleDeliveryStore deliveries) {
        this(store, articles, descriptors, authorization, registration, acl, grants, members, sharing, commands,
                transactions, codec, outbox, attachments, deliveries, null);
    }

    public ArticleOrganizationService(ArticleOrganizationStore store, ArticleJdbcStore articles, ArticleResourceAccess descriptors,
                                      AuthorizationService authorization, ResourceRegistrationService registration, ResourceAccessService acl,
                                      ContainerGrantService grants, WorkspaceMembershipStore members, ArticleSharingService sharing,
                                      ArticleOrganizationCommands commands, PublicTransactionRunner transactions,
                                      ArticleDocumentCodec codec, PublicOutboxStore outbox,
                                      ArticleAttachmentService attachments, ArticleDeliveryStore deliveries, ArticleGovernanceStore governance) {
        this.attachments = attachments;
        this.deliveries = deliveries;
        this.governance = governance;
        this.store = store;
        this.articles = articles;
        this.descriptors = descriptors;
        this.authorization = authorization;
        this.registration = registration;
        this.acl = acl;
        this.grants = grants;
        this.members = members;
        this.sharing = sharing;
        this.commands = commands;
        this.transactions = transactions;
        this.codec = codec;
        this.outbox = outbox;
    }

    public Folder folder(TrustedActor actor, Scope scope, String id) {
        return transactions.readOnly(() -> {
            requireRead(actor, scope, folderRef(scope, id), ARTICLE_FOLDER_READ);
            Folder result = folder(scope, id, false).view();
            if (result.parentId() != null && !commands.allows(actor, scope, folderRef(scope, result.parentId()), ARTICLE_FOLDER_READ)) {
                return new Folder(scope, id, null, result.name(), result.rank(), result.version());
            }
            return result;
        });
    }

    public FolderContents folderContents(TrustedActor actor, Scope scope, String parent, PageQuery page) {
        return transactions.readOnly(() -> {
            if (parent == null) {
                requireRead(actor, scope, workspace(scope), WORKSPACE_READ);
            } else {
                requireRead(actor, scope, folderRef(scope, parent), ARTICLE_FOLDER_READ);
            }
            List<Folder> visibleFolders = new ArrayList<>();
            List<Summary> visibleArticles = new ArrayList<>();
            long start = (page.current() - 1) * page.size();
            long seen = 0;
            for (long offset = 0; visibleFolders.size() < page.size(); offset += BATCH) {
                List<FolderRow> rows = store.folders(scope, parent, BATCH, offset);
                if (rows.isEmpty()) {
                    break;
                }
                List<AccessDecision> checks = authorization.batchCheck(actor, rows.stream()
                        .map(row -> request(scope, folderRef(scope, row.view().id()), ARTICLE_FOLDER_READ)).toList());
                for (int index = 0; index < rows.size() && visibleFolders.size() < page.size(); index++) {
                    if (checks.get(index).allowed() && seen++ >= start) {
                        visibleFolders.add(rows.get(index).view());
                    }
                }
            }
            seen = 0;
            for (long offset = 0; visibleArticles.size() < page.size(); offset += BATCH) {
                List<Relation> rows = store.folderArticles(scope, parent, BATCH, offset);
                if (rows.isEmpty()) {
                    break;
                }
                List<AccessDecision> checks = authorization.batchCheck(actor, rows.stream()
                        .map(row -> request(scope, article(scope, row.articleId()), ARTICLE_READ)).toList());
                for (int index = 0; index < rows.size() && visibleArticles.size() < page.size(); index++) {
                    if (checks.get(index).allowed() && seen++ >= start) {
                        visibleArticles.add(head(new Target(scope, rows.get(index).articleId()), false).view());
                    }
                }
            }
            return new FolderContents(visibleFolders, articles.withMetadata(visibleArticles));
        });
    }

    public DetachedCatalogPage detachedCatalog(TrustedActor actor, String cursor, int limit) {
        PlatformChecks.require(limit >= 1 && limit <= BATCH, "invalid catalog page size");
        return transactions.readOnly(() -> {
            String subject = actor.principal().subjectId();
            var boundary = catalogCursors.decodeCatalog(cursor, subject);
            boolean articlePhase = boundary.articles();
            String after = boundary.id();
            List<Folder> folders = new ArrayList<>();
            List<Summary> summaries = new ArrayList<>();
            for (int batch = 0; batch < CATALOG_BATCHES; batch++) {
                boolean readingArticles = articlePhase;
                List<CatalogCandidate> candidates = readingArticles
                        ? store.catalogArticles(after, BATCH) : store.catalogFolders(after, BATCH);
                Set<AccessRequest> readable = catalogReadable(actor, candidates.stream()
                        .map(candidate -> catalogItem(candidate, readingArticles)).toList());
                Set<AccessRequest> readableParents = catalogReadable(actor, candidates.stream()
                        .filter(candidate -> candidate.placed() && readable.contains(catalogItem(candidate, readingArticles)))
                        .map(ArticleOrganizationService::catalogParent).distinct().toList());
                for (CatalogCandidate candidate : candidates) {
                    after = candidate.id();
                    if (!readable.contains(catalogItem(candidate, articlePhase))
                            || candidate.placed() && readableParents.contains(catalogParent(candidate))) {
                        continue;
                    }
                    Scope scope = candidate.scope();
                    if (articlePhase) {
                        summaries.add(head(new Target(scope, after), false).view());
                    } else {
                        Folder folder = folder(scope, after, false).view();
                        folders.add(new Folder(scope, after, null, folder.name(), folder.rank(), folder.version()));
                    }
                    if (folders.size() + summaries.size() == limit) {
                        String next = readingArticles && candidate == candidates.getLast() && candidates.size() < BATCH
                                ? null : catalogCursors.encodeCatalog(new ArticleFeedCursor.CatalogCursor(articlePhase, after), subject);
                        return new DetachedCatalogPage(folders, articles.withMetadata(summaries), next);
                    }
                }
                if (candidates.size() < BATCH) {
                    if (articlePhase) {
                        return new DetachedCatalogPage(folders, articles.withMetadata(summaries), null);
                    }
                    articlePhase = true;
                    after = "";
                }
            }
            String next = catalogCursors.encodeCatalog(new ArticleFeedCursor.CatalogCursor(articlePhase, after), subject);
            return new DetachedCatalogPage(folders, articles.withMetadata(summaries), next);
        });
    }

    private static AccessRequest catalogItem(CatalogCandidate candidate, boolean articlePhase) {
        Scope scope = candidate.scope();
        return articlePhase ? request(scope, article(scope, candidate.id()), ARTICLE_READ)
                : request(scope, folderRef(scope, candidate.id()), ARTICLE_FOLDER_READ);
    }

    // A readable parent is already in either the workspace tree or this list's directory subtrees.
    private static AccessRequest catalogParent(CatalogCandidate candidate) {
        Scope scope = candidate.scope();
        return candidate.parentId() == null ? request(scope, workspace(scope), WORKSPACE_READ)
                : request(scope, folderRef(scope, candidate.parentId()), ARTICLE_FOLDER_READ);
    }

    private Set<AccessRequest> catalogReadable(TrustedActor actor, List<AccessRequest> checks) {
        if (checks.isEmpty()) {
            return Set.of();
        }
        List<AccessDecision> decisions = authorization.batchCheck(actor, checks);
        Set<AccessRequest> readable = new HashSet<>();
        for (int i = 0; i < decisions.size(); i++) {
            AccessDecision decision = decisions.get(i);
            if (decision.reason() == AccessReasonEnum.AUTHORITY_UNAVAILABLE) {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
            if (decision.allowed()) {
                readable.add(checks.get(i));
            }
        }
        return readable;
    }

    public FolderContents trashedFolders(TrustedActor actor, Scope scope, PageQuery page) {
        return transactions.readOnly(() -> {
            requireRead(actor, scope, workspace(scope), WORKSPACE_READ);
            List<Folder> visible = new ArrayList<>();
            long start = (page.current() - 1) * page.size();
            long seen = 0;
            for (long offset = 0; visible.size() < page.size(); offset += BATCH) {
                List<FolderRow> rows = store.trashedFolders(scope, BATCH, offset);
                if (rows.isEmpty()) {
                    break;
                }
                List<AccessDecision> checks = authorization.batchCheck(actor, rows.stream()
                        .map(row -> request(scope, folderRef(scope, row.view().id()), ARTICLE_FOLDER_RESTORE)).toList());
                for (int index = 0; index < rows.size() && visible.size() < page.size(); index++) {
                    if (checks.get(index).allowed() && seen++ >= start) {
                        visible.add(redactParent(actor, rows.get(index).view()));
                    }
                }
            }
            return new FolderContents(visible, List.of());
        });
    }

    public Map<String, String> titles(TrustedActor actor, Scope scope, List<ResourceRef> references) {
        return transactions.readOnly(() -> {
            Map<String, String> titles = new LinkedHashMap<>();
            List<AccessDecision> checks = authorization.batchCheck(actor, references.stream()
                    .map(ref -> request(scope, ref, ARTICLE_READ)).toList());
            for (int index = 0; index < references.size(); index++) {
                if (checks.get(index).allowed()) {
                    String id = references.get(index).resourceId();
                    titles.put(id, head(new Target(scope, id), false).view().title());
                }
            }
            return titles;
        });
    }

    public CommandReceipt<Folder> createFolder(TrustedActor actor, Scope scope, CommandMeta meta, String name,
                                               String parent, long rank) {
        String label = PlatformChecks.name(name);
        ArticleContracts.version(rank);
        List<AccessRequest> checks = new ArrayList<>();
        checks.add(request(scope, workspace(scope), ARTICLE_FOLDER_CREATE));
        folderDestination(scope, parent, checks);
        return commands.execute(actor, scope, meta, "article:folder:create", FOLDER_RESULT, Folder.class,
                Arrays.asList(label, parent, Long.toString(rank)), checks,
                value -> verifyFolderReceipt(actor, value), operation -> {
                    checkDepth(scope, parent, null, 1);
                    Folder folder = insertFolder(actor, scope, meta, parent, label, rank, operation);
                    commands.changed(actor, scope, "article:folder:created", operation, folder.id(), 0);
                    return new Result<>(folder, 0);
                });
    }

    /**
     * 复制目录时选中的文章和固定修订。
     *
     * @param articleId  文章标识
     * @param revisionNo 文章正文修订号
     */
    public record CopyArticle(String articleId, long revisionNo) {
        public CopyArticle {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(revisionNo);
        }
    }

    public CommandReceipt<Folder> copyFolder(TrustedActor actor, Scope scope, CommandMeta meta, String id,
                                             long expected, String parent, String name, List<CopyArticle> selected) {
        ArticleContracts.version(expected);
        if (selected.size() > 96 || selected.stream().map(CopyArticle::articleId).distinct().count() != selected.size()) {
            throw new IllegalArgumentException("invalid folder copy selection");
        }
        String label = PlatformChecks.name(name);
        List<AccessRequest> checks = new ArrayList<>(List.of(request(scope, folderRef(scope, id), ARTICLE_FOLDER_READ),
                request(scope, workspace(scope), ARTICLE_FOLDER_CREATE)));
        folderDestination(scope, parent, checks);
        List<String> fields = new ArrayList<>(Arrays.asList(id, Long.toString(expected), parent, label));
        for (CopyArticle item : selected) {
            fields.addAll(List.of(item.articleId(), Long.toString(item.revisionNo())));
            checks.add(request(scope, article(scope, item.articleId()), ARTICLE_READ));
        }
        return commands.execute(actor, scope, meta, "article:folder:copy", FOLDER_RESULT, Folder.class,
                fields, checks,
                value -> verifyFolderReceipt(actor, value), operation -> {
                    Folder source = folder(scope, id, true).view();
                    expect(source.version() == expected);
                    checkDepth(scope, parent, null, 1);
                    Folder destination = insertFolder(actor, scope, meta, parent, label, source.rank(), operation);
                    for (CopyArticle item : selected) {
                        Target target = new Target(scope, item.articleId());
                        Position position = store.position(target, true).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                        expect(id.equals(position.folderId()));
                        String key = DefaultCommandExecutor.digest(List.of(operation, item.articleId()));
                        copy(actor, target, new CommandMeta(key, meta.traceId()), item.revisionNo(), destination.id(), null, null);
                    }
                    Folder result = folder(scope, destination.id(), true).view();
                    commands.changed(actor, scope, "article:folder:copied", operation, result.id(), result.version());
                    return new Result<>(result, result.version());
                });
    }

    private Folder insertFolder(TrustedActor actor, Scope scope, CommandMeta meta, String parent, String name,
                                long rank, String operation) {
        Folder folder = new Folder(scope, commands.id(), parent, name, rank, 0);
        store.insertFolder(folder, actor.principal().subjectId(), commands.now());
        registration.registerCreated(actor, descriptors.findCurrent(folderRef(scope, folder.id())).orElseThrow(),
                new CommandMeta(operation, meta.traceId()));
        return folder;
    }

    public CommandReceipt<Folder> changeFolder(TrustedActor actor, Scope scope, CommandMeta meta, String id,
                                               long expected, String kind, String name, String parent, Long rank) {
        return changeFolder(actor, scope, meta, id, expected, kind, name, parent, rank, null);
    }

    public CommandReceipt<Folder> changeFolder(TrustedActor actor, Scope scope, CommandMeta meta, String id,
                                               long expected, String kind, String name, String parent, Long rank,
                                               DropPlacement placement) {
        ArticleContracts.version(expected);
        if (rank != null) {
            ArticleContracts.version(rank);
        }
        ResourceRef ref = folderRef(scope, id);
        Action permission = switch (kind) {
            case "rename", "move", "reorder" -> ARTICLE_FOLDER_EDIT;
            case "trash" -> ARTICLE_FOLDER_DELETE;
            case "restore" -> ARTICLE_FOLDER_RESTORE;
            default -> throw new IllegalArgumentException("unknown folder operation");
        };
        List<AccessRequest> checks = new ArrayList<>(List.of(request(scope, ref, permission)));
        if (placement != null) {
            PlatformChecks.require(kind.equals("move") || kind.equals("reorder"), "invalid drop operation");
            validateDrop(scope, placement, checks, ARTICLE_FOLDER, ARTICLE_FOLDER_READ);
        }
        if (kind.equals("move") || kind.equals("restore") || placement != null) {
            folderDestination(scope, parent, checks);
        }
        String label = kind.equals("rename") ? PlatformChecks.name(name) : null;
        String type = "article:folder:" + kind;
        return commands.execute(actor, scope, meta, type, FOLDER_RESULT, Folder.class,
                dropFields(Arrays.asList(id, Long.toString(expected), label, parent, Objects.toString(rank, "")), placement), checks,
                value -> verifyParentReceipt(actor, value), operation -> {
                    FolderRow row = folder(scope, id, true);
                    Folder old = row.view();
                    expect(old.version() == expected);
                    boolean relocating = kind.equals("move") || kind.equals("restore");
                    String destination = relocating ? parent : old.parentId();
                    if (placement != null) {
                        expect(Objects.equals(destination, parent));
                    }
                    if (relocating) {
                        checkDepth(scope, destination, id, subtreeHeight(scope, id, new HashSet<>()));
                    }
                    String state = kind.equals("trash") ? "TRASHED" : "ACTIVE";
                    if (kind.equals("trash")) {
                        if (store.folderHasChildren(scope, id)) {
                            throw new ArticleFailure(VERSION_CONFLICT);
                        }
                        sharing.retireAutomaticRules(actor, new Container(scope, ref), operation);
                    }
                    String nextName = label == null ? old.name() : label;
                    long nextRank = placement != null ? dropRank(scope, destination, id, placement, true)
                            : rank == null ? old.rank() : rank;
                    if (old.name().equals(nextName) && Objects.equals(destination, old.parentId())
                            && old.rank() == nextRank && state.equals(row.state())) {
                        return new Result<>(old, expected);
                    }
                    ArticleContracts.version(expected + 1);
                    Folder next = new Folder(scope, id, destination, nextName, nextRank, expected + 1);
                    expect(store.changeFolder(next, expected, state, actor.principal().subjectId(), commands.now()));
                    commands.changed(actor, scope, type, operation, id, next.version());
                    return new Result<>(redactParent(actor, next), next.version());
                });
    }

    public Position position(TrustedActor actor, Target target) {
        return transactions.readOnly(() -> {
            requireRead(actor, target.scope(), article(target.scope(), target.articleId()), ARTICLE_READ);
            Position position = store.position(target, false).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
            if (position.folderId() != null && !commands.allows(actor, target.scope(),
                    folderRef(target.scope(), position.folderId()), ARTICLE_FOLDER_READ)) {
                return new Position(position.articleId(), null, 0, position.version());
            }
            return position;
        });
    }

    public CommandReceipt<Position> move(TrustedActor actor, Target target, CommandMeta meta, long articleVersion,
                                         long positionVersion, String destination, long rank, boolean reorder,
                                         String sharingConfirmation) {
        return move(actor, target, meta, articleVersion, positionVersion, destination, rank, reorder, sharingConfirmation, null);
    }

    public CommandReceipt<Position> move(TrustedActor actor, Target target, CommandMeta meta, long articleVersion,
                                         long positionVersion, String destination, long rank, boolean reorder,
                                         String sharingConfirmation, DropPlacement placement) {
        ArticleContracts.version(rank);
        ArticleContracts.version(articleVersion);
        ArticleContracts.version(positionVersion);
        Scope scope = target.scope();
        ResourceRef ref = article(scope, target.articleId());
        List<AccessRequest> checks = new ArrayList<>(List.of(request(scope, ref, ARTICLE_EDIT), request(scope, ref, ARTICLE_READ)));
        if (placement != null) {
            validateDrop(scope, placement, checks, ARTICLE, ARTICLE_READ);
        }
        if (!reorder || placement != null) {
            folderDestination(scope, destination, checks);
        }
        return commands.execute(actor, scope, meta, reorder ? "article:reorder" : "article:move", POSITION_RESULT,
                Position.class, dropFields(Arrays.asList(ref.resourceId(), Long.toString(articleVersion), Long.toString(positionVersion),
                        destination, Long.toString(rank), sharingConfirmation), placement), checks, value -> {
                    if (value.folderId() != null) {
                        commands.requireCurrent(actor, scope, folderRef(scope, value.folderId()), ARTICLE_FOLDER_READ);
                    }
                }, operation -> {
                    expect(head(target, true).view().articleVersion() == articleVersion);
                    Position old = store.position(target, true).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    expect(old.version() == positionVersion);
                    String folder = reorder ? old.folderId() : destination;
                    if (placement != null) {
                        expect(Objects.equals(folder, destination));
                    } else if (reorder && folder != null) {
                        commands.requireCurrent(actor, scope, folderRef(scope, folder), ARTICLE_FOLDER_READ);
                        commands.requireCurrent(actor, scope, folderRef(scope, folder), ARTICLE_FOLDER_EDIT);
                    }
                    if (folder != null && !Objects.equals(old.folderId(), folder)) {
                        sharing.verifyJoin(actor, scope, ARTICLE_FOLDER, folder, sharingConfirmation);
                    }
                    long nextRank = placement == null ? rank : dropRank(scope, folder, target.articleId(), placement, false);
                    if (old.rank() == nextRank && Objects.equals(old.folderId(), folder)) {
                        return new Result<>(old, positionVersion);
                    }
                    ArticleContracts.version(positionVersion + 1);
                    Position next = new Position(target.articleId(), folder, nextRank, positionVersion + 1);
                    expect(store.move(target, next, positionVersion, commands.now()));
                    if (!Objects.equals(old.folderId(), folder)) {
                        ArticleContracts.version(articleVersion + 1);
                        store.advanceArticle(target);
                        articles.refreshSearchMetadata(target, articleVersion + 1, commands.now());
                        long generation = store.advanceFolderGeneration(target);
                        if (old.folderId() != null) {
                            store.advanceFolder(scope, old.folderId());
                            sharing.relationRemoved(actor, new Container(scope, folderRef(scope, old.folderId())), operation);
                        }
                        if (folder != null) {
                            store.advanceFolder(scope, folder);
                            sharing.onJoin(actor, new Container(scope, folderRef(scope, folder)),
                                    new Relation(target.articleId(), generation, nextRank));
                        }
                    }
                    commands.changed(actor, scope, "article:position:changed", operation, target.articleId(), next.version());
                    return new Result<>(next, next.version());
                });
    }

    /**
     * 批量移动中的一篇文章及其位置基准。
     *
     * @param articleId       文章标识
     * @param articleVersion  文章资源版本
     * @param positionVersion 文章所在目录及排序位置的版本
     */
    public record MoveItem(String articleId, long articleVersion, long positionVersion) {
        public MoveItem {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(articleVersion);
            ArticleContracts.version(positionVersion);
        }
    }

    public CommandReceipt<Positions> moveBatch(TrustedActor actor, Scope scope, CommandMeta meta, List<MoveItem> items,
                                               String destination, String sharingConfirmation) {
        if (items.isEmpty() || items.size() > 48
                || items.stream().map(MoveItem::articleId).distinct().count() != items.size()) {
            throw new IllegalArgumentException("invalid batch move");
        }
        List<String> identity = new ArrayList<>(Arrays.asList(destination, sharingConfirmation));
        List<AccessRequest> checks = new ArrayList<>();
        folderDestination(scope, destination, checks);
        for (MoveItem item : items) {
            identity.addAll(List.of(item.articleId(), Long.toString(item.articleVersion()), Long.toString(item.positionVersion())));
            ResourceRef ref = article(scope, item.articleId());
            checks.add(request(scope, ref, ARTICLE_READ));
            checks.add(request(scope, ref, ARTICLE_EDIT));
        }
        return commands.execute(actor, scope, meta, "article:batch-move", POSITIONS_RESULT, Positions.class,
                identity, checks, ignored -> {
                }, operation -> {
                    List<Position> results = new ArrayList<>();
                    for (MoveItem item : items) {
                        String key = DefaultCommandExecutor.digest(List.of(operation, item.articleId()));
                        CommandMeta entry = new CommandMeta(key, meta.traceId());
                        results.add(move(actor, new Target(scope, item.articleId()), entry, item.articleVersion(), item.positionVersion(),
                                destination, 0, false, sharingConfirmation).value());
                    }
                    return new Result<>(new Positions(List.copyOf(results)), 0);
                });
    }

    public CommandReceipt<ArticleContracts.SaveReceipt> copy(TrustedActor actor, Target source, CommandMeta meta,
                                                             long revision, String destination, String title, String sharingConfirmation) {
        ArticleContracts.version(revision);
        if (title != null && title.length() > 500) {
            throw new IllegalArgumentException("title too long");
        }
        Scope scope = source.scope();
        List<AccessRequest> checks = new ArrayList<>(List.of(request(scope, article(scope, source.articleId()), ARTICLE_READ),
                request(scope, workspace(scope), ARTICLE_CREATE)));
        if (governance != null) {
            checks.add(request(scope, article(scope, source.articleId()), ARTICLE_EXPORT));
        }
        folderDestination(scope, destination, checks);
        return commands.execute(actor, scope, meta, "article:copy", SAVE_RESULT_SCHEMA, ArticleContracts.SaveReceipt.class,
                Arrays.asList(source.articleId(), Long.toString(revision), destination, title, sharingConfirmation), checks,
                value -> commands.requireCurrent(actor, scope, article(scope, value.articleId()), ARTICLE_READ), operation -> {
                    if (destination != null) {
                        sharing.verifyJoin(actor, scope, ARTICLE_FOLDER, destination, sharingConfirmation);
                    }
                    ArticleJdbcStore.RevisionData original = articles.revision(source, revision)
                            .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                    if (governance != null && articles.head(scope.tenantId(), source.articleId(), true)
                            .filter(head -> head.view().scope().equals(scope) && "UNRESTRICTED".equals(head.restriction())).isEmpty()) {
                        throw new ArticleFailure(PROPAGATION_DENIED);
                    }
                    ArticleDocumentCodec.Document content = codec.copy(original.view().document());
                    Target target = new Target(scope, commands.id());
                    Instant now = commands.now();
                    String name = title == null ? original.view().summary().title() : title;
                    articles.create(target, name, actor.principal().subjectId(), destination, now);
                    articles.addCopiedRevision(target, source, revision, name, original.view().metadata(),
                            actor.principal().subjectId(), content, now);
                    registration.registerCreated(actor, descriptors.findCurrent(article(scope, target.articleId())).orElseThrow(),
                            new CommandMeta(operation, meta.traceId()));
                    String cover = original.view().metadata().coverAttachmentId();
                    if (cover != null && attachments == null) {
                        throw new ArticleFailure(CAPABILITY_NOT_READY);
                    }
                    if (attachments != null && (cover != null || !ArticleAttachmentService.references(content.json()).isEmpty())) {
                        if (governance == null) {
                            commands.requireCurrent(actor, scope, article(scope, source.articleId()), ARTICLE_EXPORT);
                        }
                        attachments.bind(actor, target, content, null, 1, 0, null, null);
                        if (cover != null) {
                            attachments.bindCover(actor, target, 1, cover, source, revision);
                        }
                    }
                    // Explicit placement in a folder with automatic sharing is handled by the same join path as create.
                    sharing.articleCreated(actor, target, destination);
                    if (governance != null) {
                        governance.copyDecision(target.articleId(), null, source.articleId(), revision, original.digest(),
                                actor.principal().subjectId(), now);
                    }
                    outbox.append(new ArticleRevisionCommitted(scope, target.articleId(), 1, 1).toPublicEvent(commands.id(), now));
                    commands.changed(actor, scope, "article:copied", operation, target.articleId(), 1);
                    return new Result<>(new ArticleContracts.SaveReceipt(target.articleId(), 1, 1, content.digest(), false), 1);
                });
    }

    public Personal personal(TrustedActor actor, Target target) {
        return transactions.readOnly(() -> {
            requireRead(actor, target.scope(), article(target.scope(), target.articleId()), ARTICLE_READ);
            return store.personal(target, actor.principal().subjectId(), false);
        });
    }

    public CommandReceipt<Personal> personal(TrustedActor actor, Target target, CommandMeta meta, Boolean favorite) {
        Scope scope = target.scope();
        ResourceRef ref = article(scope, target.articleId());
        String type = favorite == null ? "article:reading" : "article:favorite";
        return commands.execute(actor, scope, meta, type, PERSONAL_RESULT, Personal.class,
                List.of(target.articleId(), Objects.toString(favorite, "")), List.of(request(scope, ref, ARTICLE_READ)),
                ignored -> {
                }, operation -> {
                    String subject = actor.principal().subjectId();
                    Personal old = store.personal(target, subject, true);
                    Instant now = commands.now();
                    Personal next;
                    if (favorite == null) {
                        next = new Personal(target.articleId(), now, old.favoriteAt());
                    } else {
                        next = new Personal(target.articleId(), old.readAt(), favorite
                                ? old.favoriteAt() == null ? now : old.favoriteAt() : null);
                    }
                    if (!next.equals(old)) {
                        store.setPersonal(target, subject, next);
                    }
                    return new Result<>(next, head(target, true).view().articleVersion());
                });
    }

    public Tags tags(TrustedActor actor, Target target) {
        requireLegacyTags();
        return transactions.readOnly(() -> {
            requireRead(actor, target.scope(), article(target.scope(), target.articleId()), ARTICLE_READ);
            return new Tags(target.articleId(), store.tags(target), head(target, false).view().articleVersion());
        });
    }

    public CommandReceipt<Tags> setTags(TrustedActor actor, Target target, CommandMeta meta, long expected, List<String> names) {
        requireLegacyTags();
        ArticleContracts.version(expected);
        if (names.size() > 50) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        Map<String, String> normalized = new TreeMap<>();
        for (String name : names) {
            normalized.putIfAbsent(normalizeTag(name), PlatformChecks.name(name));
        }
        List<String> fields = new ArrayList<>(List.of(target.articleId(), Long.toString(expected)));
        normalized.forEach((key, value) -> fields.addAll(List.of(key, value)));
        Scope scope = target.scope();
        ResourceRef ref = article(scope, target.articleId());
        return commands.execute(actor, scope, meta, "article:tags:set", TAGS_RESULT, Tags.class, fields,
                List.of(request(scope, ref, ARTICLE_READ), request(scope, ref, ARTICLE_EDIT)), ignored -> {
                }, operation -> {
                    expect(head(target, true).view().articleVersion() == expected);
                    List<String> old = store.tags(target);
                    if (old.stream().map(ArticleOrganizationService::normalizeTag).collect(java.util.stream.Collectors.toSet())
                            .equals(normalized.keySet())) {
                        return new Result<>(new Tags(target.articleId(), old, expected), expected);
                    }
                    List<String> ids = new ArrayList<>();
                    normalized.forEach((key, value) -> ids.add(store.tag(scope, key, value, commands.id())));
                    ArticleContracts.version(expected + 1);
                    store.setTags(target, ids);
                    store.advanceArticle(target);
                    articles.refreshSearchMetadata(target, expected + 1, commands.now());
                    commands.changed(actor, scope, "article:tags:changed", operation, target.articleId(), expected + 1);
                    return new Result<>(new Tags(target.articleId(), store.tags(target), expected + 1), expected + 1);
                });
    }

    private void requireLegacyTags() {
        if (articles.publicTags()) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    public Restriction restriction(TrustedActor actor, Target target) {
        return transactions.required(() -> {
            ResourceAccessViews.AccessView access = acl.getAccess(actor, target.scope(), article(target.scope(), target.articleId()));
            ArticleJdbcStore.Head head = head(target, true);
            return new Restriction(target.articleId(), RestrictionMode.valueOf(head.restriction()),
                    store.restrictionSubjects(target, true), head.view().articleVersion(), access.aclVersion());
        });
    }

    public CommandReceipt<Restriction> restrict(TrustedActor actor, Target target, CommandMeta meta, RestrictionMode mode,
                                                List<String> subjects, long expected, long expectedAcl) {
        Objects.requireNonNull(mode);
        ArticleContracts.version(expected);
        ArticleContracts.version(expectedAcl);
        if (subjects.size() > 100 || mode == RestrictionMode.UNRESTRICTED && !subjects.isEmpty()) {
            throw new IllegalArgumentException("invalid restriction list");
        }
        List<String> selected = subjects.stream().distinct().sorted().toList();
        selected.forEach(subject -> PlatformChecks.id(subject, "subject"));
        Scope scope = target.scope();
        ResourceRef ref = article(scope, target.articleId());
        List<String> fields = new ArrayList<>(List.of(target.articleId(), mode.name(), Long.toString(expected), Long.toString(expectedAcl)));
        fields.addAll(selected);
        return transactions.required(() -> {
            grants.prepareSubjects(actor, selected);
            return commands.execute(actor, scope, meta, "article:restriction:update", RESTRICTION_RESULT, Restriction.class,
                    fields, List.of(request(scope, ref, RESOURCE_ACCESS_MANAGE), request(scope, ref, ARTICLE_READ)),
                    ignored -> {
                    }, operation -> {
                        Restriction old = restriction(actor, target);
                        expect(old.articleVersion() == expected && old.aclVersion() == expectedAcl);
                        if (deliveries != null && mode != RestrictionMode.UNRESTRICTED
                                && deliveries.activeDelivery(target, commands.now())) {
                            throw new ArticleFailure(VERSION_CONFLICT);
                        }
                        String manager = actor.principal().subjectId();
                        if (mode == RestrictionMode.DENY_LIST && selected.contains(manager)) {
                            throw new ArticleFailure(ACCESS_DENIED);
                        }
                        for (String subject : selected) {
                            if (members.lock(scope, subject).filter(member -> member.state() == MembershipStateEnum.ACTIVE).isEmpty()) {
                                throw new ArticleFailure(NOT_FOUND);
                            }
                        }
                        if (mode == RestrictionMode.ALLOW_LIST
                                && selected.stream().noneMatch(subject -> grants.canReadAndManageArticle(scope, ref, subject))) {
                            throw new ArticleFailure(ACCESS_DENIED);
                        }
                        if (old.mode() == mode && old.subjects().equals(selected)) {
                            return new Result<>(old, expected);
                        }
                        ArticleContracts.version(expected + 1);
                        ArticleContracts.version(expectedAcl + 1);
                        store.setRestriction(target, mode, selected);
                        grants.sourceChanged(actor, scope, ref, operation);
                        commands.changed(actor, scope, "article:restriction:changed", operation, target.articleId(), expected + 1);
                        return new Result<>(new Restriction(target.articleId(), mode, selected, expected + 1, expectedAcl + 1), expected + 1);
                    });
        });
    }

    public static String normalizeTag(String name) {
        return PlatformChecks.name(Normalizer.normalize(PlatformChecks.name(name), Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT));
    }

    private void checkDepth(Scope scope, String parent, String child, int height) {
        Set<String> visited = new HashSet<>();
        String id = parent;
        while (id != null) {
            if (!visited.add(id) || id.equals(child) || visited.size() + height > MAX_DEPTH) {
                throw new IllegalArgumentException("invalid folder hierarchy");
            }
            FolderRow row = folder(scope, id, true);
            if (!row.state().equals("ACTIVE")) {
                throw new ArticleFailure(NOT_FOUND);
            }
            id = row.view().parentId();
        }
    }

    private int subtreeHeight(Scope scope, String id, Set<String> path) {
        if (!path.add(id) || path.size() > MAX_DEPTH) {
            throw new IllegalArgumentException("invalid folder hierarchy");
        }
        int height = 1;
        for (long offset = 0; ; offset += BATCH) {
            List<FolderRow> rows = store.folders(scope, id, BATCH, offset);
            for (FolderRow row : rows) {
                height = Math.max(height, 1 + subtreeHeight(scope, row.view().id(), path));
            }
            if (rows.size() < BATCH) {
                path.remove(id);
                return height;
            }
        }
    }

    private Folder redactParent(TrustedActor actor, Folder folder) {
        if (folder.parentId() == null) {
            return folder;
        }
        // The write can already hold current authorization facts; read only exposes the parent when separately authorized.
        return commands.allows(actor, folder.scope(), folderRef(folder.scope(), folder.parentId()), ARTICLE_FOLDER_READ)
                ? folder : new Folder(folder.scope(), folder.id(), null, folder.name(), folder.rank(), folder.version());
    }

    private void verifyFolderReceipt(TrustedActor actor, Folder folder) {
        commands.requireCurrent(actor, folder.scope(), folderRef(folder.scope(), folder.id()), ARTICLE_FOLDER_READ);
        verifyParentReceipt(actor, folder);
    }

    private void verifyParentReceipt(TrustedActor actor, Folder folder) {
        if (folder.parentId() != null) {
            commands.requireCurrent(actor, folder.scope(), folderRef(folder.scope(), folder.parentId()), ARTICLE_FOLDER_READ);
        }
    }

    private void requireRead(TrustedActor actor, Scope scope, ResourceRef ref, Action action) {
        if (!commands.allows(actor, scope, ref, action)) {
            throw new ArticleFailure(NOT_FOUND);
        }
    }

    private ArticleJdbcStore.Head head(Target target, boolean current) {
        return articles.head(target.scope().tenantId(), target.articleId(), current)
                .filter(row -> row.view().scope().equals(target.scope())).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private FolderRow folder(Scope scope, String id, boolean current) {
        ArticleContracts.resourceId(id);
        return store.folder(scope, id, current).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private static ResourceRef article(Scope scope, String id) {
        return new ResourceRef(scope.tenantId(), ARTICLE, id);
    }

    private static ResourceRef folderRef(Scope scope, String id) {
        ArticleContracts.resourceId(id);
        return new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, id);
    }

    private static ResourceRef workspace(Scope scope) {
        return new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
    }

    private static void validateDrop(Scope scope, DropPlacement placement, List<AccessRequest> checks,
                                     ResourceType kind, Action read) {
        PlatformChecks.require(scope.equals(placement.scope()), "cannot move entries across workspaces");
        if (placement.anchorId() != null) {
            checks.add(request(scope, new ResourceRef(scope.tenantId(), kind, placement.anchorId()), read));
        }
    }

    private static List<String> dropFields(List<String> fields, DropPlacement placement) {
        if (placement == null) {
            return fields;
        }
        List<String> result = new ArrayList<>(fields);
        result.add(placement.side().name());
        result.add(placement.anchorId());
        return result;
    }

    private long dropRank(Scope scope, String parent, String source, DropPlacement placement, boolean folders) {
        if (parent != null && !folder(scope, parent, true).state().equals("ACTIVE")) {
            throw new ArticleFailure(NOT_FOUND);
        }
        ArticleCatalogOrder.Placement order = ArticleCatalogOrder.place(store.catalogRanks(scope, parent, folders),
                source, placement.side(), placement.anchorId());
        if (!order.relabel().isEmpty()) {
            store.relabelCatalog(scope, folders, order.relabel());
        }
        return order.rank();
    }

    private static void folderDestination(Scope scope, String parent, List<AccessRequest> checks) {
        if (parent != null) {
            ResourceRef ref = folderRef(scope, parent);
            checks.add(request(scope, ref, ARTICLE_FOLDER_READ));
            checks.add(request(scope, ref, ARTICLE_FOLDER_EDIT));
        }
    }
}
