package com.arte.article.pojo;

/**
 * 约束文章正文大小、嵌套深度和节点数量。
 *
 * @param maxUtf8Bytes 正文按 UTF-8 编码后的字节上限
 * @param maxNodes 正文允许包含的最大节点数
 * @param maxDepth 正文节点的最大嵌套深度
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public record ArticleContentLimits(int maxUtf8Bytes, int maxNodes, int maxDepth) {

    public static final int MAX_ATTACHMENT_REFERENCES = 256;

    public ArticleContentLimits {
        if (maxUtf8Bytes < 1 || maxUtf8Bytes > 2 * 1024 * 1024 || maxNodes < 1 || maxNodes > 50_000
                || maxDepth < 1 || maxDepth > 64) {
            throw new IllegalArgumentException("invalid article content limits");
        }
    }

    public static ArticleContentLimits defaults() {
        return new ArticleContentLimits(2 * 1024 * 1024, 50_000, 64);
    }
}
