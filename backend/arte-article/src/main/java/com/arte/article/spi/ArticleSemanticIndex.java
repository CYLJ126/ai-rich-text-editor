package com.arte.article.spi;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 正式正文块的全文与向量索引，返回候选和原文位置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public interface ArticleSemanticIndex {

    String SCHEMA_VERSION = "v3";

    record Model(String key, int dimension) {
    }

    record Heading(String nodeId, int level, String title) {
    }

    /**
     * UTF-16 半开区间。textStart/textEnd 相对于此向量子块的正文。
     */
    record SourceRange(String nodeId, String attribute, Integer sourceStart, Integer sourceEnd, int textStart,
                       int textEnd) {
    }

    record Passage(String id, String chunkId, int chunkOrdinal, String chunkType, List<Heading> headingPath,
                   List<SourceRange> sourceRanges, int from, int to, String digest, String content) {
        public Passage {
            headingPath = List.copyOf(headingPath);
            sourceRanges = List.copyOf(sourceRanges);
        }
    }

    record Vector(String id, float[] values) {
    }

    record Hit(Target target, long version, long fence, long revision, String chunkId, int from, int to, double score) {
    }

    /** 聊天片段检索在召回前固定文章、正文修订和已发布的索引工作代次。 */
    record PassageScope(Target target, long revision, long version, long fence, Set<String> chapterChunks) {
        public PassageScope(Target target, long revision, long version, long fence) {
            this(target, revision, version, fence, Set.of());
        }

        public PassageScope {
            chapterChunks = Set.copyOf(chapterChunks);
        }

        public boolean contains(Hit hit) {
            return target.equals(hit.target()) && revision == hit.revision() && version == hit.version() && fence == hit.fence()
                    && (chapterChunks.isEmpty() || chapterChunks.contains(hit.chunkId()));
        }
    }

    default Mono<List<Hit>> articleKeywords(Model model, PassageScope scope, String question, int limit) {
        return Mono.error(new UnsupportedOperationException("Fixed article passage search unavailable"));
    }

    default Mono<List<Hit>> articleVectors(Model model, PassageScope scope, float[] query, int limit) {
        return Mono.error(new UnsupportedOperationException("Fixed article passage search unavailable"));
    }

    Map<String, float[]> existing(Model model, Target target, Collection<String> digests);

    void put(Model model, Target target, long version, long fence, long revision, List<Passage> passages);

    void putVectors(Model model, List<Vector> vectors);

    void prune(Model model, Target target, long beforeVersion, long beforeFence);

    List<Hit> nearest(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions, int limit);

    List<Hit> nearest(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions, int limit,
                      boolean missingAllowed);

    List<Hit> fullText(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions, int limit);

    List<Hit> nearest(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions, int limit,
                      boolean missingAllowed, List<String> articleIds);

    List<Hit> fullText(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions, int limit,
                       List<String> articleIds);

    default Mono<Map<String, float[]>> existingReactive(Model model, Target target, Collection<String> digests) {
        return Mono.fromCallable(() -> existing(model, target, digests)).subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<Void> putReactive(Model model, Target target, long version, long fence, long revision, List<Passage> passages) {
        return Mono.<Void>fromRunnable(() -> put(model, target, version, fence, revision, passages))
                .subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<Void> putVectorsReactive(Model model, List<Vector> vectors) {
        return Mono.<Void>fromRunnable(() -> putVectors(model, vectors)).subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<Void> pruneReactive(Model model, Target target, long beforeVersion, long beforeFence) {
        return Mono.<Void>fromRunnable(() -> prune(model, target, beforeVersion, beforeFence)).subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<List<Hit>> nearestReactive(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions,
                                            int limit, boolean missingAllowed, List<String> articleIds) {
        return Mono.fromCallable(() -> {
            if (articleIds != null) return nearest(model, scopes, query, excludedVersions, limit, missingAllowed, articleIds);
            return missingAllowed ? nearest(model, scopes, query, excludedVersions, limit, true)
                    : nearest(model, scopes, query, excludedVersions, limit);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    default Mono<List<Hit>> fullTextReactive(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions,
                                             int limit, List<String> articleIds) {
        return Mono.fromCallable(() -> articleIds == null ? fullText(model, scopes, query, excludedVersions, limit)
                : fullText(model, scopes, query, excludedVersions, limit, articleIds)).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Lexical candidates for a natural-language question, limited to the already readable articles.
     */
    Mono<List<Hit>> questionTextReactive(Model model, List<Scope> scopes, String question, int limit, List<String> articleIds);

    static String articleKey(String articleId, long version, long fence) {
        return ContentDigests.key(articleId, Long.toString(version), Long.toString(fence));
    }
}
