package com.arte.article.configuration;

import com.arte.article.application.ArticleResourceAccess;
import com.arte.article.application.ArticleTagAdapter;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.core.spi.tag.TagDictionaryListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Clock;

/**
 * 新版文章使用平台公共标签时装配资源适配和字典投影。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"arte.platform.identity.enabled",
        "arte.platform.persistence.enabled", "arte.platform.workspace.enabled", "arte.article.organization.enabled"},
        havingValue = "true")
class ArticleTagConfiguration {

    static boolean enabled(Environment environment) {
        return java.util.stream.Stream.of("arte.platform.identity.enabled",
                        "arte.platform.persistence.enabled", "arte.platform.workspace.enabled", "arte.article.organization.enabled")
                .allMatch(property -> environment.getProperty(property, Boolean.class, false));
    }

    @Bean
    ArticleTagAdapter articleTagAdapter(ArticleResourceAccess descriptors, ArticleJdbcStore articles,
                                        ArticlePersistenceContext context) {
        return new ArticleTagAdapter(descriptors, articles, context.transactions(), Clock.systemUTC());
    }

    @Bean
    TagDictionaryListener articleTagDictionaryListener(ArticleJdbcStore articles) {
        return event -> {
            if ("tag:tree:rename".equals(event.eventType())) articles.refreshTagDictionary(event);
        };
    }
}
