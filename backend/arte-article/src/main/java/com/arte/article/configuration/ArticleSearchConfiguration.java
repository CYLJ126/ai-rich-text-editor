package com.arte.article.configuration;

import com.arte.ainew.spi.gateway.LocalEmbeddingModel;
import com.arte.article.application.*;
import com.arte.article.infrastructure.*;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticlePublicSearchController;
import com.arte.article.transport.ArticleSearchController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.workspace.WorkspaceStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ResourceLoader;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.io.IOException;
import java.time.Clock;

/**
 * 装配文章检索服务及可选的索引投影。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.search", name = "enabled", havingValue = "true")
@Import({ArticleSearchConfiguration.Semantic.class, ArticleSearchIndexConfiguration.class, com.arte.article.transport.ArticleKnowledgeMcpTools.class})
class ArticleSearchConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "arte.article.search", name = "elasticsearch.enabled", havingValue = "true")
    static class Semantic {
        @Bean(defaultCandidate = false)
        ThreadPoolTaskScheduler articleSemanticScheduler() {
            ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
            scheduler.setThreadNamePrefix("article-semantic-");
            return scheduler;
        }

        @Bean
        ArticleSemanticStore articleSemanticStore(ArticlePersistenceContext context,
                                                    ObjectProvider<ArticleSemanticProjection.ReactiveState> reactiveState) {
            return new ArticleSemanticStore(context, reactiveState.getIfAvailable() == null);
        }

        @Bean
        @ConditionalOnProperty(prefix = "arte.article.search.semantic", name = "enabled", havingValue = "true")
        LocalArticleEmbedding localArticleEmbedding(LocalEmbeddingModel model, ResourceLoader resources,
                                                    @Value("${arte.ai-new-local-embedding.model-uri:}") String weights,
                                                    @Value("${arte.ai-new-local-embedding.tokenizer-uri:}") String tokenizer) throws IOException {
            return new LocalArticleEmbedding(model, resources.getResource(weights), resources.getResource(tokenizer));
        }

        @Bean
        ArticleSemanticProjection articleSemanticProjection(ObjectProvider<LocalArticleEmbedding> embedding, ArticleSemanticIndex index,
                ArticleSemanticStore store, ArticleJdbcStore articles, WorkspaceStore spaces, ArticlePersistenceContext context,
                ObjectProvider<ArticleSemanticProjection.ReactiveState> reactiveState) {
            return new ArticleSemanticProjection(embedding.getIfAvailable(), index, store, articles, spaces, context.transactions(), Clock.systemUTC(),
                    reactiveState.getIfAvailable());
        }

        @Bean
        ArticleSemanticSearchService articleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index,
                                                                  ArticleSemanticStore store, ArticleJdbcStore articles, ArticleSearchIndex titles, ArticleSearchStore search,
                                                                  ArticlePersistenceContext context,
                @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                @Value("${arte.article.search.cursor-key:}") String cursorKey) {
            return new ArticleSemanticSearchService(projection, index, store, articles, authorization, context.transactions(),
                    cursorKey, titles, search);
        }
    }

    @Bean
    ArticleSearchStore articleSearchStore(ArticlePersistenceContext context, ObjectProvider<ArticleSemanticStore> semantic,
                                          ObjectProvider<ArticleWritingQueries> queries) {
        ArticleSearchStore store = new ArticleSearchStore(context, semantic.getIfAvailable());
        if (queries.getIfAvailable() == null) store.verifySchema();
        return store;
    }

    @Bean
    ArticleSearchService articleSearchService(ArticleJdbcStore articles, ArticleDeliveryStore rows, ArticleDeliveryService deliveries,
                                              ArticleSearchStore search, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                              ArticlePersistenceContext context, ObjectProvider<ArticleSearchIndex> index,
                                              ObjectProvider<ArticleSemanticSearchService> semantic,
                                              @Value("${arte.article.search.cursor-key:}") String cursorKey) {
        return new ArticleSearchService(articles, rows, deliveries, search, authorization, context.transactions(),
                index.getIfAvailable(), cursorKey, semantic.getIfAvailable());
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.ai-context", name = "enabled", havingValue = "true")
    ArticleAiRetrievalProvider articleAiRetrievalProvider(ArticleWritingQueries queries) {
        return new ArticleAiRetrievalProvider(queries::retrieveAiSources);
    }

    @Bean
    ArticleProjectionService articleProjectionService(ArticleSearchStore search, ArticleJdbcStore articles, ArticleDeliveryStore rows,
                                                      ArticleOrganizationCommands commands, ArticlePersistenceContext context,
                                                      WorkspaceStore spaces, ObjectProvider<ArticleSearchIndex> index,
                                                      ObjectProvider<ArticleSemanticProjection> semantic,
                                                      ObjectProvider<ArticleProjectionService.ReactiveWork> reactiveWork) {
        return new ArticleProjectionService(search, articles, rows, commands, context.transactions(), spaces, index.getIfAvailable(),
                semantic.getIfAvailable(), reactiveWork.getIfAvailable());
    }

    @Bean
    ArticleSearchController articleSearchController(ArticleSearchService search, ArticleProjectionService projection,
                                                    ArticleActorResolver actors, ArticleWritingQueries queries, ArticleRevisionCommands commands) {
        return new ArticleSearchController(search, projection, actors, queries, commands);
    }

    @Bean
    ArticlePublicSearchController articlePublicSearchController(ArticleSearchService search, ArticlePublicDeliveryQueries deliveries) {
        return new ArticlePublicSearchController(search, deliveries);
    }
}
