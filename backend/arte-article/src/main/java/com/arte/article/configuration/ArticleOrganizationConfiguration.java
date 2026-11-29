package com.arte.article.configuration;

import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleOrganizationController;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * 装配文章目录、集合、共享和治理服务。
 */
@Configuration(proxyBeanMethods = false)
@Import({ArticleCollaborationConfiguration.class, ArticleGovernanceConfiguration.class})
class ArticleOrganizationConfiguration {

    @Bean
    ArticleOrganizationController articleOrganizationController(ArticleWritingQueries queries, ArticleRevisionCommands revisions) {
        return new ArticleOrganizationController(queries, revisions, true);
    }
}
