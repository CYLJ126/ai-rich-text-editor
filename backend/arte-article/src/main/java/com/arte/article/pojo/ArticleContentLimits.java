package com.arte.article.pojo;

/**
 * 文章内容上限
 * <p>
 * 与共享 Schema 一致的内容上限；完整树验证在 AC1 的 Codec 实现。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public record ArticleContentLimits(int maxUtf8Bytes, int maxNodes, int maxDepth) {

    public ArticleContentLimits {
        if (maxUtf8Bytes < 1 || maxUtf8Bytes > 2 * 1024 * 1024 || maxNodes < 1 || maxNodes > 50_000
                || maxDepth < 1 || maxDepth > 64) throw new IllegalArgumentException("invalid article content limits");
    }

    public static ArticleContentLimits defaults() {
        return new ArticleContentLimits(2 * 1024 * 1024, 50_000, 64);
    }
}
