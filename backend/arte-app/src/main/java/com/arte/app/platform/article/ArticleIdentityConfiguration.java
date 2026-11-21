package com.arte.app.platform.article;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
    ArticleActorResolver articleActorResolver(R2dbcRbacIdentityService identities, PublicTransactionRunner transactions) {
        return authentication -> transactions.required(() -> identities.requireCurrentActor(authentication))
                .map(R2dbcRbacIdentityService.CurrentActor::actor);
    }
}
