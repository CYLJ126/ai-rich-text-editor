package com.arte.app.platform.article;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider.Candidate;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider.Candidates;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleKnowledgeService.SearchHit;
import com.arte.article.application.ArticleKnowledgeService.SearchResults;
import com.arte.article.application.ArticleAnchors;
import com.arte.article.application.ArticleCanvasDocument;
import com.arte.article.application.ArticleCanvasService;
import com.arte.article.application.ArticleDeliveryService.DeliveryOption;
import com.arte.article.application.ArticleDeliveryService.PolicyView;
import com.arte.article.application.ArticleDeliveryService.Preview;
import com.arte.article.application.ArticleFileExchangeService;
import com.arte.article.application.ArticleFileExchangeService.ExportSelection;
import com.arte.article.application.ArticleFeedCursor;
import com.arte.article.application.ArticleFeedCursor.CatalogCursor;
import com.arte.article.application.ArticleOrganizationService;
import com.arte.article.application.ArticleSearchService;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.ArticleSemanticSearchService;
import com.arte.article.application.ArticleSemanticSearchService.IndexedFacts;
import com.arte.article.application.ArticleSemanticSearchService.IndexedRevision;
import com.arte.article.application.ArticleSemanticSearchService.VerifiedIndex;
import com.arte.article.infrastructure.ArticleSearchStore;
import com.arte.article.infrastructure.ArticleSemanticStore.Applied;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSearchIndex.Ref;
import com.arte.article.contract.ArticleSearch.Kind;
import org.springframework.beans.factory.ObjectProvider;
import com.arte.article.application.ArticleTagAdapter;
import com.arte.article.application.ArticleSharingService;
import com.arte.article.application.ArticleSharingService.JoinPreview;
import com.arte.article.application.ArticleSharingService.RuleStatus;
import com.arte.article.application.ArticleWhiteboardSource;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.configuration.ArticleTagConfiguration;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleCollaboration.Anchor;
import com.arte.article.contract.ArticleCollaboration.Comment;
import com.arte.article.contract.ArticleCollaboration.Discussion;
import com.arte.article.contract.ArticleCollaboration.Delivery;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleCollaboration.DeliveryMode;
import com.arte.article.contract.ArticleCollaboration.ItemSelection;
import com.arte.article.contract.ArticleCollaboration.Export;
import com.arte.article.contract.ArticleCollaboration.ExportFormat;
import com.arte.article.contract.ArticleCollaboration.ThreadView;
import com.arte.article.contract.ArticleSearch.AuthorOption;
import com.arte.article.contract.ArticleSearch.AuthorOptions;
import com.arte.article.contract.ArticleSearch.AuthorsQuery;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Match;
import com.arte.article.contract.ArticleSearch.Mode;
import com.arte.article.contract.ArticleSearch.Notice;
import com.arte.article.contract.ArticleSearch.Notices;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleSearch.Results;
import com.arte.article.contract.ArticleSearch.Status;
import com.arte.article.contract.ArticleSearch.TagSelection;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.HomeQuery;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleOrganization.DetachedCatalogPage;
import com.arte.article.contract.ArticleOrganization.Personal;
import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.article.contract.ArticleOrganization.FolderContents;
import com.arte.article.contract.ArticleOrganization.Position;
import com.arte.article.contract.ArticleOrganization.Restriction;
import com.arte.article.contract.ArticleOrganization.ShareRule;
import com.arte.article.contract.ArticleOrganization.SharePreview;
import com.arte.article.contract.ArticleOrganization.Recipient;
import com.arte.article.contract.ArticleOrganization.Tags;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.Detail;
import com.arte.article.contract.ArticleWriting.Feed;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.DraftSummary;
import com.arte.article.contract.ArticleWriting.FolderOption;
import com.arte.article.contract.ArticleWriting.FolderOptions;
import com.arte.article.contract.ArticleWriting.Revision;
import com.arte.article.contract.ArticleWriting.RevisionSummary;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleOrganizationStore.CatalogCandidate;
import com.arte.article.infrastructure.ArticleCanvasStore;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.api.collection.ResourceCollectionService.MemberPage;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED;
import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.DRAFT_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_COMMENT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_DELETE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EXPORT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_SHARE;
import static com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 以同源 R2DBC 事务读取修订、私有草稿及历史回执，沿用文章的当前权限门控。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 08:05 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
public final class R2dbcArticleWritingQueries implements ArticleWritingQueries {
    private static final List<Action> DETAIL_ACTIONS = List.of(ARTICLE_EDIT, ARTICLE_COMMENT, ARTICLE_SHARE, RESOURCE_ACCESS_MANAGE,
            ARTICLE_EXPORT, ARTICLE_DELETE);
    private static final int FOLDER_OPTION_BATCH = 50;
    private static final int FOLDER_OPTION_SCAN_BATCHES = 5;
    private static final int FOLDER_OPTION_PAGE_SIZE = 30;
    private static final int COLLECTION_BATCH = 100;
    private static final int FOLDER_CONTENT_BATCH = 100;
    private static final int TRASH_BATCH = 100;
    private static final int FEED_BATCH = 100;
    private static final int FEED_SCAN_BATCHES = 10;
    private static final int SEARCH_BATCH = 50;
    private static final int SEARCH_SCAN_BATCHES = 8;
    private static final String SEARCH_CATALOG = """
             AND EXISTS (SELECT 1 FROM arte_article_location l WHERE l.tenant_id = d.tenant_id AND l.workspace_id = d.workspace_id
                         AND l.article_id = d.id AND l.folder_id = :catalog)
            """;
    private static final int CATALOG_BATCH = 100;
    private static final int CATALOG_SCAN_BATCHES = 5;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcArticleRevisionCommands articles;
    private final R2dbcArticleCanvasWriteStore canvases;
    private final PlatformJson json;
    private final boolean canvasEnabled;
    private final boolean publicTags;
    private final ArticleFeedCursor folderCursors = new ArticleFeedCursor();
    private final ArticleFeedCursor feedCursors = new ArticleFeedCursor();
    private final ArticleFeedCursor catalogCursors = new ArticleFeedCursor();
    private final ArticleFeedCursor searchCursors;
    private final ObjectProvider<ArticleSearchIndex> searchIndexes;
    private final ObjectProvider<ArticleSemanticSearchService> semanticSearch;

    public R2dbcArticleWritingQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, R2dbcArticleRevisionCommands articles, PlatformJson json, boolean canvasEnabled) {
        this(database, transactions, identities, receipts, articles, json, canvasEnabled, false, null, null, null);
    }

    public R2dbcArticleWritingQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, R2dbcArticleRevisionCommands articles, PlatformJson json,
                                       boolean canvasEnabled, Environment environment) {
        this(database, transactions, identities, receipts, articles, json, canvasEnabled, environment, null, null);
    }

    @Autowired
    public R2dbcArticleWritingQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, R2dbcArticleRevisionCommands articles, PlatformJson json,
                                       @Value("${arte.article.canvas.enabled:false}") boolean canvasEnabled, Environment environment,
                                       ObjectProvider<ArticleSearchIndex> searchIndexes, ObjectProvider<ArticleSemanticSearchService> semanticSearch) {
        this(database, transactions, identities, receipts, articles, json, canvasEnabled, ArticleTagConfiguration.enabled(environment),
                environment.getProperty("arte.article.search.enabled", Boolean.class, false)
                        ? environment.getProperty("arte.article.search.cursor-key") : null, searchIndexes, semanticSearch);
    }

    public R2dbcArticleWritingQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                        R2dbcCommandReceiptStore receipts, R2dbcArticleRevisionCommands articles, PlatformJson json,
                                        boolean canvasEnabled, boolean publicTags, String searchCursorKey,
                                        ObjectProvider<ArticleSearchIndex> searchIndexes, ObjectProvider<ArticleSemanticSearchService> semanticSearch) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.articles = articles;
        this.json = json;
        this.canvases = new R2dbcArticleCanvasWriteStore(database, json);
        this.canvasEnabled = canvasEnabled;
        this.publicTags = publicTags;
        this.searchCursors = new ArticleFeedCursor(searchCursorKey);
        this.searchIndexes = searchIndexes;
        this.semanticSearch = semanticSearch;
    }

    @Override
    public Mono<Feed> feed(Authentication auth, HomeQuery query, FeedView view, String tag, TagSelection selection) {
        return displayRead(auth, principal -> {
            var fields = new ArrayList<>(List.of(principal.subjectId(), view.name(), Objects.toString(tag, "")));
            ArticleTagAdapter.appendFilterIdentity(fields, selection);
            String cursorSubject = DefaultCommandExecutor.digest(fields);
            return requireFeedTag(principal, selection)
                    .then(Mono.defer(() -> {
                        var cursor = feedCursors.decode(query.cursor(), cursorSubject, query.workspaceFilters());
                        return feedPage(principal, query, view, tag, selection, cursorSubject, cursor, 0, new ArrayList<>());
                    }));
        });
    }

    private Mono<Void> requireFeedTag(Principal principal, TagSelection selection) {
        if (selection == null) return Mono.empty();
        if (!publicTags) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        var scope = selection.scope();
        return articles.displayWorkspaces(principal, Set.of(scope))
                .flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "article-tag-filter")))
                .flatMap(snapshot -> {
                    var reason = DefaultRolePermissions.workspace(WORKSPACE_READ, snapshot);
                    if (reason == AccessReasonEnum.ALLOWED) return Mono.empty();
                    var code = reason == AccessReasonEnum.LIFECYCLE_DENIED
                            ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
                    return Mono.error(new PlatformException(code, "article-tag-filter"));
                })
                .then(database.sql("""
                        SELECT id FROM arte_platform_tag WHERE tenant_id = :tenant AND workspace_id = :space AND id = :tag
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("tag", selection.tagId())
                        .mapValue(String.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))).then();
    }

    private Mono<Feed> feedPage(Principal principal, HomeQuery query, FeedView view, String tag, TagSelection selection,
                                String cursorSubject, ArticleJdbcStore.Cursor after, int batch, List<Summary> selected) {
        return feedCandidates(query.workspaceFilters(), view, principal.subjectId(), tag, selection, null, after, FEED_BATCH).flatMap(rows -> {
            if (rows.isEmpty()) return feedResult(selected, null);
            return readableFeed(principal, rows).take(query.limit() - selected.size()).collectList()
                    .flatMap(readable -> {
                        readable.forEach(row -> selected.add(row.summary()));
                        boolean filled = selected.size() == query.limit();
                        boolean fullBatch = rows.size() == FEED_BATCH;
                        var last = filled ? readable.getLast() : rows.getLast();
                        var next = new ArticleJdbcStore.Cursor(last.time(), last.summary().articleId());
                        if (!filled && fullBatch && batch + 1 < FEED_SCAN_BATCHES) {
                            return feedPage(principal, query, view, tag, selection, cursorSubject, next, batch + 1, selected);
                        }
                        boolean hasMore = fullBatch || (filled && !last.equals(rows.getLast()));
                        return feedResult(selected, hasMore ? feedCursors.encode(next, cursorSubject, query.workspaceFilters()) : null);
                    });
        });
    }

    private Flux<FeedCandidate> readableFeed(Principal principal, List<FeedCandidate> rows) {
        return readableFeed(principal, rows, false);
    }

    private Flux<FeedCandidate> readableFeed(Principal principal, List<FeedCandidate> rows, boolean requireEgress) {
        var scopes = rows.stream().map(row -> row.summary().scope()).collect(Collectors.toUnmodifiableSet());
        return articles.displayWorkspaces(principal, scopes).flatMapMany(snapshots -> Flux.fromIterable(rows).concatMap(row -> {
            var target = new Target(row.summary().scope(), row.summary().articleId());
            return snapshots.getOrDefault(target.scope(), Mono.empty())
                    .flatMap(snapshot -> (requireEgress ? articles.requireRetrievalInSnapshot(principal, target, snapshot)
                            : articles.requireReadInSnapshot(principal, target, snapshot)).thenReturn(row))
                    .onErrorResume(PlatformException.class, ignored -> Mono.empty());
        }, 1));
    }

    private Mono<List<FeedCandidate>> feedCandidates(List<Scope> scopes, FeedView view, String subject, String tag, TagSelection selection,
                                                      Filters filters, ArticleJdbcStore.Cursor after, int limit) {
        return feedCandidates(scopes, view, subject, tag, selection, filters, after, limit, Set.of());
    }

    private Mono<List<FeedCandidate>> feedCandidates(List<Scope> scopes, FeedView view, String subject, String tag, TagSelection selection,
                                                      Filters filters, ArticleJdbcStore.Cursor after, int limit, Set<Target> targets) {
        String order = switch (view) {
            case RECENT -> "p.read_at";
            case FAVORITES -> "p.favorite_at";
            default -> "d.updated_at";
        };
        boolean personal = view == FeedView.RECENT || view == FeedView.FAVORITES;
        var sql = new StringBuilder("""
                SELECT d.id, d.tenant_id, d.workspace_id, d.title, d.author_display, d.updated_by, d.version, d.current_revision,
                       d.updated_at,
                """).append(order).append(" AS feed_time FROM arte_article_document d");
        if (personal) {
            sql.append(" JOIN arte_article_personal p ON p.tenant_id = d.tenant_id AND p.workspace_id = d.workspace_id")
                    .append(" AND p.article_id = d.id AND p.subject_id = :actor AND ").append(order).append(" IS NOT NULL");
        }
        sql.append(" WHERE d.state = 'ACTIVE'");
        if (view == FeedView.CREATED) sql.append(" AND d.created_by = :actor");
        if (view == FeedView.SHARED) sql.append(" AND d.created_by <> :actor");
        if (selection != null) {
            sql.append(" AND d.tenant_id = :tagTenant AND d.workspace_id = :tagWorkspace").append(feedTagPredicate("t.id = :tagId"));
        }
        if (tag != null) sql.append(feedTagPredicate("t.normalized_name = :tagName"));
        String author = filters == null ? null : filters.author();
        String catalog = filters == null ? null : filters.catalogId();
        if (author != null) sql.append(" AND d.author_display = :author");
        if (catalog != null) sql.append(SEARCH_CATALOG);
        var tags = publicTags ? searchTagFilters(sql, filters, false) : Map.<String, String>of();
        if (!scopes.isEmpty()) sql.append(" AND (d.tenant_id, d.workspace_id) IN (:scopes)");
        if (!targets.isEmpty()) sql.append(" AND (d.tenant_id, d.workspace_id, d.id) IN (:targets)");
        if (after != null) sql.append(" AND (").append(order).append(" < :time OR (")
                .append(order).append(" = :time AND d.id < :afterId))");
        sql.append(" ORDER BY ").append(order).append(" DESC, d.id DESC LIMIT :limit");
        var statement = database.sql(sql.toString()).bind("limit", limit);
        if (personal || view == FeedView.CREATED || view == FeedView.SHARED) statement = statement.bind("actor", subject);
        if (selection != null) statement = statement.bind("tagTenant", selection.scope().tenantId()).bind("tagWorkspace", selection.scope().workspaceId())
                .bind("tagId", selection.tagId());
        if (tag != null) statement = statement.bind("tagName", tag);
        if (author != null) statement = statement.bind("author", author);
        if (catalog != null) statement = statement.bind("catalog", catalog);
        if (!tags.isEmpty()) statement = statement.bindValues(tags);
        if (!scopes.isEmpty()) statement = statement.bind("scopes", scopes.stream()
                .map(scope -> new Object[]{scope.tenantId(), scope.workspaceId()}).toList());
        if (!targets.isEmpty()) statement = statement.bind("targets", targets.stream()
                .map(target -> new Object[]{target.scope().tenantId(), target.scope().workspaceId(), target.articleId()}).toList());
        if (after != null) statement = statement.bind("time", after.updatedAt()).bind("afterId", after.articleId());
        return statement.map((row, metadata) -> new FeedCandidate(new Summary(
                new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)), row.get("id", String.class),
                row.get("title", String.class), row.get("author_display", String.class), row.get("updated_by", String.class),
                row.get("version", Long.class), row.get("current_revision", Long.class), row.get("updated_at", Instant.class), null),
                row.get("feed_time", Instant.class))).all().collectList();
    }

    @Override
    public Mono<AuthorOptions> searchAuthors(Authentication auth, AuthorsQuery query) {
        return displayRead(auth, principal -> {
            String catalog = query.catalogId();
            var scopes = catalog == null ? Mono.just(query.workspaceFilters())
                    : searchableCatalog(principal, query.workspaceFilters(), catalog).map(List::of);
            return scopes.flatMap(filters -> {
                if (query.author() != null) {
                    return authorOption(principal, filters, catalog, query.author()).map(option -> new AuthorOptions(List.of(option), null))
                            .defaultIfEmpty(new AuthorOptions(List.of(), null));
                }
                String binding = DefaultCommandExecutor.digest(List.of("article-authors", principal.subjectId(),
                        Objects.toString(catalog, ""), query.keyword()));
                String after = searchCursors.decodeAuthor(query.cursor(), binding, filters);
                return authorPage(principal, query, filters, query.keyword().toLowerCase(Locale.ROOT), binding, after, 0, new ArrayList<>());
            });
        });
    }

    private Mono<Scope> searchableCatalog(Principal principal, List<Scope> scopes, String catalog) {
        return database.sql("SELECT tenant_id, workspace_id FROM arte_article_folder WHERE id = :id AND state = 'ACTIVE'")
                .bind("id", catalog).map((row, metadata) -> new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)))
                .first().filter(scope -> scopes.isEmpty() || scopes.contains(scope))
                .flatMap(scope -> articles.displayWorkspaces(principal, Set.of(scope))
                        .flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                        .flatMap(snapshot -> articles.requireFolderReadInSnapshot(principal, new Target(scope, catalog), snapshot).thenReturn(scope)))
                .onErrorResume(PlatformException.class, ignored -> Mono.empty()).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<AuthorOptions> authorPage(Principal principal, AuthorsQuery query, List<Scope> scopes, String keyword, String binding,
                                           String after, int batch, List<AuthorOption> selected) {
        return authorCandidates(scopes, query.catalogId(), after).flatMap(candidates -> Flux.fromIterable(candidates)
                .concatMap(author -> authorOption(principal, scopes, query.catalogId(), author), 1)
                .filter(option -> option.label().toLowerCase(Locale.ROOT).contains(keyword) || option.value().toLowerCase(Locale.ROOT).contains(keyword))
                .take(query.limit() - selected.size()).collectList().flatMap(options -> {
                    selected.addAll(options);
                    boolean filled = selected.size() == query.limit();
                    boolean fullBatch = candidates.size() == SEARCH_BATCH;
                    if (candidates.isEmpty()) return Mono.just(new AuthorOptions(List.copyOf(selected), null));
                    String last = filled ? selected.getLast().value() : candidates.getLast();
                    if (!filled && fullBatch && (!keyword.isEmpty() || batch + 1 < SEARCH_SCAN_BATCHES)) {
                        return authorPage(principal, query, scopes, keyword, binding, last, batch + 1, selected);
                    }
                    String next = fullBatch || filled && !last.equals(candidates.getLast()) ? searchCursors.encodeAuthor(last, binding, scopes) : null;
                    return Mono.just(new AuthorOptions(List.copyOf(selected), next));
                }));
    }

    private Mono<List<String>> authorCandidates(List<Scope> scopes, String catalog, String after) {
        var sql = new StringBuilder("SELECT DISTINCT d.author_display FROM arte_article_document d WHERE d.state = 'ACTIVE' AND d.author_display <> ''");
        if (catalog != null) sql.append(SEARCH_CATALOG);
        if (!scopes.isEmpty()) sql.append(" AND (d.tenant_id, d.workspace_id) IN (:scopes)");
        if (after != null) sql.append(" AND d.author_display > :after");
        var query = database.sql(sql.append(" ORDER BY d.author_display LIMIT :limit").toString()).bind("limit", SEARCH_BATCH);
        if (catalog != null) query = query.bind("catalog", catalog);
        if (!scopes.isEmpty()) query = query.bind("scopes", scopes.stream().map(scope -> new Object[]{scope.tenantId(), scope.workspaceId()}).toList());
        if (after != null) query = query.bind("after", after);
        return query.mapValue(String.class).all().collectList();
    }

    private Mono<AuthorOption> authorOption(Principal principal, List<Scope> scopes, String catalog, String author) {
        var filters = new Filters(author, catalog, null, null, null, null, null, null, null, null);
        return hasReadableAuthoredArticle(principal, scopes, filters, null).filter(Boolean::booleanValue)
                .flatMap(readable -> identities.displayName(author).defaultIfEmpty(author).map(name -> new AuthorOption(author, name)));
    }

    private Mono<Boolean> hasReadableAuthoredArticle(Principal principal, List<Scope> scopes, Filters filters, ArticleJdbcStore.Cursor after) {
        return feedCandidates(scopes, FeedView.ALL, principal.subjectId(), null, null, filters, after, SEARCH_BATCH)
                .flatMap(rows -> readableFeed(principal, rows).hasElements().flatMap(found -> {
                    if (found || rows.size() < SEARCH_BATCH) return Mono.just(found);
                    var last = rows.getLast();
                    return hasReadableAuthoredArticle(principal, scopes, filters, new ArticleJdbcStore.Cursor(last.time(), last.summary().articleId()));
                }));
    }

    @Override
    public Mono<Results> searchSql(Authentication authentication, Query query) {
        return displayRead(authentication, principal -> searchSql(principal, query, false));
    }

    @Override
    public Mono<SearchResults> knowledgeSearch(Authentication authentication, Scope scope, String keyword, String cursor, int limit) {
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Search limit must be 1..20");
        var query = new Query(List.of(scope), keyword, cursor, limit, Mode.SQL, null, null);
        return searchSql(authentication, query).flatMap(results -> displayRead(authentication, principal ->
                articles.displayWorkspaces(principal, Set.of(scope))
                        .flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty())
                                .flatMapMany(snapshot -> Flux.fromIterable(results.items()).concatMap(match -> {
                                    var article = match.article();
                                    var target = new Target(scope, article.articleId());
                                    return catalogAllowed(articles.requireReadInSnapshot(principal, target, snapshot))
                                            .filter(Boolean::booleanValue)
                                            .flatMap(allowed -> searchRevision(article, query, false))
                                            .map(revision -> new SearchHit(ArticleDocumentCodec.readRevisionMetadata(revision.metadata()).title(),
                                                    new ResourceVersionRef(ARTICLE.value(), article.articleId(), Long.toString(article.revisionNo()),
                                                            null, null, revision.digest()), match.excerpt()));
                                }, 1)).collectList())
                        .map(hits -> new SearchResults(hits, results.nextCursor(), results.scanLimited()))));
    }

    @Override
    public Mono<Results> searchIndexed(Authentication authentication, Query query) {
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current -> {
            var principal = current.actor().principal();
            var semantic = semanticSearch == null ? null : semanticSearch.getIfAvailable();
            if (semantic != null) return semantic.queryIndexed(principal.subjectId(), query, new CurrentIndexFacts(principal, query));
            if (query.mode() != Mode.INDEXED) return Mono.error(new ArticleFailure(INDEX_NOT_READY));
            var index = searchIndexes == null ? null : searchIndexes.getIfAvailable();
            if (index == null || query.titleOnly()) return snapshot(principal, () -> searchSql(principal, query, false));
            var binding = searchBinding(principal, query);
            var cursor = searchCursors.decode(query.cursor(), binding, query.workspaceFilters());
            return indexedPage(principal, query, index, binding, cursor, 0, new ArrayList<>())
                    .onErrorResume(ArticleFailure.class, failure -> failure.code() == INDEX_NOT_READY
                            ? snapshot(principal, () -> searchSql(principal, query, false)) : Mono.error(failure));
        });
    }

    private Mono<Results> indexedPage(Principal principal, Query query, ArticleSearchIndex index, String binding,
                                      ArticleJdbcStore.Cursor after, int batch, List<Match> selected) {
        return snapshot(principal, () -> requireSearchFilters(principal, query)
                .then(searchCandidates(principal, query, after, SEARCH_BATCH, Set.of()))
                .flatMap(rows -> indexWindow(principal, rows)))
                .flatMap(window -> {
                    if (window.rows().isEmpty()) return Mono.just(new Results(List.copyOf(selected), null, false, Mode.INDEXED));
                    return matchingIndexTargets(index, window, query.keyword())
                            .flatMap(targets -> verifyIndexedPage(principal, query, window, targets, query.limit() - selected.size()))
                            .flatMap(matches -> {
                                matches.forEach(match -> selected.add(match.getValue()));
                                boolean filled = selected.size() == query.limit();
                                boolean fullBatch = window.rows().size() == SEARCH_BATCH;
                                var last = filled ? matches.getLast().getKey() : window.rows().getLast();
                                var next = new ArticleJdbcStore.Cursor(last.time(), last.summary().articleId());
                                if (!filled && fullBatch && batch + 1 < SEARCH_SCAN_BATCHES)
                                    return indexedPage(principal, query, index, binding, next, batch + 1, selected);
                                boolean hasMore = fullBatch || filled && !last.equals(window.rows().getLast());
                                return Mono.just(new Results(List.copyOf(selected), hasMore ? searchCursors.encode(next, binding, query.workspaceFilters())
                                        : null, !filled && fullBatch, Mode.INDEXED));
                            });
                });
    }

    private Mono<IndexWindow> indexWindow(Principal principal, List<FeedCandidate> rows) {
        var scopes = rows.stream().map(row -> row.summary().scope()).collect(Collectors.toSet());
        return articles.displayWorkspaces(principal, scopes).flatMap(snapshots ->
                Flux.fromIterable(snapshots.entrySet()).concatMap(entry -> entry.getValue()
                                .map(ignored -> entry.getKey()).onErrorResume(PlatformException.class, ignored -> Mono.empty()), 1)
                        .collect(Collectors.toSet()))
                .flatMap(visibleScopes -> {
                    // 候选仅交给同工作区的私有索引匹配，命中后统一核对文章级权限和正文。
                    var candidates = visibleScopes.size() > 8 ? readableFeed(principal, rows).collectList()
                            : Mono.just(rows.stream().filter(row -> visibleScopes.contains(row.summary().scope())).toList());
                    return candidates.flatMap(eligible -> generations(eligible.stream().map(row -> row.summary().scope())
                                    .collect(Collectors.toSet()))
                            .map(active -> new IndexWindow(rows, eligible, active)));
                });
    }

    private static Mono<Set<Target>> matchingIndexTargets(ArticleSearchIndex index, IndexWindow window, String keyword) {
        return Mono.defer(() -> {
            var byScope = window.candidates().stream().map(FeedCandidate::summary).collect(Collectors.groupingBy(Summary::scope));
            if (byScope.size() > 8) throw new ArticleFailure(INDEX_NOT_READY);
            return Flux.fromIterable(byScope.entrySet()).concatMap(group -> {
                var scope = group.getKey();
                var articles = group.getValue();
                return index.matchReactive(generation(window.generations(), scope), Kind.PRIVATE, scope,
                                articles.stream().map(Summary::articleId).toList(), keyword)
                        .flatMapIterable(hits -> articles.stream()
                                .filter(article -> hits.contains(new Ref(article.articleId(), article.revisionNo())))
                                .map(R2dbcArticleWritingQueries::target).toList());
            }, 1).collect(Collectors.toSet());
        }).onErrorMap(RuntimeException.class, failure -> new ArticleFailure(INDEX_NOT_READY));
    }

    private Mono<List<Map.Entry<FeedCandidate, Match>>> verifyIndexedPage(Principal principal, Query query, IndexWindow window,
                                                                          Set<Target> targets, int limit) {
        return snapshot(principal, () -> requireSearchFilters(principal, query).then(Mono.defer(() -> {
            if (targets.isEmpty()) return Mono.just(List.of());
            return visibleIndexCandidates(principal, query, targets).flatMap(current -> {
                var scopes = targets.stream().map(Target::scope).collect(Collectors.toSet());
                return generations(scopes).flatMap(active -> {
                    var verified = window.candidates().stream().filter(row -> {
                        var before = row.summary();
                        var scope = before.scope();
                        var now = current.get(target(before));
                        return now != null && now.revisionNo() == before.revisionNo()
                                && generation(active, scope).equals(generation(window.generations(), scope));
                    }).map(row -> new FeedCandidate(current.get(target(row.summary())), row.time())).toList();
                    var original = window.candidates().stream().collect(Collectors.toMap(row -> target(row.summary()), Function.identity()));
                    return searchKeywordMatches(verified, query).flatMapMany(ids -> Flux.fromIterable(verified)
                                    .filter(row -> ids.contains(row.summary().articleId()))
                                    .concatMap(row -> renderSearchMatch(row.summary(), query, false)
                                            .map(match -> Map.entry(original.get(target(row.summary())), match)), 1))
                            .take(limit).collectList();
                });
            });
        })));
    }

    private Mono<List<FeedCandidate>> searchCandidates(Principal principal, Query query, ArticleJdbcStore.Cursor after, int limit, Set<Target> targets) {
        return feedCandidates(query.workspaceFilters(), query.view(), principal.subjectId(), normalizedTag(query), query.tagSelection(),
                query.filters(), after, limit, targets);
    }

    private Mono<Map<Target, Summary>> visibleIndexCandidates(Principal principal, Query query, Set<Target> targets) {
        if (targets.isEmpty()) return Mono.just(Map.of());
        return searchCandidates(principal, query, null, targets.size(), targets)
                .flatMapMany(rows -> readableFeed(principal, rows)).map(FeedCandidate::summary)
                .collectMap(R2dbcArticleWritingQueries::target);
    }

    private Mono<Map<Scope, String>> generations(Set<Scope> scopes) {
        if (scopes.isEmpty()) return Mono.just(Map.of());
        var keys = scopes.stream().map(scope -> new Object[]{scope.tenantId(), scope.workspaceId()}).toList();
        return database.sql("""
                        SELECT tenant_id, workspace_id, active_generation FROM arte_article_search_scope
                        WHERE (tenant_id, workspace_id) IN (:keys)
                        """).bind("keys", keys).map((row, metadata) -> Map.entry(new Scope(row.get("tenant_id", String.class),
                        row.get("workspace_id", String.class)), row.get("active_generation", String.class))).all()
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private Mono<Map<String, Applied>> applied(String model, Set<Target> targets) {
        if (targets.isEmpty()) return Mono.just(Map.of());
        var keys = targets.stream().map(target -> new Object[]{target.scope().tenantId(), target.scope().workspaceId(), target.articleId()}).toList();
        return database.sql("""
                        SELECT article_id, applied_version, applied_fence FROM arte_article_semantic_work
                        WHERE applied_model = :model AND (tenant_id, workspace_id, article_id) IN (:keys)
                        """).bind("model", model).bind("keys", keys).map((row, metadata) -> Map.entry(row.get("article_id", String.class),
                        new Applied(row.get("applied_version", Long.class), row.get("applied_fence", Long.class)))).all()
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private static String generation(Map<Scope, String> generations, Scope scope) {
        return generations.getOrDefault(scope, ArticleSearchStore.INITIAL_GENERATION);
    }

    private static Target target(Summary summary) {
        return new Target(summary.scope(), summary.articleId());
    }

    /**
     * 索引查询前的候选页、可见工作区内的候选和活动代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:22 ✾
     */
    private record IndexWindow(List<FeedCandidate> rows, List<FeedCandidate> candidates, Map<Scope, String> generations) {
    }

    /**
     * 私有文章检索使用的当前数据库快照，固定每次请求的认证主体和过滤条件。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:22 ✾
     */
    private final class CurrentIndexFacts implements IndexedFacts {
        private final Principal principal;
        private final Query query;

        private CurrentIndexFacts(Principal principal, Query query) {
            this.principal = principal;
            this.query = query;
        }

        @Override
        public boolean publicTags() {
            return publicTags;
        }

        @Override
        public Mono<Void> validateFilters() {
            return snapshot(principal, () -> requireFeedTag(principal, query.tagSelection()));
        }

        @Override
        public Flux<List<String>> visibleScopeBatches(int size) {
            return readScopeBatch(size, null).expand(batch -> batch.next() == null ? Mono.empty() : readScopeBatch(size, batch.next()))
                    .map(ScopeBatch::ids);
        }

        private Mono<ScopeBatch> readScopeBatch(int size, ArticleJdbcStore.Cursor after) {
            return snapshot(principal, () -> searchCandidates(principal, query, after, size, Set.of())
                    .flatMap(rows -> readableFeed(principal, rows).map(row -> row.summary().articleId()).collectList().map(ids -> {
                        if (rows.size() < size) return new ScopeBatch(ids, null);
                        var last = rows.getLast();
                        return new ScopeBatch(ids, new ArticleJdbcStore.Cursor(last.time(), last.summary().articleId()));
                    })));
        }

        @Override
        public Mono<Results> verify(Set<Target> targets, String model, Function<VerifiedIndex, Mono<Results>> results) {
            return snapshot(principal, () -> requireFeedTag(principal, query.tagSelection())
                    .then(visibleIndexCandidates(principal, query, targets))
                    .flatMap(visible -> applied(model, visible.keySet()).flatMap(applied ->
                            generations(visible.keySet().stream().map(Target::scope).collect(Collectors.toSet())).flatMap(active ->
                                    results.apply(new VerifiedIndex(visible, applied, active, article -> searchRevision(article, query, false)
                                            .map(revision -> new IndexedRevision(ArticleDocumentCodec.readRevisionMetadata(revision.metadata()).metadata(),
                                                    new Document(revision.canonical(), revision.digest(), revision.plainText())))))))));
        }
    }

    /**
     * 范围检索中通过权限的文章标识及候选页末尾位置。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:22 ✾
     */
    private record ScopeBatch(List<String> ids, ArticleJdbcStore.Cursor next) {
    }

    private Mono<Results> searchSql(Principal principal, Query query, boolean requireEgress) {
        var binding = searchBinding(principal, query);
        var tag = normalizedTag(query);
        return requireSearchFilters(principal, query).then(Mono.defer(() -> {
            var after = searchCursors.decode(query.cursor(), binding, query.workspaceFilters());
            return searchPage(principal, query, tag, binding, requireEgress, after, 0, new ArrayList<>());
        }));
    }

    private String searchBinding(Principal principal, Query query) {
        var fields = new ArrayList<>(List.of(principal.subjectId(), query.keyword(), query.view().name(),
                Objects.toString(query.tag(), ""), query.mode().name(), Integer.toString(query.limit())));
        if (query.filters() != null) fields.add(query.filters().cursorDigest());
        if (query.titleOnly()) fields.add("title-only");
        ArticleTagAdapter.appendFilterIdentity(fields, query.tagSelection());
        return DefaultCommandExecutor.digest(fields);
    }

    private static String normalizedTag(Query query) {
        return query.tag() == null ? null : ArticleOrganizationService.normalizeTag(query.tag());
    }

    private Mono<Void> requireSearchFilters(Principal principal, Query query) {
        var folder = query.filters() == null || query.filters().catalogId() == null ? Mono.empty()
                : searchableCatalog(principal, query.workspaceFilters(), query.filters().catalogId()).then();
        return folder.then(requireFeedTag(principal, query.tagSelection()));
    }

    @Override
    public Mono<Candidates> retrieveAiSources(ResourceRetrievalProvider.Query request, ExecutionContext context) {
        return Mono.defer(() -> {
            var authorization = context.authorization();
            var scope = new Scope(authorization.tenantId(), authorization.workspaceId());
            var query = new Query(List.of(scope), request.keyword(), null, request.limit(), Mode.SQL, null, null);
            Supplier<Mono<Candidates>> read = () -> identities.requireExecutionPrincipalInSnapshot(authorization.principal())
                    .flatMap(principal -> searchSql(principal, query, true)).flatMap(this::toRetrievalCandidates);
            return transactions.isTransactionActive().flatMap(active -> active ? read.get() : transactions.readOnly(read));
        });
    }

    private Mono<Candidates> toRetrievalCandidates(Results results) {
        return Flux.range(0, results.items().size()).concatMap(index -> {
            var article = results.items().get(index).article();
            return scoped(new Target(article.scope(), article.articleId()), """
                            SELECT r.content_digest, (SELECT COALESCE(MAX(n.sequence_no), 0) FROM arte_article_notice n
                              WHERE n.tenant_id = r.tenant_id AND n.workspace_id = r.workspace_id AND n.article_id = r.article_id) AS watermark
                            FROM arte_article_revision r
                            WHERE r.tenant_id = :tenant AND r.workspace_id = :space AND r.article_id = :article AND r.revision_no = :revision
                            """).bind("revision", article.revisionNo())
                    .map((row, metadata) -> Map.entry(new Candidate(new ResourceVersionRef(ARTICLE.value(), article.articleId(),
                                    Long.toString(article.revisionNo()), null, null, row.get("content_digest", String.class)), index + 1),
                            row.get("watermark", Long.class))).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
        }, 1).collectList().map(verified -> new Candidates(verified.stream().map(Map.Entry::getKey).toList(), "article-sql-v1",
                verified.stream().mapToLong(Map.Entry::getValue).max().orElse(0), results.scanLimited() || results.nextCursor() != null));
    }

    private Mono<Results> searchPage(Principal principal, Query query, String tag, String binding, boolean requireEgress, ArticleJdbcStore.Cursor after,
                                     int batch, List<Match> selected) {
        var scopes = query.workspaceFilters();
        return feedCandidates(scopes, query.view(), principal.subjectId(), tag, query.tagSelection(), query.filters(), after, SEARCH_BATCH)
                .flatMap(rows -> {
                    if (rows.isEmpty()) return Mono.just(new Results(List.copyOf(selected), null, false, Mode.SQL));
                    return readableFeed(principal, rows, requireEgress).collectList().flatMap(readable -> searchKeywordMatches(readable, query)
                            .flatMapMany(ids -> Flux.fromIterable(readable).filter(row -> ids.contains(row.summary().articleId()))
                                    .concatMap(row -> renderSearchMatch(row.summary(), query, true).map(match -> Map.entry(row, match)), 1))
                            .take(query.limit() - selected.size()).collectList()).flatMap(matches -> {
                        matches.forEach(match -> selected.add(match.getValue()));
                        boolean filled = selected.size() == query.limit();
                        boolean fullBatch = rows.size() == SEARCH_BATCH;
                        var last = filled ? matches.getLast().getKey() : rows.getLast();
                        var next = new ArticleJdbcStore.Cursor(last.time(), last.summary().articleId());
                        if (!filled && fullBatch && batch + 1 < SEARCH_SCAN_BATCHES) {
                            return searchPage(principal, query, tag, binding, requireEgress, next, batch + 1, selected);
                        }
                        boolean hasMore = fullBatch || filled && !last.equals(rows.getLast());
                        return Mono.just(new Results(List.copyOf(selected), hasMore ? searchCursors.encode(next, binding, scopes) : null,
                                !filled && fullBatch, Mode.SQL));
                    });
                });
    }

    private Mono<Set<String>> searchKeywordMatches(List<FeedCandidate> candidates, Query query) {
        if (candidates.isEmpty() || query.keyword().isEmpty()) {
            return Mono.just(candidates.stream().map(row -> row.summary().articleId()).collect(Collectors.toUnmodifiableSet()));
        }
        var keys = candidates.stream().map(row -> {
            var article = row.summary();
            return new Object[]{article.scope().tenantId(), article.scope().workspaceId(), article.articleId(), article.revisionNo()};
        }).toList();
        var match = "LOCATE(LOWER(:keyword), LOWER(d.title)) > 0";
        if (!query.titleOnly()) match = "(" + match + " OR LOCATE(LOWER(:keyword), LOWER(COALESCE(r.plain_text, ''))) > 0)";
        return database.sql("""
                SELECT d.id FROM arte_article_document d JOIN arte_article_revision r
                ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id AND r.article_id = d.id AND r.revision_no = d.current_revision
                WHERE d.state = 'ACTIVE' AND (d.tenant_id, d.workspace_id, d.id, d.current_revision) IN (:keys) AND
                """ + match).bind("keys", keys).bind("keyword", query.keyword()).mapValue(String.class).all().collect(Collectors.toUnmodifiableSet());
    }

    private Mono<Match> renderSearchMatch(Summary article, Query query, boolean strict) {
        return searchRevision(article, query, strict)
                .map(revision -> ArticleSearchService.formatMatch(article, ArticleDocumentCodec.readRevisionMetadata(revision.metadata()).metadata(),
                        revision.canonical(), revision.plainText(), query));
    }

    private Mono<SearchRevision> searchRevision(Summary article, Query query, boolean strict) {
        var sql = new StringBuilder("""
                SELECT r.metadata_snapshot, r.canonical_json, r.plain_text, r.content_digest, d.created_at, d.updated_at, d.author_display, l.folder_id
                FROM arte_article_revision r JOIN arte_article_document d
                ON d.tenant_id = r.tenant_id AND d.workspace_id = r.workspace_id AND d.id = r.article_id
                LEFT JOIN arte_article_location l ON l.tenant_id = d.tenant_id AND l.workspace_id = d.workspace_id AND l.article_id = d.id
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article AND r.revision_no = :revision
                """);
        var tags = searchTagFilters(sql, query.filters(), true);
        var statement = scoped(new Target(article.scope(), article.articleId()), sql.toString()).bind("revision", article.revisionNo());
        if (!tags.isEmpty()) statement = statement.bindValues(tags);
        var result = statement.map((row, metadata) -> new SearchRevision(row.get("metadata_snapshot", String.class), row.get("canonical_json", String.class),
                row.get("plain_text", String.class), row.get("content_digest", String.class), row.get("created_at", Instant.class), row.get("updated_at", Instant.class),
                row.get("author_display", String.class), row.get("folder_id", String.class))).one();
        return (strict && tags.isEmpty() ? result.switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))) : result)
                .publishOn(Schedulers.boundedElastic()).filter(revision -> matchingFacets(revision, query.filters()));
    }

    private Map<String, String> searchTagFilters(StringBuilder sql, Filters filters, boolean exact) {
        if (filters == null) return Map.of();
        var parameters = new LinkedHashMap<String, String>();
        for (String id : filters.tagIds()) {
            String parameter = "facet" + parameters.size();
            sql.append(feedTagPredicate(exact ? "CAST(t.id AS BINARY) = CAST(:" + parameter + " AS BINARY)" : "t.id = :" + parameter));
            parameters.put(parameter, id);
        }
        for (String name : filters.tagNames()) {
            String parameter = "facet" + parameters.size();
            String field = publicTags ? "t.normalized_name" : "t.name";
            sql.append(feedTagPredicate(exact ? "CAST(" + field + " AS BINARY) = CAST(:" + parameter + " AS BINARY)" : field + " = :" + parameter));
            parameters.put(parameter, publicTags ? ArticleOrganizationService.normalizeTag(name) : name);
        }
        return parameters;
    }

    private static boolean matchingFacets(SearchRevision revision, Filters filter) {
        if (filter == null) return true;
        int count = ArticleDocumentCodec.characterCount(revision.plainText());
        return (filter.author() == null || filter.author().equals(revision.author()))
                && (filter.catalogId() == null || filter.catalogId().equals(revision.catalog()))
                && (filter.minCharacterCount() == null || filter.minCharacterCount() <= count)
                && (filter.maxCharacterCount() == null || filter.maxCharacterCount() >= count)
                && (filter.updatedFrom() == null || !revision.updated().isBefore(filter.updatedFrom()))
                && (filter.updatedTo() == null || !revision.updated().isAfter(filter.updatedTo()))
                && (filter.createdFrom() == null || !revision.created().isBefore(filter.createdFrom()))
                && (filter.createdTo() == null || !revision.created().isAfter(filter.createdTo()));
    }

    /**
     * 已获读取权限的固定修订及筛选所需的当前元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 20:52 ✾
     */
    private record SearchRevision(String metadata, String canonical, String plainText, String digest, Instant created, Instant updated, String author, String catalog) {
    }

    private String feedTagPredicate(String filter) {
        String tables = publicTags ? "arte_platform_resource_tag dt JOIN arte_platform_tag t" : "arte_article_document_tag dt JOIN arte_article_tag t";
        String resource = publicTags ? "dt.resource_id = d.id AND dt.resource_type = 'article'" : "dt.article_id = d.id";
        return " AND EXISTS (SELECT 1 FROM " + tables + " " + """
                 ON t.tenant_id = dt.tenant_id AND t.workspace_id = dt.workspace_id AND t.id = dt.tag_id
                 WHERE dt.tenant_id = d.tenant_id AND dt.workspace_id = d.workspace_id AND
                 """ + resource + " AND " + filter + ")";
    }

    private Mono<Feed> feedResult(List<Summary> selected, String next) {
        return withRevisionMetadata(selected).map(items -> new Feed(items, next));
    }

    private Mono<List<Summary>> withRevisionMetadata(List<Summary> selected) {
        if (selected.isEmpty()) return Mono.just(List.of());
        return database.sql("""
                        SELECT article_id, metadata_snapshot FROM arte_article_revision
                        WHERE (tenant_id, workspace_id, article_id, revision_no) IN (:revisions)
                        """).bind("revisions", selected.stream().map(item -> new Object[]{item.scope().tenantId(),
                        item.scope().workspaceId(), item.articleId(), item.revisionNo()}).toList())
                .map((row, metadata) -> Map.entry(row.get("article_id", String.class),
                        ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class))))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .map(metadata -> selected.stream().map(item -> {
                    var revision = metadata.get(item.articleId());
                    return revision == null || revision.metadata() == null ? item : item.withMetadata(revision.metadata());
                }).toList());
    }

    @Override
    public Mono<DetachedCatalogPage> detachedCatalog(Authentication auth, String cursor, int limit) {
        PlatformChecks.require(limit >= 1 && limit <= CATALOG_BATCH, "invalid catalog page size");
        return displayRead(auth, principal -> catalogPage(principal, catalogCursors.decodeCatalog(cursor, principal.subjectId()), limit,
                CATALOG_SCAN_BATCHES, new ArrayList<>(), new ArrayList<>()));
    }

    @Override
    public Mono<JoinPreview> joinPreview(Authentication authentication, Container container) {
        return displayRead(authentication, principal -> articles.joinPreview(principal, container));
    }

    @Override
    public Mono<List<ShareRule>> sharingRules(Authentication authentication, Container container) {
        return authenticated(authentication, principal -> articles.sharingRules(principal, container));
    }

    @Override
    public Mono<SharePreview> sharingPreview(Authentication authentication, Container container, long page, Recipient recipient, Instant expiresAt) {
        if (page < 1 || page > 100) throw new IllegalArgumentException("invalid preview page");
        var type = container.resource().type();
        if (!ARTICLE_FOLDER.equals(type) && !COLLECTION.equals(type)) {
            throw new IllegalArgumentException("sharing container must be a folder or collection");
        }
        var preview = displayRead(authentication, principal -> articles.sharingPreview(principal, container, page));
        return recipient == null ? preview
                : preview.flatMap(result -> articles.qualifySharingPreview(authentication, container, result, recipient, expiresAt));
    }

    @Override
    public Mono<RuleStatus> sharingRuleStatus(Authentication authentication, Scope scope, String id) {
        return authenticated(authentication, principal -> articles.sharingRuleStatus(principal, scope, id));
    }

    @Override
    public Mono<AccessView> shareAccess(Authentication authentication, Container container) {
        return authenticated(authentication, principal -> articles.shareAccess(principal, container));
    }

    @Override
    public Mono<AccessView> managedResourceAccess(Authentication authentication, Container container) {
        return authenticated(authentication, principal -> articles.managedResourceAccess(principal, container));
    }

    @Override
    public Mono<PageResult<GrantView>> shareGrants(Authentication authentication, Container container, PageQuery page, boolean issued) {
        return authenticated(authentication, principal -> articles.shareGrants(principal, container, page, issued));
    }

    @Override
    public Mono<GrantResult> ownShareGrants(Authentication authentication, Container container) {
        return authenticated(authentication, principal -> articles.ownShareGrants(principal, container));
    }

    private <T> Mono<T> displayRead(Authentication auth, Function<Principal, Mono<T>> read) {
        return transactions.required(() -> identities.requireCurrentActor(auth))
                .flatMap(current -> snapshot(current.actor().principal(), () -> read.apply(current.actor().principal())));
    }

    private <T> Mono<T> snapshot(Principal principal, Supplier<Mono<T>> read) {
        return transactions.readOnly(() -> identities.displayName(principal.subjectId())
                .switchIfEmpty(Mono.error(() -> new AccessDeniedException("Article actor is no longer active")))
                .then(Mono.defer(read)));
    }

    private Mono<DetachedCatalogPage> catalogPage(Principal principal, CatalogCursor cursor, int limit, int batches,
                                                  List<Folder> folders, List<Summary> summaries) {
        boolean articlePhase = cursor.articles();
        return catalogCandidates(cursor).flatMap(rows -> {
            var scopes = rows.stream().map(CatalogCandidate::scope).collect(Collectors.toUnmodifiableSet());
            int remaining = limit - folders.size() - summaries.size();
            return articles.displayWorkspaces(principal, scopes).flatMap(snapshots -> Flux.fromIterable(rows)
                    .concatMap(candidate -> snapshots.getOrDefault(candidate.scope(), Mono.empty())
                            .flatMap(snapshot -> detached(principal, candidate, snapshot, articlePhase)).filter(Boolean::booleanValue)
                            .map(allowed -> candidate).onErrorResume(PlatformException.class, failure ->
                                    failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                                            ? Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE)) : Mono.empty()), 1)
                    .take(remaining).collectList()).flatMap(visible -> Flux.fromIterable(visible).concatMap(candidate -> {
                        var target = new Target(candidate.scope(), candidate.id());
                        return articlePhase ? catalogSummary(target).doOnNext(summaries::add).then()
                                : catalogFolder(target).doOnNext(folders::add).then();
                    }, 1).then(Mono.defer(() -> {
                        boolean filled = visible.size() == remaining;
                        boolean shortBatch = rows.size() < CATALOG_BATCH;
                        if (articlePhase && shortBatch && (!filled || visible.getLast().equals(rows.getLast()))) {
                            return catalogResult(folders, summaries, null);
                        }
                        String after = filled ? visible.getLast().id() : rows.isEmpty() ? cursor.id() : rows.getLast().id();
                        var next = !filled && shortBatch ? new CatalogCursor(true, "") : new CatalogCursor(articlePhase, after);
                        if (filled || batches == 1) {
                            return catalogResult(folders, summaries, catalogCursors.encodeCatalog(next, principal.subjectId()));
                        }
                        return catalogPage(principal, next, limit, batches - 1, folders, summaries);
                    })));
        });
    }

    private Mono<List<CatalogCandidate>> catalogCandidates(CatalogCursor cursor) {
        String sql = cursor.articles() ? """
                SELECT d.tenant_id, d.workspace_id, d.id, l.folder_id AS parent_id, l.article_id AS placed_id
                FROM arte_article_document d LEFT JOIN arte_article_location l ON l.tenant_id = d.tenant_id
                  AND l.workspace_id = d.workspace_id AND l.article_id = d.id
                WHERE d.id > :after AND d.state = 'ACTIVE' ORDER BY d.id LIMIT :limit
                """ : """
                SELECT tenant_id, workspace_id, id, parent_id, id AS placed_id FROM arte_article_folder
                WHERE id > :after AND state = 'ACTIVE' ORDER BY id LIMIT :limit
                """;
        return database.sql(sql).bind("after", cursor.id()).bind("limit", CATALOG_BATCH).map((row, metadata) ->
                new CatalogCandidate(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                        row.get("id", String.class), row.get("parent_id", String.class), row.get("placed_id", String.class) != null))
                .all().collectList();
    }

    private Mono<Boolean> detached(Principal principal, CatalogCandidate candidate, WorkspaceSnapshot snapshot, boolean articlePhase) {
        var target = new Target(candidate.scope(), candidate.id());
        var read = articlePhase ? articles.requireReadInSnapshot(principal, target, snapshot)
                : articles.requireFolderReadInSnapshot(principal, target, snapshot);
        return catalogAllowed(read).flatMap(readable -> {
            if (!readable) return Mono.just(false);
            if (!candidate.placed()) return Mono.just(true);
            if (candidate.parentId() == null) {
                return Mono.just(DefaultRolePermissions.workspace(WORKSPACE_READ, snapshot) != AccessReasonEnum.ALLOWED);
            }
            return catalogAllowed(articles.requireFolderReadInSnapshot(principal, new Target(candidate.scope(), candidate.parentId()), snapshot))
                    .map(parentReadable -> !parentReadable);
        });
    }

    private static Mono<Boolean> catalogAllowed(Mono<Void> permission) {
        return permission.thenReturn(true).onErrorResume(PlatformException.class, failure ->
                failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE ? Mono.error(failure) : Mono.just(false));
    }

    private Mono<Folder> catalogFolder(Target target) {
        return scoped(target, """
                        SELECT name, sort_rank, version FROM arte_article_folder
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                        """).map((row, metadata) -> new Folder(target.scope(), target.articleId(), null, row.get("name", String.class),
                        row.get("sort_rank", Long.class), row.get("version", Long.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Summary> catalogSummary(Target target) {
        return scoped(target, """
                        SELECT title, author_display, updated_by, version, current_revision, updated_at FROM arte_article_document
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                        """).map((row, metadata) -> new Summary(target.scope(), target.articleId(), row.get("title", String.class),
                        row.get("author_display", String.class), row.get("updated_by", String.class), row.get("version", Long.class),
                        row.get("current_revision", Long.class), row.get("updated_at", Instant.class), null))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<DetachedCatalogPage> catalogResult(List<Folder> folders, List<Summary> summaries, String next) {
        return withRevisionMetadata(summaries).map(items -> new DetachedCatalogPage(List.copyOf(folders), items, next));
    }

    /**
     * 文章候选与当前视图采用的排序时间。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 12:38 ✾
     */
    private record FeedCandidate(Summary summary, Instant time) { }

    @Override
    public Mono<Viewer> session(Authentication authentication) {
        var identity = identities.requireCurrentActor(authentication);
        return transactions.required(() -> identity.map(current -> new Viewer(current.actor().principal().subjectId(), current.accountName())));
    }

    @Override
    public Mono<Detail> get(Authentication authentication, Target target) {
        return authenticated(authentication, principal -> detail(principal, target));
    }

    @Override
    public Mono<Restriction> restriction(Authentication authentication, Target target) {
        return authenticated(authentication, principal -> articles.restriction(principal, target));
    }

    @Override
    public Mono<Folder> folder(Authentication authentication, Scope scope, String folderId) {
        var target = new Target(scope, folderId);
        return authenticated(authentication, principal -> articles.folder(principal, target));
    }

    @Override
    public Mono<Position> position(Authentication authentication, Target target) {
        return authenticated(authentication, principal -> articles.articleReadSnapshot(principal, target).flatMap(snapshot -> scoped(target, """
                        SELECT folder_id, sort_rank, version FROM arte_article_location
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article FOR SHARE
                        """).map((row, metadata) -> new Position(target.articleId(), row.get("folder_id", String.class),
                        row.get("sort_rank", Long.class), row.get("version", Long.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(position -> {
                    if (position.folderId() == null) return Mono.just(position);
                    return articles.folderReadable(principal, new Target(target.scope(), position.folderId()), snapshot)
                            .map(readable -> readable ? position : new Position(target.articleId(), null, 0, position.version()));
                })));
    }

    @Override
    public Mono<Tags> tags(Authentication authentication, Target target) {
        return inArticle(authentication, target, principal -> articles.tags(target));
    }

    @Override
    public Mono<Notices> notices(Authentication auth, Target target, Long after) {
        if (after != null && after < 0) return Mono.error(new IllegalArgumentException("invalid notice cursor"));
        return inArticle(auth, target, principal -> {
            if (after == null) {
                return scoped(target, """
                                SELECT COALESCE(MAX(sequence_no), 0) FROM arte_article_notice
                                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                                """).mapValue(Long.class).one().map(latest -> new Notices(List.of(), latest));
            }
            return scoped(target, """
                            SELECT sequence_no, kind, created_at FROM arte_article_notice
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND sequence_no > :after
                            ORDER BY sequence_no LIMIT 50
                            """).bind("after", after).map((row, metadata) -> new Notice(row.get("sequence_no", Long.class),
                            row.get("kind", String.class), row.get("created_at", Instant.class))).all()
                    .collectList().map(items -> new Notices(items, items.isEmpty() ? after : items.getLast().sequence()));
        });
    }

    @Override
    public Mono<Status> projectionStatus(Authentication auth, Scope scope, boolean indexAvailable) {
        return authenticated(auth, principal -> articles.projectionWorkspace(principal, scope).then(database.sql("""
                        SELECT s.state, s.active_generation, s.build_generation, s.version, s.phase, s.indexed_count, s.error_code,
                               work.pending, work.failed, work.indexed, work.oldest_pending_at
                        FROM (SELECT COUNT(CASE WHEN state IN ('PENDING','RUNNING') THEN 1 END) AS pending,
                                     COUNT(CASE WHEN state = 'FAILED' THEN 1 END) AS failed,
                                     COUNT(applied_version) AS indexed,
                                     MIN(CASE WHEN state IN ('PENDING','RUNNING') THEN run_at END) AS oldest_pending_at
                              FROM arte_article_search_work WHERE tenant_id = :tenant AND workspace_id = :space) work
                        LEFT JOIN arte_article_search_scope s ON s.tenant_id = :tenant AND s.workspace_id = :space
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).map((row, metadata) ->
                        new Status(R2dbcArticleRevisionProjections.rebuildRow(scope, row), row.get("pending", Long.class),
                                row.get("failed", Long.class), row.get("indexed", Long.class), row.get("oldest_pending_at", Instant.class), indexAvailable)).one()));
    }

    @Override
    public Mono<List<Summary>> trashed(Authentication auth, Scope scope, PageQuery page) {
        int limit = Math.toIntExact(page.size());
        long skip = (page.current() - 1) * page.size();
        return authenticated(auth, principal -> articles.folderOptionsWorkspace(principal, scope, false)
                .onErrorResume(PlatformException.class, failure -> switch (failure.getCode()) {
                    case NOT_FOUND, TENANT_INACTIVE, SPACE_READ_ONLY, ACCESS_DENIED -> Mono.empty();
                    default -> Mono.error(failure);
                }).flatMap(snapshot -> trashedPage(principal, snapshot, scope, "", skip, limit, new ArrayList<>(limit)))
                .defaultIfEmpty(List.of()));
    }

    private Mono<List<Summary>> trashedPage(Principal principal, WorkspaceSnapshot snapshot, Scope scope, String after,
                                            long skip, int limit, List<Summary> result) {
        return database.sql("""
                        SELECT id, title, author_display, updated_by, version, current_revision, updated_at
                        FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :space AND state = 'TRASHED'
                          AND id > :after ORDER BY id LIMIT :limit FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("after", after).bind("limit", TRASH_BATCH)
                .map((row, metadata) -> new Summary(scope, row.get("id", String.class), row.get("title", String.class),
                        row.get("author_display", String.class), row.get("updated_by", String.class), row.get("version", Long.class),
                        row.get("current_revision", Long.class), row.get("updated_at", Instant.class), null))
                .all().collectList().flatMap(rows -> Flux.fromIterable(rows)
                        .concatMap(row -> articles.requireRestorableArticle(principal, snapshot, new Target(scope, row.articleId())).thenReturn(row)
                                .onErrorResume(PlatformException.class, error -> Mono.empty()), 1)
                        .take(Math.min(skip, rows.size()) + limit - result.size()).collectList().flatMap(visible -> {
                            int start = Math.toIntExact(Math.min(skip, visible.size()));
                            result.addAll(visible.subList(start, visible.size()));
                            return rows.size() < TRASH_BATCH || result.size() == limit ? Mono.just(result)
                                    : trashedPage(principal, snapshot, scope, rows.getLast().articleId(), skip - start, limit, result);
                        }));
    }

    @Override
    public Mono<FolderContents> folders(Authentication auth, Scope scope, String parentId, PageQuery page, boolean trashed) {
        return authenticated(auth, principal -> {
            var visible = parentId == null ? articles.folderOptionsWorkspace(principal, scope, false)
                    .onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND))
                    : articles.requireFolderRead(principal, new Target(scope, parentId));
            return visible.flatMap(snapshot -> {
                int limit = Math.toIntExact(page.size());
                long skip = (page.current() - 1) * page.size();
                return visibleFolderPage(limit, skip, 0, new ArrayList<>(limit),
                        offset -> folderEntries(scope, parentId, trashed, offset),
                        rows -> articles.allowedFolders(snapshot, rows.stream().map(Folder::id).toList(), trashed)
                                .map(ids -> rows.stream().filter(row -> ids.contains(row.id())).toList()))
                        .flatMap(found -> trashed ? Flux.fromIterable(found).concatMap(folder -> articles.redactFolderParent(principal, folder, snapshot), 1)
                                .collectList().map(folders -> new FolderContents(folders, List.of()))
                                : visibleFolderPage(limit, skip, 0, new ArrayList<String>(limit),
                                        offset -> folderArticleIds(scope, parentId, offset),
                                        ids -> readableArticles(principal, snapshot, scope, ids).collectList())
                                .flatMap(ids -> folderArticleSummaries(scope, ids))
                                .map(summaries -> new FolderContents(found, summaries)));
            });
        });
    }

    private static <T> Mono<List<T>> visibleFolderPage(int pageSize, long skip, long offset, List<T> found,
                                                       LongFunction<Mono<List<T>>> read, Function<List<T>, Mono<List<T>>> authorize) {
        return read.apply(offset).flatMap(rows -> authorize.apply(rows).flatMap(visible -> {
            int start = Math.toIntExact(Math.min(visible.size(), skip));
            int count = Math.min(pageSize - found.size(), visible.size() - start);
            found.addAll(visible.subList(start, start + count));
            return rows.size() < FOLDER_CONTENT_BATCH || found.size() == pageSize ? Mono.just(found)
                    : visibleFolderPage(pageSize, skip - start, offset + FOLDER_CONTENT_BATCH, found, read, authorize);
        }));
    }

    private Mono<List<Folder>> folderEntries(Scope scope, String parent, boolean trashed, long offset) {
        String condition = trashed ? "state = 'TRASHED' ORDER BY updated_at DESC, id" : "state = 'ACTIVE' AND parent_id <=> :parent ORDER BY sort_rank, id";
        var query = database.sql("""
                        SELECT id, parent_id, name, sort_rank, version FROM arte_article_folder
                        WHERE tenant_id = :tenant AND workspace_id = :space AND
                        """ + condition + " LIMIT :limit OFFSET :offset FOR SHARE")
                .bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("limit", FOLDER_CONTENT_BATCH).bind("offset", offset);
        if (!trashed) query = parent == null ? query.bindNull("parent", String.class) : query.bind("parent", parent);
        return query.map((row, metadata) -> new Folder(scope, row.get("id", String.class), row.get("parent_id", String.class),
                row.get("name", String.class), row.get("sort_rank", Long.class), row.get("version", Long.class))).all().collectList();
    }

    private Mono<List<String>> folderArticleIds(Scope scope, String parent, long offset) {
        var query = database.sql("""
                        SELECT l.article_id FROM arte_article_location l JOIN arte_article_document d
                          ON d.tenant_id = l.tenant_id AND d.workspace_id = l.workspace_id AND d.id = l.article_id
                        WHERE l.tenant_id = :tenant AND l.workspace_id = :space AND d.state = 'ACTIVE' AND l.folder_id <=> :parent
                        ORDER BY l.sort_rank, l.article_id LIMIT :limit OFFSET :offset FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("limit", FOLDER_CONTENT_BATCH).bind("offset", offset);
        return (parent == null ? query.bindNull("parent", String.class) : query.bind("parent", parent)).mapValue(String.class).all().collectList();
    }

    private Mono<List<Summary>> folderArticleSummaries(Scope scope, List<String> ids) {
        if (ids.isEmpty()) return Mono.just(List.of());
        return database.sql("""
                        SELECT d.id, d.title, d.author_display, d.updated_by, d.version, d.current_revision, d.updated_at, r.metadata_snapshot
                        FROM arte_article_document d LEFT JOIN arte_article_revision r ON r.tenant_id = d.tenant_id
                          AND r.workspace_id = d.workspace_id AND r.article_id = d.id AND r.revision_no = d.current_revision
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id IN (:ids) FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("ids", ids).map((row, metadata) -> {
                    var summary = new Summary(scope, row.get("id", String.class), row.get("title", String.class), row.get("author_display", String.class),
                            row.get("updated_by", String.class), row.get("version", Long.class), row.get("current_revision", Long.class),
                            row.get("updated_at", Instant.class), null);
                    String saved = row.get("metadata_snapshot", String.class);
                    return saved == null ? summary : summary.withMetadata(ArticleDocumentCodec.readRevisionMetadata(saved).metadata());
                }).all().collectMap(Summary::articleId).map(summaries -> {
                    if (summaries.size() != ids.size()) throw new ArticleFailure(NOT_FOUND);
                    return ids.stream().map(summaries::get).toList();
                });
    }

    private Flux<String> readableArticles(Principal principal, WorkspaceSnapshot snapshot, Scope scope, List<String> ids) {
        return Flux.fromIterable(ids).concatMap(id -> articles.requireRead(principal, new Target(scope, id), snapshot).thenReturn(id)
                .onErrorResume(ArticleFailure.class, error -> error.code() == NOT_FOUND ? Mono.empty() : Mono.error(error)), 1);
    }

    @Override
    public Mono<CollectionView> collection(Authentication auth, Container input) {
        var ref = input.resource();
        if (!COLLECTION.equals(ref.type())) return Mono.error(new IllegalArgumentException("collection resource required"));
        var target = new Target(input.scope(), ref.resourceId());
        return authenticated(auth, principal -> articles.requireCollectionRead(principal, input.scope(), ref)
                .then(scoped(target, """
                        SELECT name, description, cover_ref, version, membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR SHARE
                        """).map((row, metadata) -> collectionRow(input.scope(), ref, row)).one())
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))));
    }

    @Override
    public Mono<PageResult<CollectionView>> collections(Authentication auth, Scope scope, PageQuery page, boolean trashed) {
        return authenticated(auth, principal -> articles.folderOptionsWorkspace(principal, scope, false)
                .onErrorResume(PlatformException.class, ignored -> Mono.empty())
                .flatMap(snapshot -> collections(snapshot, page, trashed, "", 0, new ArrayList<>(Math.toIntExact(page.size()))))
                .defaultIfEmpty(new PageResult<>(page.current(), page.size(), 0, List.of())));
    }

    private Mono<PageResult<CollectionView>> collections(WorkspaceSnapshot snapshot, PageQuery page, boolean trashed,
                                                         String after, long total, List<CollectionView> selected) {
        var scope = snapshot.workspace().scope();
        long offset = (page.current() - 1) * page.size();
        return database.sql("""
                        SELECT id, name, description, cover_ref, version, membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = :state AND id > :after
                        ORDER BY id LIMIT :limit FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("state", trashed ? "TRASHED" : "ACTIVE")
                .bind("after", after).bind("limit", COLLECTION_BATCH).map((row, metadata) -> collectionRow(scope,
                        new ResourceRef(scope.tenantId(), COLLECTION, row.get("id", String.class)), row)).all().collectList()
                .flatMap(rows -> articles.allowedCollections(snapshot, rows.stream().map(R2dbcArticleWritingQueries::collectionId).toList(), trashed)
                        .flatMap(allowed -> {
                            long visible = total;
                            for (var row : rows) {
                                if (allowed.contains(collectionId(row)) && visible++ >= offset && selected.size() < page.size()) selected.add(row);
                            }
                            return rows.size() < COLLECTION_BATCH ? Mono.just(new PageResult<>(page.current(), page.size(), visible, selected))
                                    : collections(snapshot, page, trashed, collectionId(rows.getLast()), visible, selected);
                        }));
    }

    private static CollectionView collectionRow(Scope scope, ResourceRef ref, Row row) {
        var collection = new ResourceCollection(scope, ref, ARTICLE, row.get("name", String.class), row.get("description", String.class),
                row.get("version", Long.class), row.get("membership_version", Long.class));
        return new CollectionView(collection, row.get("cover_ref", String.class));
    }

    private static String collectionId(CollectionView view) {
        return view.collection().resource().resourceId();
    }

    @Override
    public Mono<MemberPage> collectionMembers(Authentication auth, Container container, PageQuery page) {
        return authenticated(auth, principal -> collectionMembers(container, page, principal));
    }

    @Override
    public Mono<Map<String, String>> collectionMemberTitles(Authentication auth, Container container, PageQuery page) {
        return authenticated(auth, principal -> collectionMembers(container, page, principal).flatMap(members -> {
            var ids = members.members().records().stream().map(ResourceRef::resourceId).toList();
            if (ids.isEmpty()) return Mono.just(Map.of());
            var scope = container.scope();
            return database.sql("""
                            SELECT id, title FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :space
                              AND id IN (:ids) FOR SHARE
                            """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("ids", ids)
                    .map((row, metadata) -> Map.entry(row.get("id", String.class), row.get("title", String.class))).all()
                    .collectMap(Map.Entry::getKey, Map.Entry::getValue).map(titles -> {
                        if (titles.size() != ids.size()) throw new ArticleFailure(NOT_FOUND);
                        Map<String, String> ordered = new LinkedHashMap<>();
                        ids.forEach(id -> ordered.put(id, titles.get(id)));
                        return ordered;
                    });
        }));
    }

    private Mono<MemberPage> collectionMembers(Container input, PageQuery page, Principal principal) {
        var ref = input.resource();
        if (!COLLECTION.equals(ref.type())) return Mono.error(new IllegalArgumentException("collection resource required"));
        var target = new Target(input.scope(), ref.resourceId());
        return articles.requireCollectionRead(principal, input.scope(), ref).flatMap(snapshot -> scoped(target, """
                        SELECT membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR SHARE
                        """).mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(version -> collectionMembers(target, principal, snapshot, page, 0, 0, new ArrayList<>(Math.toIntExact(page.size())))
                        .map(members -> new MemberPage(version, members))));
    }

    private Mono<PageResult<ResourceRef>> collectionMembers(Target container, Principal principal, WorkspaceSnapshot snapshot, PageQuery page,
                                                            long offset, long total, List<ResourceRef> selected) {
        long start = (page.current() - 1) * page.size();
        var scope = container.scope();
        return scoped(container, """
                        SELECT article_id FROM arte_article_collection_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND active_slot = 1
                        ORDER BY sort_rank, article_id LIMIT :limit OFFSET :offset FOR SHARE
                        """).bind("limit", COLLECTION_BATCH).bind("offset", offset).mapValue(String.class).all().collectList()
                .flatMap(rows -> readableArticles(principal, snapshot, scope, rows)
                        .collectList().flatMap(allowed -> {
                            long visible = total;
                            for (String id : allowed) {
                                if (visible++ >= start && selected.size() < page.size()) {
                                    selected.add(new ResourceRef(scope.tenantId(), ARTICLE, id));
                                }
                            }
                            return rows.size() < COLLECTION_BATCH ? Mono.just(new PageResult<>(page.current(), page.size(), visible, selected))
                                    : collectionMembers(container, principal, snapshot, page, offset + COLLECTION_BATCH, visible, selected);
                        }));
    }

    @Override
    public Mono<FolderOptions> folderOptions(Authentication authentication, Scope scope, String cursor, boolean creating) {
        return authenticated(authentication, principal -> articles.folderOptionsWorkspace(principal, scope, creating)
                .onErrorMap(PlatformException.class, ignored -> new ArticleFailure(ACCESS_DENIED))
                .flatMap(snapshot -> {
                    String subject = (creating ? "create:" : "move:") + principal.subjectId();
                    var decoded = folderCursors.decode(cursor, subject, List.of(scope));
                    return folderOptions(snapshot, subject, decoded == null ? "" : decoded.articleId(),
                            new ArrayList<>(FOLDER_OPTION_PAGE_SIZE), FOLDER_OPTION_SCAN_BATCHES);
                }));
    }

    private Mono<FolderOptions> folderOptions(WorkspaceSnapshot snapshot, String subject, String after, List<FolderOption> found, int batches) {
        var scope = snapshot.workspace().scope();
        return database.sql("""
                        SELECT id, name FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space
                          AND state = 'ACTIVE' AND id > :after ORDER BY id LIMIT :limit FOR SHARE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("after", after)
                .bind("limit", FOLDER_OPTION_BATCH).map((row, metadata) -> new FolderOption(row.get("id", String.class), row.get("name", String.class)))
                .all().collectList().flatMap(rows -> articles.allowedFolderOptions(snapshot, rows.stream().map(FolderOption::id).toList())
                        .flatMap(visible -> {
                            for (int index = 0; index < rows.size(); index++) {
                                var row = rows.get(index);
                                if (!visible.contains(row.id())) continue;
                                found.add(row);
                                if (found.size() == FOLDER_OPTION_PAGE_SIZE) {
                                    boolean canContinue = index + 1 < rows.size() || rows.size() == FOLDER_OPTION_BATCH;
                                    return Mono.just(new FolderOptions(found, canContinue ? folderCursor(scope, subject, row.id()) : null));
                                }
                            }
                            if (rows.size() < FOLDER_OPTION_BATCH) return Mono.just(new FolderOptions(found, null));
                            String last = rows.getLast().id();
                            return batches == 1 ? Mono.just(new FolderOptions(found, folderCursor(scope, subject, last)))
                                    : folderOptions(snapshot, subject, last, found, batches - 1);
                        }));
    }

    private String folderCursor(Scope scope, String subject, String id) {
        return folderCursors.encode(new ArticleJdbcStore.Cursor(Instant.EPOCH, id), subject, List.of(scope));
    }

    @Override
    public Mono<List<Discussion>> threads(Authentication authentication, Target target, PageQuery page, String selectedThreadId) {
        return inArticle(authentication, target, principal -> discussionRevision(target).flatMap(revision ->
                        discussionThreads(target, page, selectedThreadId).flatMap(threads -> discussionComments(target, threads)
                                .map(comments -> new DiscussionRows(revision, threads, comments)))))
                .publishOn(Schedulers.parallel()).map(rows -> {
                    var canonical = ArticleAnchors.document(rows.revision().canonical());
                    return rows.threads().stream().map(thread -> {
                        var valid = ArticleAnchors.validSegments(thread.anchor(), canonical);
                        var view = new ThreadView(thread.id(), target, thread.anchor(), thread.creator(), thread.state(),
                                valid.size() != thread.anchor().additionalSegments().size() + 1, thread.version(), thread.createdAt());
                        return new Discussion(view, rows.comments().getOrDefault(thread.id(), List.of()), rows.revision().number(), valid);
                    }).toList();
                });
    }

    @Override
    public Mono<List<Comment>> replies(Authentication authentication, Target target, PageQuery page, String threadId) {
        return inArticle(authentication, target, principal -> Mono.defer(() -> thread(target, threadId)).then(scoped(target, """
                        SELECT id, thread_id, author_id, body, state, version, created_at, updated_at FROM arte_article_comment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND thread_id = :thread
                          AND state = 'ACTIVE' ORDER BY created_at, id LIMIT :limit OFFSET :offset FOR SHARE
                        """).bind("thread", threadId).bind("limit", page.size()).bind("offset", (page.current() - 1) * page.size())
                        .map((row, metadata) -> comment(row)).all().collectList()));
    }

    private Mono<DiscussionRevision> discussionRevision(Target target) {
        return scoped(target, """
                        SELECT r.revision_no, r.canonical_json FROM arte_article_document d
                        JOIN arte_article_revision r ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id
                            AND r.article_id = d.id AND r.revision_no = d.current_revision
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article FOR SHARE
                        """).map((row, metadata) -> new DiscussionRevision(row.get("revision_no", Long.class), row.get("canonical_json", String.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<List<ThreadView>> discussionThreads(Target target, PageQuery page, String selectedThreadId) {
        if (selectedThreadId != null) return thread(target, selectedThreadId).map(List::of);
        return scoped(target, """
                        SELECT id, anchor_json, creator, state, version, created_at FROM arte_article_comment_thread
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND state <> 'DELETED'
                        ORDER BY created_at, id LIMIT :limit OFFSET :offset FOR SHARE
                        """).bind("limit", page.size()).bind("offset", (page.current() - 1) * page.size())
                .map((row, metadata) -> threadRow(target, row, json)).all().collectList();
    }

    private Mono<ThreadView> thread(Target target, String threadId) {
        ArticleContracts.resourceId(threadId);
        return scoped(target, """
                        SELECT id, anchor_json, creator, state, version, created_at FROM arte_article_comment_thread
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :thread
                          AND state <> 'DELETED' FOR SHARE
                        """).bind("thread", threadId).map((row, metadata) -> threadRow(target, row, json)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    static ThreadView threadRow(Target target, Row row, PlatformJson json) {
        return new ThreadView(row.get("id", String.class), target, json.read(row.get("anchor_json", String.class), Anchor.class),
                row.get("creator", String.class), row.get("state", String.class), false, row.get("version", Long.class), row.get("created_at", Instant.class));
    }

    private Mono<Map<String, List<Comment>>> discussionComments(Target target, List<ThreadView> threads) {
        if (threads.isEmpty()) return Mono.just(Map.of());
        return scoped(target, """
                        SELECT id, thread_id, author_id, body, state, version, created_at, updated_at FROM (
                            SELECT id, thread_id, author_id, body, state, version, created_at, updated_at,
                                   ROW_NUMBER() OVER (PARTITION BY thread_id ORDER BY created_at, id) AS position_in_thread
                            FROM arte_article_comment WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                              AND thread_id IN (:threads) AND state = 'ACTIVE'
                        ) discussion_comment WHERE position_in_thread <= 50 ORDER BY thread_id, position_in_thread
                        """).bind("threads", threads.stream().map(ThreadView::id).toList()).map((row, metadata) -> comment(row)).all()
                .collect(java.util.HashMap::new, (result, comment) ->
                        result.computeIfAbsent(comment.threadId(), ignored -> new ArrayList<>()).add(comment));
    }

    static Comment comment(Row row) {
        return new Comment(row.get("id", String.class), row.get("thread_id", String.class), row.get("author_id", String.class),
                row.get("body", String.class), row.get("state", String.class), row.get("version", Long.class),
                row.get("created_at", Instant.class), row.get("updated_at", Instant.class));
    }

    /**
     * 批注锚点校对使用的文章正文及其修订号。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:07 ✾
     */
    private record DiscussionRevision(long number, String canonical) { }

    /**
     * 在同一事务内读取的正文修订、批注线程和回复。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:07 ✾
     */
    private record DiscussionRows(DiscussionRevision revision, List<ThreadView> threads, Map<String, List<Comment>> comments) { }

    @Override
    public Mono<Detail> locate(Authentication authentication, String articleId) {
        ArticleContracts.resourceId(articleId);
        return authenticated(authentication, principal -> database.sql("""
                        SELECT tenant_id, workspace_id FROM arte_article_document WHERE id = :article
                        """).bind("article", articleId).map((row, metadata) ->
                        new Target(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)), articleId)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(target -> detail(principal, target)));
    }

    private Mono<Detail> detail(Principal principal, Target target) {
        return articles.readableActions(principal, target, DETAIL_ACTIONS).flatMap(actions -> scoped(target, """
                        SELECT d.title, d.author_display, d.updated_by, d.version, d.current_revision,
                            d.updated_at AS article_updated, d.created_at AS article_created, r.revision_no,
                            r.origin_kind, r.created_by, r.created_at, r.metadata_snapshot, r.document_schema, r.canonical_json,
                            r.content_digest, r.plain_text
                        FROM arte_article_document d JOIN arte_article_revision r ON r.tenant_id = d.tenant_id
                            AND r.workspace_id = d.workspace_id AND r.article_id = d.id AND r.revision_no = d.current_revision
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article FOR SHARE
                        """).map((row, metadata) -> detailRow(target, row, actions)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(this::withNames));
    }

    private static Detail detailRow(Target target, Row row, Set<Action> actions) {
        var saved = ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class));
        var revision = new Revision(summary(row, saved.title(), List.of()), saved.metadata(),
                new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class)));
        var data = new ArticleJdbcStore.RevisionData(revision, row.get("content_digest", String.class), row.get("plain_text", String.class));
        var article = new Summary(target.scope(), target.articleId(), row.get("title", String.class), row.get("author_display", String.class),
                row.get("updated_by", String.class), row.get("version", Long.class), row.get("current_revision", Long.class),
                row.get("article_updated", Instant.class), null).withMetadata(saved.metadata());
        boolean editable = actions.contains(ARTICLE_EDIT), commentable = actions.contains(ARTICLE_COMMENT);
        boolean share = actions.contains(ARTICLE_SHARE), manage = actions.contains(RESOURCE_ACCESS_MANAGE);
        boolean fullControl = editable && commentable && share && manage && actions.contains(ARTICLE_DELETE);
        return new Detail(article, saved.metadata(), revision.document(), data.characterCount(), editable, commentable, share || manage,
                actions.contains(ARTICLE_EXPORT), row.get("article_created", Instant.class), fullControl, null, null);
    }

    private Mono<Detail> withNames(Detail detail) {
        String author = detail.article().author(), updated = detail.article().updatedBy();
        return identities.displayName(author).singleOptional().flatMap(name -> author.equals(updated)
                ? Mono.just(detail.withLoginNames(name.orElse(null), name.orElse(null)))
                : identities.displayName(updated).singleOptional().map(other -> detail.withLoginNames(name.orElse(null), other.orElse(null))));
    }

    @Override
    public Mono<List<HistoryEntry>> history(Authentication authentication, Target target, Long before) {
        return inArticle(authentication, target, principal -> scoped(target, """
                        SELECT revision_no, metadata_snapshot, origin_kind, created_by, created_at FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no < :before
                        ORDER BY revision_no DESC LIMIT 50
                        """).bind("before", before == null ? Long.MAX_VALUE : before).map((row, metadata) ->
                        summary(row, ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class)).title(), List.of()))
                .all().collectList().flatMap(rows -> historyEntries(target, rows)));
    }

    private Mono<List<HistoryEntry>> historyEntries(Target target, List<RevisionSummary> rows) {
        if (rows.isEmpty()) return Mono.just(List.of());
        return scoped(target, """
                        SELECT revision_no, name FROM arte_article_revision_checkpoint
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no BETWEEN :from AND :until
                        ORDER BY created_at, id
                        """).bind("from", rows.getLast().revisionNo()).bind("until", rows.getFirst().revisionNo())
                .map((row, metadata) -> Map.entry(row.get("revision_no", Long.class), row.get("name", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue)
                .flatMap(checkpoints -> Flux.fromIterable(rows).map(RevisionSummary::createdBy).distinct()
                        .concatMap(subject -> identities.displayName(subject).map(name -> Map.entry(subject, name)))
                        .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                        .map(names -> rows.stream().map(row -> new HistoryEntry(new RevisionSummary(row.revisionNo(), row.title(),
                                row.origin(), row.createdBy(), row.createdAt(), List.copyOf(checkpoints.getOrDefault(row.revisionNo(), List.of()))),
                                names.get(row.createdBy()))).toList()));
    }

    @Override
    public Mono<Revision> revision(Authentication authentication, Target target, long number) {
        return inArticle(authentication, target, principal -> scoped(target, """
                        SELECT revision_no, metadata_snapshot, origin_kind, created_by, created_at, document_schema, canonical_json
                        FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                            AND revision_no = :revision
                        """).bind("revision", number).map((row, metadata) -> {
                    var saved = ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class));
                    return new Revision(summary(row, saved.title(), List.of()), saved.metadata(),
                            new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class)));
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))));
    }

    @Override
    public Mono<Draft> draft(Authentication authentication, Target target, String id) {
        return inArticle(authentication, target, principal -> articles.ownDraft(target, id, principal.subjectId()));
    }

    @Override
    public Mono<List<DraftSummary>> drafts(Authentication authentication, Target target) {
        return inArticle(authentication, target, principal -> scoped(target, """
                        SELECT id, draft_revision, base_article_version, base_revision, state, updated_at
                        FROM arte_article_draft WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                            AND subject_id = :subject AND state = 'EDITING' ORDER BY updated_at DESC, id DESC LIMIT 50
                        """).bind("subject", principal.subjectId()).map((row, metadata) -> new DraftSummary(new DraftReceipt(target.articleId(),
                        row.get("id", String.class), row.get("draft_revision", Long.class), row.get("base_article_version", Long.class),
                        row.get("base_revision", Long.class), row.get("state", String.class)), row.get("updated_at", Instant.class)))
                .all().collectList());
    }

    @Override
    public Mono<Personal> personal(Authentication authentication, Target target) {
        return inArticle(authentication, target, principal -> articles.personal(target, principal.subjectId(), false));
    }

    @Override
    public Mono<AttachmentDownload> attachmentDownload(Authentication authentication, Scope scope, String id, String articleId,
                                                       Long revision, String draftId) {
        return authenticated(authentication, principal -> articles.readAttachment(principal, scope, id, articleId, revision, draftId));
    }

    @Override
    public Mono<Binary> exportMarkdownBatch(Authentication authentication, Scope scope, List<ExportSelection> items) {
        ArticleFileExchangeService.validateBatchExport(items);
        return displayRead(authentication, principal -> articles.displayWorkspaces(principal, Set.of(scope))
                .flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                .flatMap(snapshot -> {
                    var output = new ByteArrayOutputStream();
                    return Flux.fromIterable(items).concatMap(item ->
                                    articles.requireExportInSnapshot(principal, new Target(scope, item.articleId()), snapshot), 1)
                            .thenMany(Flux.fromIterable(items).concatMap(item ->
                                    appendBatchRevision(output, new Target(scope, item.articleId()), item.revisionNo()), 1))
                            .then(Mono.fromSupplier(() -> ArticleFileExchangeService.markdownBatchFile(output)));
                }));
    }

    private Mono<Void> appendBatchRevision(ByteArrayOutputStream output, Target target, long revision) {
        return scoped(target, """
                        SELECT metadata_snapshot, canonical_json FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                        """).bind("revision", revision).map((row, metadata) ->
                        Map.entry(row.get("metadata_snapshot", String.class), row.get("canonical_json", String.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .publishOn(Schedulers.boundedElastic()).doOnNext(content -> ArticleFileExchangeService.appendMarkdownExport(output,
                        ArticleDocumentCodec.readRevisionMetadata(content.getKey()).title(), content.getValue())).then();
    }

    @Override
    public Mono<Export> exportStatus(Authentication authentication, Scope scope, String id) {
        return displayRead(authentication, principal -> authorizedExport(principal, scope, id));
    }

    @Override
    public Mono<Binary> exportDownload(Authentication authentication, Scope scope, String id) {
        return displayRead(authentication, principal -> authorizedExport(principal, scope, id)
                .filter(job -> "READY".equals(job.state())).flatMap(job -> database.sql("""
                                SELECT payload FROM arte_article_export
                                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND subject_id = :subject
                                  AND state = 'READY' AND payload IS NOT NULL
                                """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                        .bind("id", id).bind("subject", principal.subjectId()).mapValue(byte[].class).one()
                        .map(payload -> ArticleFileExchangeService.exportFile(job, payload)))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))));
    }

    private Mono<Export> authorizedExport(Principal principal, Scope scope, String id) {
        return database.sql("""
                        SELECT article_id, revision_no, format, state FROM arte_article_export
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND subject_id = :subject
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("id", id)
                .bind("subject", principal.subjectId()).map((row, metadata) -> new Export(id,
                        new Target(scope, row.get("article_id", String.class)), row.get("revision_no", Long.class),
                        ExportFormat.valueOf(row.get("format", String.class)), row.get("state", String.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(job -> articles.displayWorkspaces(principal, Set.of(scope))
                        .flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                        .flatMap(snapshot -> articles.requireExportInSnapshot(principal, job.target(), snapshot))
                        .onErrorMap(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                                ? new ArticleFailure(ACCESS_DENIED) : failure).thenReturn(job));
    }

    @Override
    public Mono<Preview> deliveryPreview(Authentication authentication, Container source, DeliveryKind kind, DeliveryMode mode,
                                         Instant expiresAt, List<ItemSelection> selection) {
        return displayRead(authentication, principal -> articles.deliveryPreview(principal, source, kind, mode, expiresAt, selection));
    }

    @Override
    public Mono<List<DeliveryOption>> deliveryOptions(Authentication authentication, Container source, DeliveryKind kind) {
        return displayRead(authentication, principal -> articles.deliveryOptions(principal, source, kind));
    }

    @Override
    public Mono<List<Delivery>> deliveries(Authentication authentication, Container source, DeliveryKind kind) {
        return displayRead(authentication, principal -> articles.deliveries(principal, source, kind));
    }

    @Override
    public Mono<PolicyView> deliveryPolicy(Authentication authentication, Scope scope) {
        return authenticated(authentication, principal -> articles.deliveryPolicy(principal, scope));
    }

    @Override
    public Mono<CommandReceipt<?>> receipt(Authentication authentication, Scope scope, String type, String operationKey) {
        ArticleWritingService.requireReceiptType(type);
        return authenticated(authentication, principal -> findReceipt(principal, scope, type, operationKey)
                .flatMap(stored -> requireReceiptRead(principal, scope, stored.receipt().value()).thenReturn(stored.receipt())));
    }

    @Override
    public Mono<ArticleCanvas.Detail> canvasDetail(Authentication authentication, ArticleCanvas.Location location) {
        Target target = location.target();
        return authenticated(authentication, principal -> articles.readableActions(principal, target,
                        canvasEnabled ? List.of(ARTICLE_EDIT) : List.of()).flatMap(actions -> {
                    boolean editable = actions.contains(ARTICLE_EDIT);
                    String subject = principal.subjectId();
                    return canvasDocument(target, location.branch(), subject).flatMap(document ->
                            canvasDetail(location, document, subject, editable));
                }));
    }

    private Mono<ArticleCanvas.Detail> canvasDetail(ArticleCanvas.Location location, DocumentInput document, String subject, boolean editable) {
        Target target = location.target();
        if (location.canvasDraftId() != null) {
            return canvases.readDraft(target, subject, location.branch(), location.canvasDraftId())
                    .map(draft -> new ArticleCanvas.Detail(null, draft.position(), draft.source(), draft.summary(location.canvasDraftId()),
                            draft.editor(), List.of(), editable));
        }
        var drafts = editable ? canvases.drafts(target, subject, location.branch()) : Mono.just(List.<ArticleCanvas.DraftSummary>of());
        if (location.nodeId() == null) return drafts.map(values -> new ArticleCanvas.Detail(null, null, null, null, null, values, editable));
        var node = ArticleCanvasDocument.inspectAt(document, location.nodeId());
        if (node.reference() == null) return drafts.map(values -> canvasDetail(location, node, null, values, editable));
        var ref = node.reference();
        return canvases.linked(target, location.branch(), ref.nodeId(), ref.version()).filter(Boolean::booleanValue)
                .flatMap(ignored -> canvases.version(target, ref.version(), false))
                .map(ArticleCanvasStore.Version::view).filter(version -> ref.canvasId().equals(version.canvasId()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(version -> drafts.map(values -> canvasDetail(location, node, version, values, editable)));
    }

    private static ArticleCanvas.Detail canvasDetail(ArticleCanvas.Location location, ArticleCanvasDocument.CanvasNode node,
                                                      ArticleCanvas.VersionView version, List<ArticleCanvas.DraftSummary> drafts, boolean editable) {
        return new ArticleCanvas.Detail(version, node.position(), node.inlineSource(), null, null,
                drafts.stream().filter(draft -> location.nodeId().equals(draft.targetNode().nodeId())).toList(), editable);
    }

    private Mono<DocumentInput> canvasDocument(Target target, ArticleCanvas.Branch branch, String subject) {
        if (branch.draftId() == null) {
            return scoped(target, """
                            SELECT document_schema, canonical_json FROM arte_article_revision
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                            """).bind("revision", branch.revisionNo()).map((row, metadata) ->
                            new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class)))
                    .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
        }
        return articles.ownDraft(target, branch.draftId(), subject).filter(draft -> "EDITING".equals(draft.draft().state()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(draft -> draft.draft().draftRevision() == branch.revisionNo()
                        ? Mono.just(draft.document()) : Mono.error(new ArticleFailure(DRAFT_CONFLICT)));
    }

    @Override
    public Mono<ArticleCanvas.Preview> canvasPreview(Authentication authentication, ArticleCanvas.Location location, String canvasId,
                                                     String versionId, int page, String size) {
        return inArticle(authentication, location.target(), principal ->
                articles.exactCanvasVersion(location, canvasId, versionId, principal.subjectId(), false).flatMap(version -> {
                    ArticleCanvasService.checkPreview(version.view(), page, size);
                    return canvases.preview(versionId, page, size).defaultIfEmpty(new ArticleCanvas.Preview("PENDING", null));
                }));
    }

    @Override
    public Mono<Binary> canvasSource(Authentication authentication, ArticleCanvas.Location location, String canvasId, String versionId,
                                     boolean nativeFormat) {
        var target = location.target();
        return inArticle(authentication, target, principal -> articles.exactCanvasVersion(location, canvasId, versionId,
                        principal.subjectId(), true).flatMap(version -> {
                    var source = canvasSource(version);
                    if (!nativeFormat || !"whiteboard".equals(source.canvasType())) {
                        return Mono.just(new CanvasSourceDownload(source, List.of()));
                    }
                    return Flux.fromIterable(ArticleWhiteboardSource.validate(source.source()))
                            .concatMap(asset -> articles.linkedCanvasAsset(target, asset, "CANVAS_VERSION", versionId, version.number()), 1)
                            .collectList().map(assets -> new CanvasSourceDownload(source, assets));
                })).flatMap(download -> {
                    var source = download.source();
                    if (!nativeFormat || !"whiteboard".equals(source.canvasType())) {
                        return Mono.just(canvasFile(source, false, source.source().getBytes(StandardCharsets.UTF_8)));
                    }
                    return Flux.fromIterable(download.assets()).concatMap(asset -> articles.downloadCanvasAsset(asset)
                                    .map(file -> Map.entry(asset.snapshot().asset().fileId(), file)), 1)
                            .collectMap(Map.Entry::getKey, Map.Entry::getValue).publishOn(Schedulers.parallel())
                            .map(files -> canvasFile(source, true, ArticleCanvasService.nativeWhiteboard(source,
                                    download.assets().stream().map(asset -> asset.snapshot().asset()).toList(), files::get)));
                });
    }

    @Override
    public Mono<Binary> canvasAsset(Authentication authentication, ArticleCanvas.Location location, String canvasId, String versionId, String fileId) {
        var target = location.target();
        return inArticle(authentication, target, principal -> {
            String subject = principal.subjectId();
            if (location.canvasDraftId() != null) {
                return articles.editableBranch(target, location.branch(), subject)
                        .then(canvases.readDraft(target, subject, location.branch(), location.canvasDraftId()))
                        .flatMap(draft -> articles.linkedCanvasAsset(target, canvasAsset(draft.source().source(), fileId),
                                "CANVAS_DRAFT", location.canvasDraftId(), draft.version()));
            }
            return articles.exactCanvasVersion(location, canvasId, versionId, subject, true)
                    .filter(version -> "whiteboard".equals(version.view().canvasType()))
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                    .flatMap(version -> articles.linkedCanvasAsset(target, canvasAsset(version.source(), fileId),
                            "CANVAS_VERSION", versionId, version.number()));
        }).flatMap(articles::downloadCanvasAsset);
    }

    private static ArticleWhiteboardSource.Asset canvasAsset(String source, String fileId) {
        return ArticleWhiteboardSource.validate(source).stream().filter(asset -> asset.fileId().equals(fileId)).findFirst()
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private static ArticleCanvas.Source canvasSource(ArticleCanvasStore.Version version) {
        var view = version.view();
        return new ArticleCanvas.Source(view.canvasType(), view.title(), version.source(), view.sourceDigest(), view.coverPage());
    }

    private static Binary canvasFile(ArticleCanvas.Source source, boolean nativeWhiteboard, byte[] bytes) {
        String name = source.title().replaceAll("[\\p{Cntrl}/\\\\]", "_").strip();
        String extension = "drawio".equals(source.canvasType()) ? ".drawio" : nativeWhiteboard ? ".excalidraw" : ".json";
        return new Binary((name.isEmpty() ? "canvas" : name) + extension, "application/octet-stream", bytes);
    }

    /**
     * 固定画布源和同一事务授权的下载素材。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 09:00 ✾
     */
    private record CanvasSourceDownload(ArticleCanvas.Source source, List<R2dbcWhiteboardAssets.Download> assets) {
    }

    @Override
    public Mono<CommandReceipt<?>> canvasReceipt(Authentication authentication, Scope scope, String type, String operationKey) {
        ArticleCanvasService.requireReceiptType(type);
        return authenticated(authentication, principal -> findReceipt(principal, scope, type, operationKey).flatMap(stored -> {
            if (!(stored.receipt().value() instanceof ArticleCanvas.CommitReceipt commit)) {
                return Mono.error(new ArticleFailure(NOT_FOUND));
            }
            var target = new Target(scope, commit.articleId());
            var readable = articles.requireRead(principal, target);
            if (commit.draftId() != null) {
                readable = readable.then(articles.ownDraft(target, commit.draftId(), principal.subjectId())
                        .filter(draft -> "EDITING".equals(draft.draft().state()))
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then());
            }
            return readable.thenReturn(stored.receipt());
        }));
    }

    private Mono<StoredCommandReceipt> findReceipt(Principal principal, Scope scope, String type, String operationKey) {
        return receipts.find(new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()), type, operationKey))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> requireReceiptRead(Principal principal, Scope scope, Object value) {
        if (value instanceof SaveReceipt saved) return articles.requireRead(principal, new Target(scope, saved.articleId()));
        if (value instanceof Checkpoint checkpoint) return articles.requireRead(principal, new Target(scope, checkpoint.articleId()));
        if (value instanceof DraftReceipt draft) return requireDraftRead(principal, new Target(scope, draft.articleId()), draft.draftId());
        if (value instanceof ArticleEditPlan.Applied applied && scope.equals(applied.target().scope())) {
            return applied.draftId() == null ? articles.requireRead(principal, applied.target())
                    : requireDraftRead(principal, applied.target(), applied.draftId());
        }
        return Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
    }

    private Mono<Void> requireDraftRead(Principal principal, Target target, String draft) {
        return articles.requireRead(principal, target).then(articles.ownDraft(target, draft, principal.subjectId())).then();
    }

    private <T> Mono<T> inArticle(Authentication authentication, Target target, Function<Principal, Mono<T>> read) {
        return authenticated(authentication, principal -> articles.requireRead(principal, target).then(Mono.defer(() -> read.apply(principal))));
    }

    private <T> Mono<T> authenticated(Authentication authentication, Function<Principal, Mono<T>> work) {
        var identity = identities.requireCurrentActor(authentication);
        return transactions.required(() -> identity.flatMap(current -> work.apply(current.actor().principal())));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    private static RevisionSummary summary(Row row, String title, List<String> checkpoints) {
        return new RevisionSummary(row.get("revision_no", Long.class), title, row.get("origin_kind", String.class),
                row.get("created_by", String.class), row.get("created_at", Instant.class), checkpoints);
    }
}
