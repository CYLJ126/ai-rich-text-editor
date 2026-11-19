package com.arte.article.configuration;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.application.ArticleOrganizationCommands;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleWritingSettingsCommands;
import com.arte.article.transport.ArticleGovernanceController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.workspace.WorkspaceMembershipStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配文章治理存储和 HTTP 入口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 17:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.governance", name = "enabled", havingValue = "true")
class ArticleGovernanceConfiguration {

    @Bean
    ArticleGovernanceStore articleGovernanceStore(ArticlePersistenceContext persistence) {
        return new ArticleGovernanceStore(persistence);
    }

    @Bean
    ArticleGovernanceService articleGovernanceService(ArticleGovernanceStore store, ArticleJdbcStore articles,
                                                      ArticleWritingService writing, ArticleDocumentCodec codec,
                                                      ArticleOrganizationCommands commands,
                                                      @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                      WorkspaceWriteGuard guard, ArticlePersistenceContext persistence,
                                                      IdentityProvider identities, WorkspaceMembershipStore members, ContainerGrantService grants) {
        return new ArticleGovernanceService(store, articles, writing, codec, commands, authorization, guard,
                persistence.transactions(), identities, members, grants);
    }

    @Bean
    ArticleGovernanceController articleGovernanceController(ArticleGovernanceService governance, ArticleActorResolver actors,
                                                            ArticlePersistenceContext persistence, ArticleWritingSettingsCommands settings) {
        return new ArticleGovernanceController(governance, actors, persistence.transactions(), settings);
    }
}
