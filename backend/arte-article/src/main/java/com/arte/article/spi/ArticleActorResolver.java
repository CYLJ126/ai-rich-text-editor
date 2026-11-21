package com.arte.article.spi;

import com.arte.core.pojo.platform.TrustedActor;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

/**
 * 从当前 HTTP 会话取得可信的文章操作身份。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@FunctionalInterface
public interface ArticleActorResolver {

    /**
     * 将已通过 Spring Security 认证的会话解析为文章操作人。
     */
    Mono<TrustedActor> resolve(Authentication authentication);
}
