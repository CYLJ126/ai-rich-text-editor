package com.arte.article.domain;

import java.time.Instant;

/**
 * 文章增量投影和索引重建共用的失败重试规则。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/22 15:10 ✾
 */
public final class ArticleProjectionRetryPolicy {
    public static final int MAX_ATTEMPTS = 6;

    private ArticleProjectionRetryPolicy() {
    }

    public static Instant retryAt(Instant now, int attempts) {
        return now.plusSeconds(Math.min(300, 1L << Math.min(8, attempts)));
    }
}
