package com.arte.article.spi;

import com.arte.core.pojo.platform.TrustedActor;

import java.util.Optional;

/**
 * 从当前 HTTP 会话取得可信的文章操作身份。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public interface ArticleActorResolver {

    /**
     * 从当前会话取得操作人。
     */
    TrustedActor currentActor();

    /**
     * Resolve only server-authenticated transport identities.
     */
    default TrustedActor authenticatedActor(org.springframework.security.core.Authentication authentication) {
        throw new org.springframework.security.access.AccessDeniedException("Authenticated transport identity is unavailable");
    }

    /**
     * 必须在调用方原写事务中复核当前账户、会话及稳定主体。
     */
    TrustedActor currentActorInTransaction();

    /**
     * 为调用方已获准查看的文章关联主体解析当前登录名。
     */
    default Optional<String> authorName(String author) {
        return Optional.empty();
    }
}
