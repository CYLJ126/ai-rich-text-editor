package com.arte.article.application;

import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleSemanticIndex.Hit;
import com.arte.article.spi.ArticleSemanticIndex.Model;
import com.arte.article.spi.ArticleSemanticIndex.PassageScope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/** 按服务端校验的单篇正式修订检索，并将索引命中映射回稳定正文节点。 */
public final class ArticlePassageRetrieval {
    private static final int RECALL_WINDOW = 128;
    private static final int LEXICAL_RANKS = 10;
    public static final int MAX_EVIDENCE = 32;

    private final ArticleSemanticProjection projection;
    private final ArticleSemanticIndex index;
    private final Scheduler scheduler;
    private final boolean multiChapter;
    private final boolean rerank;

    public ArticlePassageRetrieval(ArticleSemanticProjection projection, ArticleSemanticIndex index, Scheduler scheduler) {
        this(projection, index, scheduler, false, false);
    }

    public ArticlePassageRetrieval(ArticleSemanticProjection projection, ArticleSemanticIndex index, Scheduler scheduler,
                                   boolean multiChapter, boolean rerank) {
        this.projection = projection;
        this.index = index;
        this.scheduler = scheduler;
        this.multiChapter = multiChapter;
        this.rerank = rerank;
    }

    public String strategyVersion() {
        return "hybrid-v1:" + (multiChapter ? "branches-v1" : "single") + ":" + (rerank ? "coverage-v1" : "no-rerank");
    }

    public static String rewriteFollowUp(String question, String previousQuestion) {
        return ArticleRetrievalStrategy.rewrite(question, previousQuestion);
    }

    public static boolean isFollowUp(String question) {
        return ArticleRetrievalStrategy.isFollowUp(question);
    }
    public String modelKey() {
        if (!projection.semanticAvailable()) throw new ArticleFailure(INDEX_NOT_READY);
        return projection.model().key();
    }

    public Mono<List<ResourceVersionRef>> find(PassageScope scope, Document document, String question, int topK) {
        return find(scope, document, question, topK, projection.model());
    }

    public String retainedVersionModelKey() {
        modelKey();
        return projection.versionModel().key();
    }

    public Mono<Void> writeRetainedVersion(PassageScope scope, Document document) {
        return Mono.defer(() -> {
            modelKey();
            return projection.writeVersion(scope, document, scheduler);
        });
    }

    public Mono<Void> pruneRetainedVersion(PassageScope scope, String modelKey) {
        return projection.pruneVersion(scope, modelKey);
    }

    public Mono<List<ResourceVersionRef>> findRetainedVersion(PassageScope indexScope, Document body, ResourceVersionRef source,
                                                              String question, int topK) {
        return find(indexScope, body, question, topK, projection.versionModel()).map(refs -> refs.stream().map(ref ->
                new ResourceVersionRef(source.resourceType(), source.resourceId(), source.version(), source.draftId(),
                        ref.rangeRef(), source.contentDigest(), source.draftRevision())).toList());
    }

    private Mono<List<ResourceVersionRef>> find(PassageScope scope, Document document, String question, int topK, Model model) {
        if (topK < 1 || topK > MAX_EVIDENCE || question.isBlank()) {
            return Mono.error(new IllegalArgumentException("Invalid article retrieval input"));
        }
        return Mono.defer(() -> {
            modelKey();
            var queries = ArticleRetrievalStrategy.queries(question, multiChapter);
            return Flux.fromIterable(queries).concatMap(query -> branch(model, scope, query), 1).collectList()
                    .publishOn(scheduler).map(branches -> {
                        var ranked = branches.size() == 1 ? branches.getFirst().stream().limit(MAX_EVIDENCE).toList()
                                : ArticleRetrievalStrategy.merge(branches, MAX_EVIDENCE);
                        if (ranked.isEmpty()) return List.of();
                        var chunks = projection.chunks(scope.target(), document).stream()
                                .collect(Collectors.toMap(TiptapJsonParser.Chunk::id, chunk -> chunk));
                        if (rerank) ranked = ArticleRetrievalStrategy.rerank(question, ranked, hit -> {
                            var chunk = chunks.get(hit.chunkId());
                            return valid(hit, chunk) ? chunk.text().substring(hit.from(), hit.to()) : "";
                        });
                        return evidence(scope, document, ranked, chunks, topK);
                    });
        });
    }

    private Mono<List<Hit>> branch(Model model, PassageScope scope, String query) {
        var lexical = index.articleKeywords(model, scope, query, RECALL_WINDOW);
        var vectors = Mono.fromCallable(() -> projection.queryVector(query)).subscribeOn(scheduler)
                .flatMap(vector -> index.articleVectors(model, scope, vector, RECALL_WINDOW));
        return Mono.zip(lexical, vectors).publishOn(scheduler).map(branches -> ArticlePassageRanker.rank(
                branches.getT1().stream().filter(scope::contains).limit(LEXICAL_RANKS).toList(),
                branches.getT2().stream().filter(scope::contains).toList()));
    }

    private List<ResourceVersionRef> evidence(PassageScope scope, Document document, List<Hit> hits,
                                               Map<String, TiptapJsonParser.Chunk> chunks, int topK) {
        Map<String, String> sourceBlocks = new HashMap<>();
        for (JsonNode node : ArticleAnchors.document(document.json()).path("content")) {
            String id = node.path("attrs").path("nodeId").asString(null);
            if (id != null) mapBlocks(node, id, sourceBlocks);
        }
        var refs = new LinkedHashSet<ResourceVersionRef>();
        for (Hit hit : hits) {
            var chunk = chunks.get(hit.chunkId());
            if (!valid(hit, chunk)) continue;
            var sources = chunk.sources().stream()
                    .filter(range -> range.textStart() < hit.to() && range.textEnd() > hit.from())
                    .map(range -> sourceBlocks.get(range.nodeId())).filter(java.util.Objects::nonNull).distinct().toList();
            if (sources.isEmpty()) continue;
            String range = ArticleChatMarkdown.PREFIX + "evidence:" + sources.getFirst() + ":" + sources.getLast();
            refs.add(new ResourceVersionRef(ARTICLE.value(), scope.target().articleId(), Long.toString(scope.revision()),
                    null, range, document.digest()));
            if (refs.size() == topK) break;
        }
        return List.copyOf(refs);
    }

    private static boolean valid(Hit hit, TiptapJsonParser.Chunk chunk) {
        return chunk != null && hit.from() >= 0 && hit.to() > hit.from() && hit.to() <= chunk.text().length();
    }

    private static void mapBlocks(JsonNode node, String block, Map<String, String> result) {
        String id = node.path("attrs").path("nodeId").asString(null);
        if (id != null) result.put(id, block);
        for (JsonNode child : node.path("content")) mapBlocks(child, block, result);
    }
}
