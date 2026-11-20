package com.arte.article.application;

import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import com.arte.article.contract.ArticleCollaboration;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch;
import com.arte.article.contract.ArticleSearch.*;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleDeliveryStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleJdbcStore.Cursor;
import com.arte.article.infrastructure.ArticleJdbcStore.FeedRow;
import com.arte.article.infrastructure.ArticleSearchStore;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSearchIndex.Ref;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.JdbcTransactionRunner;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleErrorCode.*;
import static com.arte.article.contract.ArticleOrganization.FeedView.ALL;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;

/**
 * 检索当前用户可读的站内文章和已发布内容。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleSearchService {

    private static final int WINDOW = 50;
    private static final int MAX_WINDOWS = 8;
    private static final int AUTHOR_WINDOW = 50;
    private final ArticleJdbcStore articles;
    private final ArticleDeliveryStore deliveryRows;
    private final ArticleDeliveryService deliveries;
    private final ArticleSearchStore search;
    private final AuthorizationService authorization;
    private final JdbcTransactionRunner tx;
    private final ArticleSearchIndex index;
    private final ArticleFeedCursor cursors;
    private final ArticleSemanticSearchService semantic;

    public ArticleSearchService(ArticleJdbcStore articles, ArticleDeliveryStore deliveryRows, ArticleDeliveryService deliveries,
                                ArticleSearchStore search, AuthorizationService authorization, JdbcTransactionRunner tx,
                                ArticleSearchIndex index) {
        this(articles, deliveryRows, deliveries, search, authorization, tx, index, null);
    }

    public ArticleSearchService(ArticleJdbcStore articles, ArticleDeliveryStore deliveryRows, ArticleDeliveryService deliveries,
                                ArticleSearchStore search, AuthorizationService authorization, JdbcTransactionRunner tx,
                                ArticleSearchIndex index, String cursorKey) {
        this(articles, deliveryRows, deliveries, search, authorization, tx, index, cursorKey, null);
    }

    public ArticleSearchService(ArticleJdbcStore articles, ArticleDeliveryStore deliveryRows, ArticleDeliveryService deliveries,
                                ArticleSearchStore search, AuthorizationService authorization, JdbcTransactionRunner tx,
                                ArticleSearchIndex index, String cursorKey, ArticleSemanticSearchService semantic) {
        this.cursors = new ArticleFeedCursor(cursorKey);
        this.articles = articles;
        this.deliveryRows = deliveryRows;
        this.deliveries = deliveries;
        this.search = search;
        this.authorization = authorization;
        this.tx = tx;
        this.index = index;
        this.semantic = semantic;
    }

    public Results query(TrustedActor actor, Query query) {
        if (query.filters() != null && query.filters().catalogId() != null) {
            tx.readOnly(() -> requireSearchableFolder(actor, query.workspaceFilters(), query.filters().catalogId()));
        }
        if (query.keyword().isEmpty()) {
            return tx.readOnly(() -> query(actor, query, Mode.SQL, false));
        }
        if (query.mode() == Mode.SEMANTIC || query.mode() == Mode.HYBRID) {
            if (semantic == null || !semantic.semanticAvailable()) throw new ArticleFailure(INDEX_NOT_READY);
            return semantic.query(actor, query);
        }
        if (query.mode() == Mode.INDEXED && semantic != null) {
            return semantic.query(actor, query);
        }
        Mode mode = index == null || query.titleOnly() ? Mode.SQL : query.mode();
        try {
            return tx.readOnly(() -> query(actor, query, mode, false));
        } catch (IndexUnavailable failure) {
            return tx.readOnly(() -> query(actor, query, Mode.SQL, false));
        }
    }

    /** 判断请求是否直接走数据库查询，索引投影的入口沿用现有索引验收阶段。 */
    public boolean usesSql(Query query) {
        return query.keyword().isEmpty() || query.mode() == Mode.SQL
                || query.mode() == Mode.INDEXED && semantic == null && (index == null || query.titleOnly());
    }

    private Scope requireSearchableFolder(TrustedActor actor, List<Scope> scopes, String catalogId) {
        Scope scope = articles.catalogScope(catalogId).filter(value -> scopes.isEmpty() || scopes.contains(value))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        ResourceRef folder = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, catalogId);
        if (!authorization.check(actor, new AccessRequest(scope, folder, ARTICLE_FOLDER_READ, "article-search-folder")).allowed()) {
            throw new ArticleFailure(NOT_FOUND);
        }
        return scope;
    }

    public AuthorOptions authors(TrustedActor actor, AuthorsQuery query, Function<String, Optional<String>> name) {
        return tx.readOnly(() -> {
            String catalog = query.catalogId();
            List<Scope> scopes = catalog == null ? query.workspaceFilters()
                    : List.of(requireSearchableFolder(actor, query.workspaceFilters(), catalog));
            if (query.author() != null) {
                String author = query.author();
                List<AuthorOption> selected = hasReadableArticle(actor, scopes, catalog, author)
                        ? List.of(new AuthorOption(author, name.apply(author).orElse(author))) : List.of();
                return new AuthorOptions(selected, null);
            }
            String binding = DefaultCommandExecutor.digest(List.of("article-authors", actor.principal().subjectId(),
                    Objects.toString(catalog, ""), query.keyword()));
            String after = cursors.decodeAuthor(query.cursor(), binding, scopes);
            String keyword = query.keyword().toLowerCase(Locale.ROOT);
            List<AuthorOption> options = new ArrayList<>();
            for (int batch = 0; !keyword.isEmpty() || batch < MAX_WINDOWS; batch++) {
                List<String> values = articles.searchAuthors(scopes, catalog, after, AUTHOR_WINDOW);
                for (int i = 0; i < values.size(); i++) {
                    String author = values.get(i);
                    after = author;
                    if (!hasReadableArticle(actor, scopes, catalog, author)) continue;
                    String label = name.apply(author).orElse(author);
                    if (!label.toLowerCase(Locale.ROOT).contains(keyword) && !author.toLowerCase(Locale.ROOT).contains(keyword))
                        continue;
                    options.add(new AuthorOption(author, label));
                    if (options.size() == query.limit()) {
                        String next = i + 1 < values.size() || values.size() == AUTHOR_WINDOW
                                ? cursors.encodeAuthor(after, binding, scopes) : null;
                        return new AuthorOptions(options, next);
                    }
                }
                if (values.size() < AUTHOR_WINDOW) return new AuthorOptions(options, null);
            }
            return new AuthorOptions(options, cursors.encodeAuthor(after, binding, scopes));
        });
    }

    private boolean hasReadableArticle(TrustedActor actor, List<Scope> scopes, String catalog, String author) {
        Filters filters = new Filters(author, catalog, null, null, null, null, null, null, null, null);
        Cursor after = null;
        while (true) {
            List<FeedRow> rows = articles.filteredCandidates(scopes, after, WINDOW, ALL, actor.principal().subjectId(), null, filters);
            if (rows.isEmpty()) return false;
            List<AccessDecision> decisions = authorization.batchCheck(actor, rows.stream()
                    .map(row -> access(target(row.head().view()))).toList());
            if (decisions.stream().anyMatch(AccessDecision::allowed)) return true;
            if (rows.size() < WINDOW) return false;
            FeedRow last = rows.getLast();
            after = new Cursor(last.orderTime(), last.head().view().articleId());
        }
    }

    ResourceRetrievalProvider.Candidates aiCandidates(TrustedActor actor, Scope scope, ResourceRetrievalProvider.Query request) {
        Query query = new Query(List.of(scope), request.keyword(), null, request.limit(), Mode.SQL, null, null);
        return tx.readOnly(() -> {
            Results matches = query(actor, query, Mode.SQL, true);
            List<ResourceRetrievalProvider.Candidate> candidates = new ArrayList<>();
            long watermark = 0;
            for (Match match : matches.items()) {
                Summary article = match.article();
                Target source = target(article);
                ArticleJdbcStore.RevisionData revision = articles.revision(source, article.revisionNo()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
                ResourceVersionRef reference = new ResourceVersionRef(ARTICLE.value(), article.articleId(),
                        Long.toString(article.revisionNo()), null, null, revision.digest());
                candidates.add(new ResourceRetrievalProvider.Candidate(reference, candidates.size() + 1));
                watermark = Math.max(watermark, search.latestNotice(source));
            }
            return new ResourceRetrievalProvider.Candidates(candidates, "article-sql-v1", watermark,
                    matches.scanLimited() || matches.nextCursor() != null);
        });
    }

    private Results query(TrustedActor actor, Query query, Mode mode, boolean requireEgress) {
        ArticleTagAdapter.requireFilter(articles, authorization, actor, query.tagSelection());
        String subject = actor.principal().subjectId();
        List<Scope> scopes = query.workspaceFilters();
        List<String> bindingFields = new ArrayList<>(List.of(subject, query.keyword(), query.view().name(),
                Objects.toString(query.tag(), ""), query.mode().name(), Integer.toString(query.limit())));
        if (query.filters() != null) bindingFields.add(query.filters().cursorDigest());
        if (query.titleOnly()) bindingFields.add("title-only");
        ArticleTagAdapter.appendFilterIdentity(bindingFields, query.tagSelection());
        String binding = DefaultCommandExecutor.digest(bindingFields);
        String tag = query.tag() == null ? null : ArticleOrganizationService.normalizeTag(query.tag());
        Cursor cursor = cursors.decode(query.cursor(), binding, scopes);
        List<Match> matches = new ArrayList<>();
        for (int batch = 0; batch < MAX_WINDOWS; batch++) {
            List<FeedRow> rows = query.filters() == null ? articles.candidates(scopes, cursor, WINDOW, query.view(), subject, tag, query.tagSelection())
                    : articles.filteredCandidates(scopes, cursor, WINDOW, query.view(), subject, tag, query.filters(), query.tagSelection());
            List<Summary> candidates = rows.stream().map(row -> row.head().view()).toList();
            List<Summary> allowed = new ArrayList<>();
            List<AccessDecision> decisions = authorization.batchCheck(actor, candidates.stream().map(article -> access(target(article))).toList());
            List<AccessDecision> egress = requireEgress ? authorization.batchCheck(actor, candidates.stream().map(article ->
                    new AccessRequest(article.scope(), new ResourceRef(article.scope().tenantId(), ARTICLE, article.articleId()),
                            ARTICLE_EGRESS, "article-ai-retrieval")).toList()) : List.of();
            for (int i = 0; i < candidates.size(); i++) {
                if (decisions.get(i).allowed() && (!requireEgress || egress.get(i).allowed())) {
                    allowed.add(candidates.get(i));
                }
            }
            if (mode == Mode.INDEXED && !allowed.isEmpty()) {
                Set<String> candidatesInIndex = indexed(Kind.PRIVATE, allowed, query.keyword());
                allowed.removeIf(article -> !candidatesInIndex.contains(article.articleId()));
            }
            Set<String> matched = query.keyword().isEmpty() ? allowed.stream().map(Summary::articleId).collect(Collectors.toSet())
                    : query.titleOnly() ? articles.titleMatches(allowed, query.keyword()) : articles.keywordMatches(allowed, query.keyword());
            for (int i = 0; i < rows.size(); i++) {
                Summary article = candidates.get(i);
                cursor = new Cursor(rows.get(i).orderTime(), article.articleId());
                if (matched.contains(article.articleId())) {
                    Match match = render(article, query);
                    if (match == null) continue;
                    matches.add(match);
                    if (matches.size() == query.limit()) {
                        String next = i + 1 < rows.size() || rows.size() == WINDOW ? cursors.encode(cursor, binding, scopes) : null;
                        return new Results(List.copyOf(matches), next, false, mode);
                    }
                }
            }
            if (rows.size() < WINDOW) {
                return new Results(List.copyOf(matches), null, false, mode);
            }
        }
        return new Results(List.copyOf(matches), cursors.encode(cursor, binding, scopes), true, mode);
    }

    private Set<String> indexed(Kind kind, List<Summary> candidates, String keyword) {
        Map<Scope, List<Summary>> groups = candidates.stream().collect(Collectors.groupingBy(Summary::scope));
        if (groups.size() > 8) {
            throw new IndexUnavailable();
        }
        Set<String> verified = new HashSet<>();
        for (Map.Entry<Scope, List<Summary>> group : groups.entrySet()) {
            String generation = search.generation(group.getKey(), false).view().activeGeneration();
            Set<Ref> hits = indexMatches(generation, kind, group.getKey(),
                    group.getValue().stream().map(Summary::articleId).toList(), keyword);
            for (Summary article : group.getValue()) {
                if (hits.contains(new Ref(article.articleId(), article.revisionNo()))) {
                    verified.add(article.articleId());
                }
            }
        }
        return verified;
    }

    private Set<Ref> indexMatches(String generation, Kind kind, Scope scope, List<String> ids, String keyword) {
        try {
            return index.match(generation, kind, scope, ids, keyword);
        } catch (RuntimeException failure) {
            throw new IndexUnavailable();
        }
    }

    public PublicResults publicQuery(String raw, String next, int limit, boolean indexed) {
        String keyword = ArticleSearch.checkedKeyword(raw);
        if (limit < 1 || limit > 50) {
            throw new IllegalArgumentException("invalid public search limit");
        }
        try {
            return tx.readOnly(() -> publicResults(keyword, next, limit, indexed && index != null));
        } catch (IndexUnavailable failure) {
            return tx.readOnly(() -> publicResults(keyword, next, limit, false));
        }
    }

    /** 判断公开检索是否请求已安装的全文索引。 */
    public boolean usesPublicIndex(boolean requested) {
        return requested && index != null;
    }

    public PublicResults recentPublications(String next, int limit) {
        if (limit < 1 || limit > 50) {
            throw new IllegalArgumentException("invalid public list limit");
        }
        return tx.readOnly(() -> {
            String binding = DefaultCommandExecutor.digest(List.of("public-recent", Integer.toString(limit)));
            Cursor cursor = cursors.decode(next, binding, List.of());
            List<PublicMatch> results = new ArrayList<>();
            for (int batch = 0; batch < MAX_WINDOWS; batch++) {
                var rows = deliveryRows.recentPublications(cursor, WINDOW);
                for (var row : rows) {
                    var publication = row.publication().view();
                    cursor = new Cursor(row.publishedAt(), publication.id());
                    List<ArticleDeliveryStore.Item> items = publicItems(publication.id());
                    if (items.isEmpty()) {
                        continue;
                    }
                    var item = items.getFirst();
                    articles.publicKeywords(publication.source().scope(), List.of(item), "").stream().findFirst()
                            .ifPresent(value -> results.add(publicMatch(publication.id(), value)));
                    if (results.size() == limit) {
                        String continuation = row != rows.getLast() || rows.size() == WINDOW
                                ? cursors.encode(cursor, binding, List.of()) : null;
                        return new PublicResults(results, continuation, false);
                    }
                }
                if (rows.size() < WINDOW) {
                    return new PublicResults(results, null, false);
                }
            }
            return new PublicResults(results, cursors.encode(cursor, binding, List.of()), true);
        });
    }

    private PublicResults publicResults(String keyword, String next, int limit, boolean indexed) {
        String binding = DefaultCommandExecutor.digest(List.of("public", keyword, Integer.toString(limit)));
        Cursor cursor = cursors.decode(next, binding, List.of());
        String after = cursor == null ? "" : cursor.articleId();
        List<PublicMatch> result = new ArrayList<>();
        int window = 20;
        for (int batch = 0; batch < 4; batch++) {
            List<ArticleDeliveryStore.Row> rows = deliveryRows.publications(null, after, window);
            Set<Ref> indexedRows = indexed ? indexedPublications(rows, keyword) : Set.of();
            for (int i = 0; i < rows.size(); i++) {
                ArticleCollaboration.Delivery view = rows.get(i).view();
                after = view.id();
                if (indexed && !indexedRows.contains(new Ref(view.id(), view.contentGeneration()))) {
                    continue;
                }
                List<ArticleDeliveryStore.Item> current = publicItems(view.id());
                if (current.isEmpty()) {
                    continue;
                }
                List<ArticleJdbcStore.KeywordRevision> matches = articles.publicKeywords(view.source().scope(), current, keyword);
                for (ArticleDeliveryStore.Item item : current) {
                    Optional<ArticleJdbcStore.KeywordRevision> matched = matches.stream().filter(revision -> revision.articleId().equals(item.articleId())
                            && (revision.bodyOffset() > 0 || ArticleSearchText.offset(revision.title(), keyword) >= 0)).findFirst();
                    if (matched.isPresent()) {
                        result.add(publicMatch(view.id(), matched.get()));
                        break;
                    }
                }
                if (result.size() == limit) {
                    return new PublicResults(result, i + 1 < rows.size() || rows.size() == window
                            ? cursors.encode(new Cursor(Instant.EPOCH, after), binding, List.of()) : null, false);
                }
            }
            if (rows.size() < window) {
                return new PublicResults(result, null, false);
            }
        }
        return new PublicResults(result, cursors.encode(new Cursor(Instant.EPOCH, after), binding, List.of()), true);
    }

    private List<ArticleDeliveryStore.Item> publicItems(String publicationId) {
        try {
            return deliveries.currentPublicItems(publicationId);
        } catch (ArticleFailure failure) {
            if (failure.code() == NOT_FOUND || failure.code() == ACCESS_DENIED) {
                return List.of();
            }
            throw failure;
        }
    }

    public static PublicMatch publicMatch(String publicationId, ArticleJdbcStore.KeywordRevision revision) {
        String excerpt = revision.excerpt() == null ? null : revision.excerpt().strip();
        return new PublicMatch(publicationId, revision.articleId(), revision.revisionNo(), revision.title(), excerpt);
    }

    private Set<Ref> indexedPublications(List<ArticleDeliveryStore.Row> rows, String keyword) {
        Map<Scope, List<ArticleDeliveryStore.Row>> groups = rows.stream()
                .collect(Collectors.groupingBy(row -> row.view().source().scope()));
        if (groups.size() > 8) {
            throw new IndexUnavailable();
        }
        Set<Ref> matches = new HashSet<>();
        for (Map.Entry<Scope, List<ArticleDeliveryStore.Row>> group : groups.entrySet()) {
            Scope scope = group.getKey();
            String generation = search.generation(scope, false).view().activeGeneration();
            matches.addAll(indexMatches(generation, Kind.PUBLIC, scope,
                    group.getValue().stream().map(row -> row.view().id()).toList(), keyword));
        }
        return matches;
    }

    public Notices notices(TrustedActor actor, Target target, Long after) {
        if (after != null && after < 0) {
            throw new IllegalArgumentException("invalid notice cursor");
        }
        return tx.readOnly(() -> {
            if (!authorization.check(actor, access(target)).allowed()) {
                throw new ArticleFailure(NOT_FOUND);
            }
            if (after == null) {
                return new Notices(List.of(), search.latestNotice(target));
            }
            List<Notice> result = search.notices(target, after, 50);
            return new Notices(result, result.isEmpty() ? after : result.getLast().sequence());
        });
    }

    private Match render(Summary article, Query query) {
        Target target = target(article);
        ArticleJdbcStore.RevisionData revision = articles.revision(target, article.revisionNo()).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
        if (query.filters() != null && !articles.matchesFacets(target, revision, query.filters())) return null;
        return formatMatch(article, revision.view().metadata(), revision.view().document().canonicalJson(), revision.plainText(), query);
    }

    /** 从已授权并校验筛选条件的固定修订生成检索摘要。 */
    public static Match formatMatch(Summary article, Metadata metadata, String canonical, String plainText, Query query) {
        String keyword = query.keyword();
        Summary preview = article.withMetadata(metadata);
        if (query.titleOnly() || keyword.isEmpty()) return new Match(preview, preview.summary(), null);
        ArticleSearchText.Location location = ArticleSearchText.find(canonical, keyword);
        if (location != null) {
            return new Match(preview, location.excerpt(), location.nodeId());
        }
        return new Match(preview, ArticleSearchText.excerpt(plainText, ArticleSearchText.offset(plainText, keyword)), null);
    }

    private static AccessRequest access(Target target) {
        return new AccessRequest(target.scope(), new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId()),
                ARTICLE_READ, "article-search");
    }

    private static Target target(Summary article) {
        return new Target(article.scope(), article.articleId());
    }

    /**
     * 索引暂不可用时终止索引查询。
     */
    private static final class IndexUnavailable extends RuntimeException {
    }
}
