package com.arte.article.application;

import com.arte.article.application.ArticleFeedCursor.ScoreCursor;
import com.arte.article.application.TiptapJsonParser.Chunk;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Match;
import com.arte.article.contract.ArticleSearch.Mode;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleSearch.Results;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleJdbcStore.Cursor;
import com.arte.article.infrastructure.ArticleJdbcStore.FeedRow;
import com.arte.article.infrastructure.ArticleJdbcStore.Head;
import com.arte.article.infrastructure.ArticleSearchStore;
import com.arte.article.infrastructure.ArticleSemanticStore;
import com.arte.article.infrastructure.ArticleSemanticStore.Applied;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleSearchIndex.TitleHit;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.Hit;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Function;

import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 文章全文、语义及混合检索。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public final class ArticleSemanticSearchService {

    private static final Logger LOG = LoggerFactory.getLogger(ArticleSemanticSearchService.class);
    private static final int CHUNK_WINDOW = 128;
    private static final int MAX_WINDOWS = 4;
    private static final int AUTHORIZATION_BATCH = 100;
    private static final int SCOPE_BATCH = 512;
    private static final int RRF_OFFSET = 60;
    private static final Comparator<Hit> RANK = Comparator.comparingDouble(Hit::score).reversed()
            .thenComparing(hit -> hit.target().articleId()).thenComparing(Hit::chunkId).thenComparingInt(Hit::from);
    private final ArticleSemanticProjection projection;
    private final ArticleSemanticIndex index;
    private final ArticleSemanticStore store;
    private final ArticleJdbcStore articles;
    private final AuthorizationService authorization;
    private final PublicTransactionRunner tx;
    private final ArticleFeedCursor cursors;
    private final ArticleSearchIndex titles;
    private final ArticleSearchStore search;

    private record Version(Target target, Applied applied) {
        private Version(Hit hit) {
            this(hit.target(), new Applied(hit.version(), hit.fence()));
        }
    }

    private record Ranked(Target target, Hit passage, double score) {
    }

    public ArticleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index, ArticleSemanticStore store,
                                        ArticleJdbcStore articles, AuthorizationService authorization, PublicTransactionRunner tx,
                                        String cursorKey) {
        this(projection, index, store, articles, authorization, tx, cursorKey, null, null);
    }

    public ArticleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index, ArticleSemanticStore store,
                                        ArticleJdbcStore articles, AuthorizationService authorization, PublicTransactionRunner tx,
                                        String cursorKey, ArticleSearchIndex titles, ArticleSearchStore search) {
        this.projection = projection;
        this.index = index;
        this.store = store;
        this.articles = articles;
        this.authorization = authorization;
        this.tx = tx;
        this.titles = titles;
        this.search = search;
        cursors = new ArticleFeedCursor(cursorKey);
    }

    boolean semanticAvailable() {
        return projection.semanticAvailable();
    }

    Results query(TrustedActor actor, Query query) {
        List<Scope> scopes = query.workspaceFilters();
        String tag = query.tag() == null ? null : ArticleOrganizationService.normalizeTag(query.tag());
        String subject = actor.principal().subjectId();
        List<String> fields = new ArrayList<>(List.of("article-search", subject, projection.model().key(), query.mode().name(),
                query.keyword(), query.view().name(), tag == null ? "" : tag, Integer.toString(query.limit())));
        if (query.filters() != null) fields.add(query.filters().cursorDigest());
        if (query.titleOnly()) fields.add("title-only");
        ArticleTagAdapter.appendFilterIdentity(fields, query.tagSelection());
        String binding = ContentDigests.key(fields.toArray(String[]::new));
        String encodedCursor = query.cursor();
        if (encodedCursor != null && !encodedCursor.startsWith("s.")) {
            throw new IllegalArgumentException("invalid article search cursor");
        }
        ScoreCursor cursor = encodedCursor == null ? null : cursors.decodeScore(encodedCursor.substring(2), binding, scopes);

        if (query.tagSelection() != null) tx.readOnly(() -> {
            ArticleTagAdapter.requireFilter(articles, authorization, actor, query.tagSelection());
            return null;
        });
        Map<Version, Hit> text = new HashMap<>();
        Map<Version, Hit> vectors = new HashMap<>();
        List<TitleHit> titleHits = new ArrayList<>();
        boolean limited = false;
        try {
            if (!query.titleOnly()) {
                limited = query.tagSelection() != null || tag != null || query.filters() != null
                        && (query.filters().catalogId() != null || query.filters().author() != null
                        || articles.publicTags() && (!query.filters().tagIds().isEmpty() || !query.filters().tagNames().isEmpty()))
                        ? recallWithinScope(actor, query, tag, text, vectors)
                        : recallPassages(query, null, query.mode() == Mode.INDEXED ? null : projection.queryVector(query.keyword()), text, vectors);
            }
            if (query.mode() != Mode.SEMANTIC) limited |= recallTitles(query, titleHits);
        } catch (IllegalStateException | IllegalArgumentException failure) {
            LOG.debug("Article search unavailable ({})", failure.getClass().getSimpleName());
            throw new ArticleFailure(INDEX_NOT_READY);
        }
        boolean scanLimited = limited;
        return tx.readOnly(() -> results(actor, query, tag, cursor, binding, text, vectors, titleHits, scanLimited));
    }

    private boolean recallWithinScope(TrustedActor actor, Query query, String tag,
                                      Map<Version, Hit> text, Map<Version, Hit> vectors) {
        Cursor cursor = null;
        float[] vector = null;
        boolean limited = false;
        while (true) {
            Cursor after = cursor;
            List<FeedRow> rows = tx.readOnly(() -> articles.filteredCandidates(query.workspaceFilters(), after, SCOPE_BATCH,
                    query.view(), actor.principal().subjectId(), tag, query.filters(), query.tagSelection()));
            if (rows.isEmpty()) return limited;
            List<String> ids = tx.readOnly(() -> readable(actor, rows.stream().map(row -> row.head().view()).toList())
                    .keySet().stream().map(Target::articleId).toList());
            if (!ids.isEmpty()) {
                if (vector == null && query.mode() != Mode.INDEXED) vector = projection.queryVector(query.keyword());
                limited |= recallPassages(query, ids, vector, text, vectors);
                limited |= keepBest(text);
                limited |= keepBest(vectors);
            }
            if (rows.size() < SCOPE_BATCH) return limited;
            FeedRow last = rows.getLast();
            cursor = new Cursor(last.orderTime(), last.head().view().articleId());
        }
    }

    private boolean recallPassages(Query query, List<String> ids, float[] vector,
                                   Map<Version, Hit> text, Map<Version, Hit> vectors) {
        List<Scope> scopes = query.workspaceFilters();
        boolean limited = query.mode() != Mode.SEMANTIC && recall(text, excluded -> ids == null
                ? index.fullText(projection.model(), scopes, query.keyword(), excluded, CHUNK_WINDOW)
                : index.fullText(projection.model(), scopes, query.keyword(), excluded, CHUNK_WINDOW, ids));
        if (vector == null) return limited;
        boolean hybrid = query.mode() == Mode.HYBRID;
        return recall(vectors, excluded -> {
            if (ids != null)
                return index.nearest(projection.model(), scopes, vector, excluded, CHUNK_WINDOW, hybrid, ids);
            return hybrid ? index.nearest(projection.model(), scopes, vector, excluded, CHUNK_WINDOW, true)
                    : index.nearest(projection.model(), scopes, vector, excluded, CHUNK_WINDOW);
        }) || limited;
    }

    private static boolean keepBest(Map<Version, Hit> hits) {
        int limit = CHUNK_WINDOW * MAX_WINDOWS;
        if (hits.size() <= limit) return false;
        hits.values().stream().sorted(RANK).skip(limit).map(Version::new).toList().forEach(hits::remove);
        return true;
    }

    private static boolean recall(Map<Version, Hit> ranked, Function<Set<String>, List<Hit>> query) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < MAX_WINDOWS; i++) {
            List<Hit> hits = query.apply(seen);
            for (Hit hit : hits) {
                ranked.merge(new Version(hit), hit, (a, b) -> RANK.compare(a, b) <= 0 ? a : b);
                seen.add(ArticleSemanticIndex.articleKey(hit.target().articleId(), hit.version(), hit.fence()));
            }
            if (hits.size() < CHUNK_WINDOW) return false;
        }
        return true;
    }

    private boolean recallTitles(Query query, List<TitleHit> hits) {
        if (titles == null) return false;
        Set<String> seen = new HashSet<>();
        var filters = query.filters();
        if (filters != null && (!filters.tagIds().isEmpty() || !filters.tagNames().isEmpty()) && articles.publicTags()) {
            filters = new com.arte.article.contract.ArticleSearch.Filters(filters.author(), filters.catalogId(),
                    filters.minCharacterCount(), filters.maxCharacterCount(), null, null,
                    filters.updatedFrom(), filters.updatedTo(), filters.createdFrom(), filters.createdTo());
        }
        var scopes = query.tagSelection() == null ? query.workspaceFilters() : List.of(query.tagSelection().scope());
        for (int i = 0; i < MAX_WINDOWS; i++) {
            List<TitleHit> page = query.titleOnly()
                    ? titles.searchTitles(scopes, query.keyword(), seen, CHUNK_WINDOW, filters, true)
                    : titles.searchTitles(scopes, query.keyword(), seen, CHUNK_WINDOW, filters);
            hits.addAll(page);
            page.forEach(hit -> seen.add(ArticleSearchIndex.projectionKey(hit.target().articleId(), hit.generation())));
            if (page.size() < CHUNK_WINDOW) return false;
        }
        return true;
    }

    private Results results(TrustedActor actor, Query query, String tag, ScoreCursor cursor, String binding,
                            Map<Version, Hit> text, Map<Version, Hit> vectors, List<TitleHit> titles, boolean scanLimited) {
        Set<Target> targets = new HashSet<>();
        text.values().forEach(hit -> targets.add(hit.target()));
        vectors.values().forEach(hit -> targets.add(hit.target()));
        titles.forEach(hit -> targets.add(hit.target()));
        Map<Target, Summary> allowed = summaries(actor, query, tag, targets);
        List<String> ids = allowed.keySet().stream().map(Target::articleId).toList();
        Map<String, Applied> versions = ids.isEmpty() ? Map.of() : store.applied(projection.model().key(), ids);
        List<Hit> textHits = current(text.values(), allowed, versions);
        List<Hit> vectorHits = current(vectors.values(), allowed, versions);
        List<Ranked> ranked = rank(query.mode(), textHits, vectorHits, titles, allowed);
        List<Match> matches = new ArrayList<>();
        Ranked last = null;
        boolean more = false;
        for (Ranked candidate : ranked) {
            if (!after(candidate, cursor)) continue;
            Match match = render(allowed.get(candidate.target()), candidate.passage(), query);
            if (match == null) continue;
            if (matches.size() == query.limit()) {
                more = true;
                break;
            }
            matches.add(match);
            last = candidate;
        }
        String next = more ? "s." + cursors.encodeScore(new ScoreCursor(last.score(), last.target().articleId()),
                binding, query.workspaceFilters()) : null;
        return new Results(matches, next, scanLimited, query.mode());
    }

    private static List<Hit> current(Collection<Hit> hits, Map<Target, Summary> allowed, Map<String, Applied> versions) {
        return hits.stream().filter(hit -> allowed.containsKey(hit.target())
                && allowed.get(hit.target()).revisionNo() == hit.revision()
                && new Applied(hit.version(), hit.fence()).equals(versions.get(hit.target().articleId()))).sorted(RANK).toList();
    }

    private List<Ranked> rank(Mode mode, List<Hit> text, List<Hit> vectors, List<TitleHit> titles, Map<Target, Summary> allowed) {
        if (mode == Mode.SEMANTIC) {
            return vectors.stream().map(hit -> new Ranked(hit.target(), hit, hit.score())).toList();
        }
        Map<Target, Double> scores = new HashMap<>();
        Map<Target, Hit> passages = new HashMap<>();
        fuse(text, scores, passages);
        fuse(vectors, scores, passages);
        Map<Scope, String> active = new HashMap<>();
        Set<Target> seen = new HashSet<>();
        int rank = 0;
        for (TitleHit hit : titles.stream().sorted(Comparator.comparingDouble(TitleHit::score).reversed()
                .thenComparing(item -> item.target().articleId())).toList()) {
            Summary article = allowed.get(hit.target());
            if (article == null || article.revisionNo() != hit.revision()) continue;
            String generation = active.computeIfAbsent(hit.target().scope(), scope -> search.generation(scope, false).view().activeGeneration());
            if (generation.equals(hit.generation()) && seen.add(hit.target())) {
                scores.merge(hit.target(), 1.0 / (RRF_OFFSET + ++rank), Double::sum);
            }
        }
        return scores.entrySet().stream().map(entry -> new Ranked(entry.getKey(), passages.get(entry.getKey()), entry.getValue()))
                .sorted(Comparator.comparingDouble(Ranked::score).reversed().thenComparing(hit -> hit.target().articleId())).toList();
    }

    private static void fuse(List<Hit> hits, Map<Target, Double> scores, Map<Target, Hit> passages) {
        for (int i = 0; i < hits.size(); i++) {
            Hit hit = hits.get(i);
            scores.merge(hit.target(), 1.0 / (RRF_OFFSET + i + 1), Double::sum);
            passages.putIfAbsent(hit.target(), hit);
        }
    }

    private Match render(Summary article, Hit hit, Query query) {
        Target target = new Target(article.scope(), article.articleId());
        ArticleJdbcStore.RevisionData revision = articles.revision(target, article.revisionNo()).orElse(null);
        if (revision == null) return null;
        if (query.filters() != null && !articles.matchesFacets(target, revision, query.filters())) return null;
        Summary preview = article.withMetadata(revision.view().metadata());
        if (hit == null) return new Match(preview, preview.summary(), null);
        if (query.mode() != Mode.SEMANTIC) {
            var exact = ArticleSearchText.find(revision.view().document().canonicalJson(), query.keyword());
            if (exact != null) return new Match(preview, exact.excerpt(), exact.nodeId());
        }
        Chunk chunk = projection.chunks(target, revision).stream().filter(c -> c.id().equals(hit.chunkId())).findFirst().orElse(null);
        if (chunk == null || hit.from() < 0 || hit.to() <= hit.from() || hit.to() > chunk.text().length()) return null;
        String nodeId = chunk.sources().stream().filter(source -> source.textEnd() > hit.from() && source.textStart() < hit.to())
                .map(TiptapJsonParser.SourceRange::nodeId).findFirst().orElse(null);
        return new Match(preview, ArticleSearchText.excerpt(chunk.text().substring(hit.from(), hit.to()), 0), nodeId);
    }

    private Map<Target, Summary> summaries(TrustedActor actor, Query query, String tag, Set<Target> targets) {
        ArticleTagAdapter.requireFilter(articles, authorization, actor, query.tagSelection());
        if (targets.isEmpty()) return Map.of();
        List<String> ids = targets.stream().map(Target::articleId).distinct().toList();
        List<Summary> articlesInView = articles.semanticCandidates(query.workspaceFilters(), ids, query.view(),
                        actor.principal().subjectId(), tag, query.filters(), query.tagSelection()).stream().map(Head::view)
                .filter(article -> targets.contains(new Target(article.scope(), article.articleId()))).toList();
        return readable(actor, articlesInView);
    }

    private Map<Target, Summary> readable(TrustedActor actor, List<Summary> articlesInView) {
        Map<Target, Summary> allowed = new HashMap<>();
        for (int start = 0; start < articlesInView.size(); start += AUTHORIZATION_BATCH) {
            List<Summary> batch = articlesInView.subList(start, Math.min(start + AUTHORIZATION_BATCH, articlesInView.size()));
            List<AccessDecision> decisions = authorization.batchCheck(actor, batch.stream().map(article ->
                    new AccessRequest(article.scope(), new ResourceRef(article.scope().tenantId(), ARTICLE, article.articleId()),
                            ARTICLE_READ, "article-search")).toList());
            for (int i = 0; i < batch.size(); i++) {
                Summary article = batch.get(i);
                if (decisions.get(i).allowed()) allowed.put(new Target(article.scope(), article.articleId()), article);
            }
        }
        return allowed;
    }

    private static boolean after(Ranked hit, ScoreCursor cursor) {
        return cursor == null || hit.score() < cursor.score()
                || (hit.score() == cursor.score() && hit.target().articleId().compareTo(cursor.articleId()) > 0);
    }
}
