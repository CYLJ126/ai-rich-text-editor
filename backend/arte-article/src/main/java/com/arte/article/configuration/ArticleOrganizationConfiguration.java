package com.arte.article.configuration;

import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleOrganizationController;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/**
 * 装配文章目录、集合、共享和治理服务。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.organization", name = "enabled", havingValue = "true")
@Import({ArticleCollaborationConfiguration.class, ArticleGovernanceConfiguration.class})
class ArticleOrganizationConfiguration {

    @Bean
    ArticleOrganizationController articleOrganizationController(ArticleWritingQueries queries, ArticleRevisionCommands revisions,
                                                                Environment environment) {
        return new ArticleOrganizationController(queries, revisions, ArticleTagConfiguration.enabled(environment));
    }
}
