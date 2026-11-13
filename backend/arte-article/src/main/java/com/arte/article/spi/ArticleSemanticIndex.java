package com.arte.article.spi;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 正式正文块的向量索引，返回候选和原文位置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public interface ArticleSemanticIndex {

    record Model(String key, int dimension) {
    }

    record Passage(String id, String chunkId, int from, int to, String digest, float[] vector) {
    }

    record Hit(Target target, long version, long fence, long revision, String chunkId, int from, int to, double score) {
    }

    Map<String, float[]> existing(Model model, Target target, Collection<String> digests);

    void put(Model model, Target target, long version, long fence, long revision, List<Passage> passages);

    void prune(Model model, Target target, long beforeVersion, long beforeFence);

    List<Hit> nearest(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions, int limit);

    static String articleKey(String articleId, long version, long fence) {
        return ContentDigests.key(articleId, Long.toString(version), Long.toString(fence));
    }
}
