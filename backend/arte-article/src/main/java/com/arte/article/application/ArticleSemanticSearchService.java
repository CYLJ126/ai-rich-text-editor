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
import com.arte.article.infrastructure.ArticleJdbcStore.Head;
import com.arte.article.infrastructure.ArticleSemanticStore;
import com.arte.article.infrastructure.ArticleSemanticStore.Applied;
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

import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 文章语义搜索服务
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public final class ArticleSemanticSearchService {

    private static final Logger LOG = LoggerFactory.getLogger(ArticleSemanticSearchService.class);
    private static final int CHUNK_WINDOW = 128;
    private static final int MAX_WINDOWS = 4;
    private static final int AUTHORIZATION_BATCH = 100;
    private static final Comparator<Hit> RANK = Comparator.comparingDouble(Hit::score).reversed()
            .thenComparing(hit -> hit.target().articleId()).thenComparing(Hit::chunkId).thenComparingInt(Hit::from);
    private final ArticleSemanticProjection projection;
    private final ArticleSemanticIndex index;
    private final ArticleSemanticStore store;
    private final ArticleJdbcStore articles;
    private final AuthorizationService authorization;
    private final PublicTransactionRunner tx;
    private final ArticleFeedCursor cursors;

    private record Version(Target target, Applied applied) {
        private Version(Hit hit) {
            this(hit.target(), new Applied(hit.version(), hit.fence()));
        }
    }

    public ArticleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index, ArticleSemanticStore store,
                                        ArticleJdbcStore articles, AuthorizationService authorization, PublicTransactionRunner tx,
                                        String cursorKey) {
        this.projection = projection;
        this.index = index;
        this.store = store;
        this.articles = articles;
        this.authorization = authorization;
        this.tx = tx;
        cursors = new ArticleFeedCursor(cursorKey);
    }

    Results query(TrustedActor actor, Query query) {
        List<Scope> scopes = query.workspaceFilters();
        String tag = query.tag() == null ? null : ArticleOrganizationService.normalizeTag(query.tag());
        String subject = actor.principal().subjectId();
        String model = projection.model().key();
        String binding = ContentDigests.key("article-semantic", subject, model, query.keyword(), query.view().name(),
                tag == null ? "" : tag, Integer.toString(query.limit()));
        String encodedCursor = query.cursor();
        if (encodedCursor != null && !encodedCursor.startsWith("s.")) {
            throw new IllegalArgumentException("invalid semantic search cursor");
        }
        ScoreCursor cursor = encodedCursor == null ? null : cursors.decodeScore(encodedCursor.substring(2), binding, scopes);

        Map<Version, Hit> ranked = new HashMap<>();
        boolean limited = false;
        try {
            float[] vector = projection.queryVector(query.keyword());
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < MAX_WINDOWS; i++) {
                List<Hit> hits = index.nearest(projection.model(), scopes, vector, seen, CHUNK_WINDOW);
                for (Hit hit : hits) {
                    ranked.merge(new Version(hit), hit, (a, b) -> RANK.compare(a, b) <= 0 ? a : b);
                }
                hits.forEach(hit -> seen.add(ArticleSemanticIndex.articleKey(hit.target().articleId(), hit.version(), hit.fence())));
                limited = hits.size() == CHUNK_WINDOW;
                if (!limited) break;
            }
        } catch (IllegalStateException | IllegalArgumentException failure) {
            LOG.debug("Article semantic retrieval unavailable ({})", failure.getClass().getSimpleName());
            throw new ArticleFailure(INDEX_NOT_READY);
        }

        boolean scanLimited = limited;
        return tx.readOnly(() -> {
            // 先按在线版本淘汰旧块，再用有效块给同一篇文章排名。
            List<Hit> candidates = ranked.values().stream().filter(hit -> after(hit, cursor)).sorted(RANK).toList();
            Map<Version, Summary> summaries = summaries(actor, query, tag, candidates);
            List<Match> matches = new ArrayList<>();
            Hit last = null;
            boolean more = false;
            for (Hit hit : candidates) {
                Summary article = summaries.get(new Version(hit));
                if (article == null || article.revisionNo() != hit.revision()) continue;
                if (matches.size() == query.limit()) {
                    more = true;
                    break;
                }
                ArticleJdbcStore.RevisionData revision = articles.revision(hit.target(), hit.revision()).orElse(null);
                if (revision == null) continue;
                Chunk chunk = projection.chunks(hit.target(), revision).stream().filter(c -> c.id().equals(hit.chunkId()))
                        .findFirst().orElse(null);
                if (chunk == null || hit.from() < 0 || hit.to() <= hit.from() || hit.to() > chunk.text().length()) continue;
                String nodeId = chunk.sources().stream().filter(source -> source.textEnd() > hit.from() && source.textStart() < hit.to())
                        .map(TiptapJsonParser.SourceRange::nodeId).findFirst().orElse(null);
                matches.add(new Match(article.withMetadata(revision.view().metadata()),
                        ArticleSearchText.excerpt(chunk.text().substring(hit.from(), hit.to()), 0), nodeId));
                last = hit;
            }
            String next = more ? "s." + cursors.encodeScore(new ScoreCursor(last.score(), last.target().articleId()), binding, scopes) : null;
            return new Results(matches, next, scanLimited && !matches.isEmpty(), Mode.SEMANTIC);
        });
    }

    private Map<Version, Summary> summaries(TrustedActor actor, Query query, String tag, Collection<Hit> hits) {
        if (hits.isEmpty()) return Map.of();
        List<String> ids = hits.stream().map(hit -> hit.target().articleId()).distinct().toList();
        Map<String, Applied> versions = store.applied(projection.model().key(), ids);
        Set<Target> matching = new HashSet<>();
        for (Hit hit : hits) {
            if (new Applied(hit.version(), hit.fence()).equals(versions.get(hit.target().articleId()))) matching.add(hit.target());
        }
        List<Summary> articlesInView = articles.semanticCandidates(query.workspaceFilters(), ids, query.view(),
                        actor.principal().subjectId(), tag).stream().map(Head::view)
                .filter(article -> matching.contains(new Target(article.scope(), article.articleId()))).toList();
        Map<Version, Summary> allowed = new HashMap<>();
        for (int start = 0; start < articlesInView.size(); start += AUTHORIZATION_BATCH) {
            List<Summary> batch = articlesInView.subList(start, Math.min(start + AUTHORIZATION_BATCH, articlesInView.size()));
            List<AccessDecision> decisions = authorization.batchCheck(actor, batch.stream().map(article ->
                    new AccessRequest(article.scope(), new ResourceRef(article.scope().tenantId(), ARTICLE, article.articleId()),
                            ARTICLE_READ, "article-semantic-search")).toList());
            for (int i = 0; i < batch.size(); i++) {
                Summary article = batch.get(i);
                if (decisions.get(i).allowed()) {
                    allowed.put(new Version(new Target(article.scope(), article.articleId()), versions.get(article.articleId())), article);
                }
            }
        }
        return allowed;
    }

    private static boolean after(Hit hit, ScoreCursor cursor) {
        return cursor == null || hit.score() < cursor.score()
                || (hit.score() == cursor.score() && hit.target().articleId().compareTo(cursor.articleId()) > 0);
    }
}
