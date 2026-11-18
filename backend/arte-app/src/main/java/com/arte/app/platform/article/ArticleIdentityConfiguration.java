package com.arte.app.platform.article;

import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.platform.TrustedActor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;

/**
 * 复用既有稳定主体与当前会话校验；文章不依赖 app，也不从客户端绑定 actor。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform.identity", name = "enabled", havingValue = "true")
public class ArticleIdentityConfiguration {

    @Bean("articleActorResolver")
    ArticleActorResolver articleActorResolver(RbacIdentityProvider identities) {
        return new ArticleActorResolver() {
            @Override
            public TrustedActor authenticatedActor(org.springframework.security.core.Authentication authentication) {
                return identities.actor(authentication);
            }

            @Override
            public TrustedActor currentActor() {
                return identities.actor(SecurityContextHolder.getContext().getAuthentication());
            }

            @Override
            public TrustedActor currentActorInTransaction() {
                return identities.actorCurrent(SecurityContextHolder.getContext().getAuthentication());
            }

            @Override
            public Optional<String> authorName(String author) {
                return identities.subjectName(author);
            }
        };
    }
}
