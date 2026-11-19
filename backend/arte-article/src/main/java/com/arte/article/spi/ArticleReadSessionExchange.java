package com.arte.article.spi;

import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 校验当前交付规则和分享密钥，在同一事务签发匿名阅读会话。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:27 ✾
 */
public interface ArticleReadSessionExchange {
    Mono<SessionToken> exchange(String deliveryId, String secret);

    /**
     * 已提交的匿名阅读会话令牌及 Cookie 的剩余有效期。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 15:27 ✾
     */
    record SessionToken(String value, Duration age) {
    }
}
