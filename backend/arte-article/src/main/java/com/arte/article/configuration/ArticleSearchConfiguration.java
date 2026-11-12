package com.arte.article.configuration;

import com.arte.article.application.*;
import com.arte.article.infrastructure.*;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.transport.ArticlePublicSearchController;
import com.arte.article.transport.ArticleSearchController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.workspace.ClosureWorkStore;
import com.arte.core.spi.workspace.WorkspaceStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 装配文章检索服务及可选的索引投影。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.search", name = "enabled", havingValue = "true")
class ArticleSearchConfiguration {

    @Bean
    ArticleSearchStore articleSearchStore(ArticlePersistenceContext context) {
        ArticleSearchStore store = new ArticleSearchStore(context);
        store.verifySchema();
        return store;
    }

    @Bean
    ArticleSearchService articleSearchService(ArticleJdbcStore articles, ArticleDeliveryStore rows, ArticleDeliveryService deliveries,
                                              ArticleSearchStore search, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                              ArticlePersistenceContext context, ObjectProvider<ArticleSearchIndex> index,
                                              @Value("${arte.article.search.cursor-key:}") String cursorKey) {
        return new ArticleSearchService(articles, rows, deliveries, search, authorization, context.transactions(),
                index.getIfAvailable(), cursorKey);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.ai-context", name = "enabled", havingValue = "true")
    ArticleAiRetrievalProvider articleAiRetrievalProvider(ArticleSearchService search, ArticleAiContextAdapter adapter) {
        return new ArticleAiRetrievalProvider(search, adapter);
    }

    @Bean
    ArticleProjectionService articleProjectionService(ArticleSearchStore search, ArticleJdbcStore articles, ArticleDeliveryStore rows,
                                                      ArticleOrganizationCommands commands, ArticlePersistenceContext context,
                                                      WorkspaceStore spaces, ObjectProvider<ArticleSearchIndex> index) {
        return new ArticleProjectionService(search, articles, rows, commands, context.transactions(), spaces, index.getIfAvailable());
    }

    @Bean
    ArticleWorkspaceClosureInspector articleWorkspaceClosureInspector(ArticlePersistenceContext context) {
        return new ArticleWorkspaceClosureInspector(context);
    }

    @Bean
    ArticleWorkspaceClosureInspector.Cleanup articleClosureCleanup(ArticlePersistenceContext context, WorkspaceStore spaces,
                                                                   ObjectProvider<ClosureWorkStore> closures) {
        return new ArticleWorkspaceClosureInspector.Cleanup(context, spaces, closures.getIfAvailable());
    }

    @Bean
    ArticleSearchController articleSearchController(ArticleSearchService search, ArticleProjectionService projection,
                                                    ArticleActorResolver actors, ArticlePersistenceContext context) {
        return new ArticleSearchController(search, projection, actors, context.transactions());
    }

    @Bean
    ArticlePublicSearchController articlePublicSearchController(ArticleSearchService search) {
        return new ArticlePublicSearchController(search);
    }
}
