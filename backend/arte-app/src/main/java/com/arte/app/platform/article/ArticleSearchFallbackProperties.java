package com.arte.app.platform.article;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 配置站内文章索引退化时的实例级数据库回源预算。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/01 23:19 ✾
 */
@ConfigurationProperties(prefix = "arte.article.search.fallback", ignoreUnknownFields = false)
public record ArticleSearchFallbackProperties(Mode mode, Integer concurrency, Duration interval) {

    public ArticleSearchFallbackProperties {
        mode = mode == null ? Mode.LEGACY : mode;
        if (mode == Mode.LIMITED) {
            if (concurrency == null || concurrency <= 0) {
                throw new IllegalArgumentException("arte.article.search.fallback.concurrency must be positive in LIMITED mode");
            }
            if (interval == null || interval.isZero() || interval.isNegative()) {
                throw new IllegalArgumentException("arte.article.search.fallback.interval must be positive in LIMITED mode");
            }
            interval.toNanos();
        }
    }

    /**
     * 选择沿用原回源行为、拒绝回源或按显式预算放行。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/01 23:19 ✾
     */
    public enum Mode {
        LEGACY, REJECT, LIMITED
    }
}
