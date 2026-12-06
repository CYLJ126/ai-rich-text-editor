package com.arte.article.application;

import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.ArticleFeedCursor.ScoreCursor;
import com.arte.article.application.ArticleReadData.Cursor;
import com.arte.article.application.TiptapJsonParser.Chunk;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch;
import com.arte.article.contract.ArticleSearch.Match;
import com.arte.article.contract.ArticleSearch.Mode;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleSearch.Results;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleDocumentStore;
import com.arte.article.infrastructure.ArticleDocumentStore.FeedRow;
import com.arte.article.infrastructure.ArticleDocumentStore.Head;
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
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Stream;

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
    private static final int QUESTION_LEXICAL_RANKS = 10;
    private static final int QUESTION_RRF_OFFSET = 8;
    private static final double QUESTION_LEXICAL_WEIGHT = 1.2;
    private static final double QUESTION_AGREEMENT_WEIGHT = 0.05;
    private static final double QUESTION_ARTICLE_LEXICAL_WEIGHT = 1.25;
    private static final int QUESTION_SHORT_PASSAGE_LENGTH = 80;
    private static final double QUESTION_SHORT_PASSAGE_DISCOUNT = 0.6;
    private static final int QUESTION_EVIDENCE_LIMIT = 5;
    private static final int QUESTION_VECTOR_LEADERS = 2;
    private static final int MAX_WINDOWS = 4;
    private static final int AUTHORIZATION_BATCH = 100;
    private static final int SCOPE_BATCH = 512;
    private static final int RRF_OFFSET = 60;
    private static final Comparator<Hit> RANK = Comparator.comparingDouble(Hit::score).reversed()
            .thenComparing(hit -> hit.target().articleId()).thenComparing(Hit::chunkId).thenComparingInt(Hit::from);
    private static final Comparator<Ranked> PASSAGE_TIE_BREAKER = Comparator
            .comparing((Ranked item) -> item.target().articleId()).thenComparing(item -> item.passage().chunkId())
            .thenComparingInt(item -> item.passage().from()).thenComparingInt(item -> item.passage().to());
    private final ArticleSemanticProjection projection;
    private final ArticleSemanticIndex index;
    private final ArticleSemanticStore store;
    private final ArticleDocumentStore articles;
    private final AuthorizationService authorization;
    private final SynchronousTransactionRunner tx;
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

    private record PassageKey(Version version, String chunk, int from, int to) {
        private PassageKey(Hit hit) {
            this(new Version(hit), hit.chunkId(), hit.from(), hit.to());
        }
    }

    private record PassageWindow(List<Hit> text, List<Hit> vectors, boolean limited) {
        private PassageWindow merge(PassageWindow other) {
            return new PassageWindow(best(text, other.text), best(vectors, other.vectors),
                    limited || other.limited || text.size() + other.text.size() > CHUNK_WINDOW
                            || vectors.size() + other.vectors.size() > CHUNK_WINDOW);
        }

        private static List<Hit> best(List<Hit> left, List<Hit> right) {
            return Stream.concat(left.stream(), right.stream()).sorted(RANK).limit(CHUNK_WINDOW).toList();
        }
    }

    private record PassageDocument(Summary article, Map<String, Chunk> chunks) {
    }

    public ArticleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index,
                                        ArticleSearchIndex titles, String cursorKey) {
        this(projection, index, null, null, null, null, cursorKey, titles, null);
    }

    public ArticleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index, ArticleSemanticStore store,
                                        ArticleDocumentStore articles, AuthorizationService authorization, SynchronousTransactionRunner tx,
                                        String cursorKey) {
        this(projection, index, store, articles, authorization, tx, cursorKey, null, null);
    }

    public ArticleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index, ArticleSemanticStore store,
                                        ArticleDocumentStore articles, AuthorizationService authorization, SynchronousTransactionRunner tx,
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

    public boolean semanticAvailable() {
        return projection.semanticAvailable();
    }

    Results query(TrustedActor actor, Query query) {
        List<Scope> scopes = query.workspaceFilters();
        String tag = query.tag() == null ? null : ArticleOrganizationService.normalizeTag(query.tag());
        String binding = scoreBinding(actor.principal().subjectId(), query);
        ScoreCursor cursor = scoreCursor(query, binding);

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
            if (query.mode() != Mode.SEMANTIC) limited |= recallTitles(query, titleHits, () -> articles.publicTags());
        } catch (IllegalStateException | IllegalArgumentException failure) {
            LOG.debug("Article search unavailable ({})", failure.getClass().getSimpleName());
            throw new ArticleFailure(INDEX_NOT_READY);
        }
        boolean scanLimited = limited;
        return tx.readOnly(() -> results(actor, query, tag, cursor, binding, text, vectors, titleHits, scanLimited));
    }

    private String scoreBinding(String subject, Query query) {
        String tag = query.tag() == null ? "" : ArticleOrganizationService.normalizeTag(query.tag());
        List<String> fields = new ArrayList<>(List.of("article-search", subject, projection.model().key(), query.mode().name(),
                query.keyword(), query.view().name(), tag, Integer.toString(query.limit())));
        if (query.filters() != null) fields.add(query.filters().cursorDigest());
        if (query.titleOnly()) fields.add("title-only");
        ArticleTagAdapter.appendFilterIdentity(fields, query.tagSelection());
        return ContentDigests.key(fields.toArray(String[]::new));
    }

    private ScoreCursor scoreCursor(Query query, String binding) {
        String cursor = query.cursor();
        if (cursor != null && !cursor.startsWith("s.")) throw new IllegalArgumentException("invalid article search cursor");
        return cursor == null ? null : cursors.decodeScore(cursor.substring(2), binding, query.workspaceFilters());
    }

    /**
     * 私有索引候选的数据库资格与固定正文，绑定当前搜索主体及过滤条件。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:20 ✾
     */
    public interface IndexedFacts {
        boolean publicTags();

        Mono<Void> validateFilters();

        Flux<List<String>> visibleScopeBatches(int size);

        Mono<Results> verify(Set<Target> targets, String model, Function<VerifiedIndex, Mono<Results>> query);
    }

    /**
     * 当前数据库快照中的正文、状态与索引代次。正文按实际匹配按需读取。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:20 ✾
     */
    public record VerifiedIndex(Map<Target, Summary> articles, Map<String, Applied> applied,
                                Map<Scope, String> generations, Function<Summary, Mono<IndexedRevision>> revision) {
    }

    /**
     * 通过过滤条件复核的固定修订。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:20 ✾
     */
    public record IndexedRevision(Metadata metadata, Document document) {
    }

    public Mono<Results> queryIndexed(String subject, Query query, IndexedFacts facts) {
        return Mono.defer(() -> {
            if ((query.mode() == Mode.SEMANTIC || query.mode() == Mode.HYBRID) && !semanticAvailable())
                return Mono.error(new ArticleFailure(INDEX_NOT_READY));
            var binding = scoreBinding(subject, query);
            var cursor = scoreCursor(query, binding);
            Map<Version, Hit> text = new HashMap<>();
            Map<Version, Hit> vectors = new HashMap<>();
            List<TitleHit> titleHits = new ArrayList<>();
            return facts.validateFilters().then(Mono.defer(() -> recallIndexed(query, facts, text, vectors)))
                    .flatMap(limited -> query.mode() == Mode.SEMANTIC ? Mono.just(limited)
                            : recallTitlesReactive(query, titleHits, titleFilters(query, facts::publicTags), new HashSet<>(), 0)
                                    .map(titleLimited -> titleLimited || limited))
                    .flatMap(limited -> {
                        Set<Target> targets = new HashSet<>();
                        text.values().forEach(hit -> targets.add(hit.target()));
                        vectors.values().forEach(hit -> targets.add(hit.target()));
                        titleHits.forEach(hit -> targets.add(hit.target()));
                        return facts.verify(targets, projection.model().key(), verified -> {
                            var ranked = rank(query.mode(), current(text.values(), verified.articles(), verified.applied()),
                                    current(vectors.values(), verified.articles(), verified.applied()), titleHits, verified.articles(),
                                    scope -> verified.generations().getOrDefault(scope, ArticleSearchStore.INITIAL_GENERATION));
                            return Flux.fromIterable(ranked).filter(hit -> after(hit, cursor)).concatMap(hit ->
                                            verified.revision().apply(verified.articles().get(hit.target()))
                                                    .publishOn(Schedulers.boundedElastic()).mapNotNull(revision ->
                                                            renderCurrent(verified.articles().get(hit.target()), hit.passage(), query,
                                                                    revision.metadata(), revision.document()))
                                                    .map(match -> Map.entry(hit, match)), 1)
                                    .take(query.limit() + 1L).collectList().map(matches -> {
                                        boolean more = matches.size() > query.limit();
                                        var page = matches.subList(0, Math.min(query.limit(), matches.size()));
                                        String next = null;
                                        if (more) {
                                            var last = page.getLast().getKey();
                                            next = "s." + cursors.encodeScore(new ScoreCursor(last.score(), last.target().articleId()),
                                                    binding, query.workspaceFilters());
                                        }
                                        return new Results(page.stream().map(Map.Entry::getValue).toList(), next, limited, query.mode());
                                    });
                        });
                    });
        });
    }

    /**
     * A bounded, readable passage window for generation. Article list scoring and pagination use queryIndexed.
     */
    public Mono<Results> queryPassages(Query query, IndexedFacts facts) {
        if (!semanticAvailable() || query.mode() != Mode.HYBRID) {
            return Mono.error(new ArticleFailure(INDEX_NOT_READY));
        }
        if (query.cursor() != null || query.titleOnly()) {
            return Mono.error(new IllegalArgumentException("Passage retrieval uses a single bounded result window"));
        }
        var model = projection.model();
        var vector = Mono.fromCallable(() -> projection.queryVector(query.keyword()))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(RuntimeException.class, failure -> new ArticleFailure(INDEX_NOT_READY)).cache();
        return facts.validateFilters().thenMany(facts.visibleScopeBatches(SCOPE_BATCH))
                .filter(ids -> !ids.isEmpty())
                .concatMap(ids -> Mono.zip(
                                index.questionTextReactive(model, query.workspaceFilters(), query.keyword(), CHUNK_WINDOW, ids),
                                vector.flatMap(values -> index.nearestReactive(model, query.workspaceFilters(), values,
                                        Set.of(), CHUNK_WINDOW, true, ids)))
                        .onErrorMap(RuntimeException.class, failure -> new ArticleFailure(INDEX_NOT_READY))
                        .map(pair -> new PassageWindow(pair.getT1(), pair.getT2(),
                                pair.getT1().size() >= CHUNK_WINDOW || pair.getT2().size() >= CHUNK_WINDOW)), 1)
                .reduce(new PassageWindow(List.of(), List.of(), false), PassageWindow::merge)
                .flatMap(window -> {
                    Set<Target> targets = new HashSet<>();
                    Stream.concat(window.text().stream(), window.vectors().stream()).forEach(hit -> targets.add(hit.target()));
                    if (targets.isEmpty()) return Mono.just(new Results(List.of(), null, false, Mode.HYBRID));
                    return facts.verify(targets, model.key(), verified -> renderPassageWindow(query, window, verified));
                });
    }

    private Mono<Results> renderPassageWindow(Query query, PassageWindow window, VerifiedIndex verified) {
        var lexical = current(window.text(), verified.articles(), verified.applied()).stream().limit(QUESTION_LEXICAL_RANKS).toList();
        var ranked = rankPassages(lexical,
                current(window.vectors(), verified.articles(), verified.applied()));
        Map<Target, Mono<PassageDocument>> revisions = new HashMap<>();
        return Flux.fromIterable(ranked).concatMap(hit -> revisions.computeIfAbsent(hit.target(), target -> {
                    var summary = verified.articles().get(target);
                    return verified.revision().apply(summary).publishOn(Schedulers.boundedElastic()).map(revision -> {
                        Map<String, Chunk> chunks = new HashMap<>();
                        projection.chunks(target, revision.document()).forEach(chunk -> chunks.put(chunk.id(), chunk));
                        return new PassageDocument(summary.withMetadata(revision.metadata()), chunks);
                    }).cache();
                }).mapNotNull(document -> renderPassage(document.article(), hit, document.chunks().get(hit.chunkId()))), 1)
                .take(query.limit() + 1L).collectList().map(matches -> new Results(
                        matches.subList(0, Math.min(query.limit(), matches.size())), null,
                        window.limited() || matches.size() > query.limit(), Mode.HYBRID));
    }

    static List<Hit> rankPassages(List<Hit> text, List<Hit> vectors) {
        Map<PassageKey, Ranked> scores = new HashMap<>();
        scorePassageBranch(scores, text, QUESTION_LEXICAL_WEIGHT);
        Map<Version, Double> articleLexicalScores = new HashMap<>();
        scores.forEach((key, ranked) -> articleLexicalScores.merge(key.version(), ranked.score(), Math::max));
        scorePassageBranch(scores, vectors, 1.0);
        var passageScores = scores.values().stream().map(ranked -> {
            var passage = ranked.passage();
            int passageLength = Math.clamp(passage.to() - passage.from(), 0, QUESTION_SHORT_PASSAGE_LENGTH);
            double shortfall = 1.0 - (double) passageLength / QUESTION_SHORT_PASSAGE_LENGTH;
            double passageWeight = 1.0 - QUESTION_SHORT_PASSAGE_DISCOUNT * shortfall;
            return new Ranked(ranked.target(), passage, passageWeight * ranked.score());
        }).toList();
        var fused = passageScores.stream().map(ranked -> {
                    // Use the strongest lexical passage once per article version, even when many passages match.
                    double articleScore = articleLexicalScores.getOrDefault(new Version(ranked.passage()), 0.0);
                    return new Ranked(ranked.target(), ranked.passage(), ranked.score()
                            + QUESTION_ARTICLE_LEXICAL_WEIGHT * articleScore);
                }).sorted(Comparator.comparingDouble(Ranked::score).reversed().thenComparing(PASSAGE_TIE_BREAKER))
                .map(Ranked::passage).toList();
        return retainIndependentVectorPassage(fused, passageScores, vectors);
    }

    private static List<Hit> retainIndependentVectorPassage(List<Hit> fused, List<Ranked> passageScores,
                                                            List<Hit> vectors) {
        if (fused.size() <= QUESTION_EVIDENCE_LIMIT || vectors.isEmpty()) return fused;
        var dominant = fused.getFirst().target();
        if (fused.subList(0, QUESTION_EVIDENCE_LIMIT).stream().anyMatch(hit -> !hit.target().equals(dominant))) {
            return fused;
        }
        var vectorLeaders = vectors.stream().map(PassageKey::new).distinct().limit(QUESTION_VECTOR_LEADERS).toList();
        var displaced = passageScores.stream()
                .sorted(Comparator.comparingDouble(Ranked::score).reversed().thenComparing(PASSAGE_TIE_BREAKER))
                .limit(QUESTION_EVIDENCE_LIMIT).map(Ranked::passage)
                .filter(hit -> !hit.target().equals(dominant) && vectorLeaders.contains(new PassageKey(hit)))
                .findFirst();
        if (displaced.isEmpty()) return fused;
        // Preserve one independently competitive passage without reordering the leading four.
        var guarded = new ArrayList<>(fused);
        guarded.remove(displaced.get());
        guarded.add(QUESTION_EVIDENCE_LIMIT - 1, displaced.get());
        return List.copyOf(guarded);
    }

    private static void scorePassageBranch(Map<PassageKey, Ranked> scores, List<Hit> branch, double weight) {
        Set<PassageKey> seen = new HashSet<>();
        int rank = 0;
        for (Hit hit : branch) {
            var key = new PassageKey(hit);
            if (!seen.add(key)) continue;
            double score = weight / (QUESTION_RRF_OFFSET + ++rank);
            // A strong rank in either branch carries more weight than weak agreement between branches.
            scores.merge(key, new Ranked(hit.target(), hit, score), (left, right) -> {
                double strongest = Math.max(left.score(), right.score());
                double agreement = Math.min(left.score(), right.score());
                return new Ranked(left.target(), left.passage(), strongest + QUESTION_AGREEMENT_WEIGHT * agreement);
            });
        }
    }

    private Mono<Boolean> recallIndexed(Query query, IndexedFacts facts, Map<Version, Hit> text, Map<Version, Hit> vectors) {
        if (query.titleOnly()) return Mono.just(false);
        var filters = query.filters();
        boolean scoped = query.tagSelection() != null || query.tag() != null || filters != null
                && (filters.catalogId() != null || filters.author() != null
                || facts.publicTags() && (!filters.tagIds().isEmpty() || !filters.tagNames().isEmpty()));
        var vector = query.mode() == Mode.INDEXED ? Mono.just(Optional.<float[]>empty())
                : Mono.fromCallable(() -> Optional.of(projection.queryVector(query.keyword())))
                        .subscribeOn(Schedulers.boundedElastic())
                        .onErrorMap(RuntimeException.class, failure -> new ArticleFailure(INDEX_NOT_READY)).cache();
        if (!scoped) return vector.flatMap(queryVector -> recallPassagesReactive(query, null, queryVector.orElse(null), text, vectors));
        return facts.visibleScopeBatches(SCOPE_BATCH).filter(ids -> !ids.isEmpty()).concatMap(ids ->
                vector.flatMap(queryVector -> recallPassagesReactive(query, ids, queryVector.orElse(null), text, vectors))
                        .map(limited -> {
                            boolean textLimited = keepBest(text);
                            boolean vectorLimited = keepBest(vectors);
                            return limited || textLimited || vectorLimited;
                        }), 1).reduce(false, (left, right) -> left || right);
    }

    private Mono<Boolean> recallPassagesReactive(Query query, List<String> ids, float[] vector,
                                                   Map<Version, Hit> text, Map<Version, Hit> vectors) {
        var scopes = query.workspaceFilters();
        var model = projection.model();
        Mono<Boolean> lexical = query.mode() == Mode.SEMANTIC ? Mono.just(false)
                : recallReactive(text, excluded -> index.fullTextReactive(model, scopes, query.keyword(), excluded, CHUNK_WINDOW, ids),
                        new HashSet<>(), 0);
        if (vector == null) return lexical;
        return lexical.flatMap(limited -> recallReactive(vectors, excluded ->
                        index.nearestReactive(model, scopes, vector, excluded, CHUNK_WINDOW, query.mode() == Mode.HYBRID, ids),
                        new HashSet<>(), 0)
                .map(vectorLimited -> limited || vectorLimited));
    }

    private static Mono<Boolean> recallReactive(Map<Version, Hit> ranked, Function<Set<String>, Mono<List<Hit>>> query,
                                                 Set<String> seen, int window) {
        return Mono.defer(() -> query.apply(seen)).onErrorMap(Exception.class, failure -> new ArticleFailure(INDEX_NOT_READY))
                .flatMap(hits -> {
                    mergeRecall(ranked, seen, hits);
                    if (hits.size() < CHUNK_WINDOW) return Mono.just(false);
                    if (window + 1 == MAX_WINDOWS) return Mono.just(true);
                    return recallReactive(ranked, query, seen, window + 1);
                });
    }

    private Mono<Boolean> recallTitlesReactive(Query query, List<TitleHit> hits, ArticleSearch.Filters filters,
                                                Set<String> seen, int window) {
        if (titles == null) return Mono.just(false);
        var scopes = query.tagSelection() == null ? query.workspaceFilters() : List.of(query.tagSelection().scope());
        return Mono.defer(() -> titles.searchTitlesReactive(scopes, query.keyword(), seen, CHUNK_WINDOW, filters, query.titleOnly()))
                .onErrorMap(Exception.class, failure -> new ArticleFailure(INDEX_NOT_READY))
                .flatMap(page -> {
                    hits.addAll(page);
                    page.forEach(hit -> seen.add(ArticleSearchIndex.projectionKey(hit.target().articleId(), hit.generation())));
                    if (page.size() < CHUNK_WINDOW) return Mono.just(false);
                    if (window + 1 == MAX_WINDOWS) return Mono.just(true);
                    return recallTitlesReactive(query, hits, filters, seen, window + 1);
                });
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
            mergeRecall(ranked, seen, hits);
            if (hits.size() < CHUNK_WINDOW) return false;
        }
        return true;
    }

    private static void mergeRecall(Map<Version, Hit> ranked, Set<String> seen, List<Hit> hits) {
        for (Hit hit : hits) {
            ranked.merge(new Version(hit), hit, (a, b) -> RANK.compare(a, b) <= 0 ? a : b);
            seen.add(ArticleSemanticIndex.articleKey(hit.target().articleId(), hit.version(), hit.fence()));
        }
    }

    private static ArticleSearch.Filters titleFilters(Query query, BooleanSupplier publicTags) {
        var filters = query.filters();
        if (filters != null && (!filters.tagIds().isEmpty() || !filters.tagNames().isEmpty()) && publicTags.getAsBoolean()) {
            return new ArticleSearch.Filters(filters.author(), filters.catalogId(), filters.minCharacterCount(),
                    filters.maxCharacterCount(), null, null, filters.updatedFrom(), filters.updatedTo(),
                    filters.createdFrom(), filters.createdTo());
        }
        return filters;
    }

    private boolean recallTitles(Query query, List<TitleHit> hits, BooleanSupplier publicTags) {
        if (titles == null) return false;
        Set<String> seen = new HashSet<>();
        var filters = titleFilters(query, publicTags);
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
        List<Ranked> ranked = rank(query.mode(), textHits, vectorHits, titles, allowed,
                scope -> search.generation(scope, false).view().activeGeneration());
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

    private List<Ranked> rank(Mode mode, List<Hit> text, List<Hit> vectors, List<TitleHit> titles, Map<Target, Summary> allowed,
                              Function<Scope, String> generations) {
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
            String generation = active.computeIfAbsent(hit.target().scope(), generations);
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
        ArticleReadData.RevisionData revision = articles.revision(target, article.revisionNo()).orElse(null);
        if (revision == null) return null;
        if (query.filters() != null && !articles.matchesFacets(target, revision, query.filters())) return null;
        return renderCurrent(article, hit, query, revision.view().metadata(), new Document(
                revision.view().document().canonicalJson(), revision.digest(), revision.plainText()));
    }

    private Match renderCurrent(Summary article, Hit hit, Query query, Metadata metadata, Document document) {
        Summary preview = article.withMetadata(metadata);
        if (hit == null) return new Match(preview, preview.summary(), null);
        var passage = new ArticleSearch.RankedPassage(hit.chunkId(), hit.from(), hit.to());
        if (query.mode() != Mode.SEMANTIC) {
            var exact = ArticleSearchText.find(document.json(), query.keyword());
            if (exact != null) return new Match(preview, exact.excerpt(), exact.nodeId(), passage);
        }
        Chunk chunk = projection.chunks(hit.target(), document).stream().filter(c -> c.id().equals(hit.chunkId())).findFirst().orElse(null);
        return renderPassage(preview, hit, chunk);
    }

    private static Match renderPassage(Summary preview, Hit hit, Chunk chunk) {
        if (chunk == null || hit.from() < 0 || hit.to() <= hit.from() || hit.to() > chunk.text().length()) return null;
        String nodeId = chunk.sources().stream().filter(source -> source.textEnd() > hit.from() && source.textStart() < hit.to())
                .map(TiptapJsonParser.SourceRange::nodeId).findFirst().orElse(null);
        return new Match(preview, ArticleSearchText.excerpt(chunk.text().substring(hit.from(), hit.to()), 0), nodeId,
                new ArticleSearch.RankedPassage(hit.chunkId(), hit.from(), hit.to()));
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
