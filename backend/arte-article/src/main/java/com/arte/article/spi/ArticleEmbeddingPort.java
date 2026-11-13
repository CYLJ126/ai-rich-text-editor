package com.arte.article.spi;

/**
 * 文章索引使用的本地嵌入模型与同一模型的输入计量。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public interface ArticleEmbeddingPort {

    String modelVersion();

    int dimension();

    int tokenCount(String text);

    float[] embed(String text);
}
