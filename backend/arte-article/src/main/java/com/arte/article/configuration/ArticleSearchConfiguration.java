package com.arte.article.configuration;

import com.arte.ainew.spi.gateway.LocalEmbeddingModel;
import com.arte.article.application.ArticleProjectionService;
import com.arte.article.application.ArticleSemanticProjection;
import com.arte.article.application.ArticleAiRetrievalProvider;
import com.arte.article.infrastructure.LocalArticleEmbedding;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticlePublicSearchController;
import com.arte.article.transport.ArticleSearchController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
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
@Import({ArticleSearchConfiguration.Semantic.class, ArticleSearchIndexConfiguration.class})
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
        @ConditionalOnProperty(prefix = "arte.article.search.semantic", name = "enabled", havingValue = "true")
        LocalArticleEmbedding localArticleEmbedding(LocalEmbeddingModel model, ResourceLoader resources,
                                                    @Value("${arte.ai-new-local-embedding.model-uri:}") String weights,
                                                    @Value("${arte.ai-new-local-embedding.tokenizer-uri:}") String tokenizer) throws IOException {
            return new LocalArticleEmbedding(model, resources.getResource(weights), resources.getResource(tokenizer));
        }

        @Bean
        ArticleSemanticProjection articleSemanticProjection(ObjectProvider<LocalArticleEmbedding> embedding, ArticleSemanticIndex index,
                                                            ArticleSemanticProjection.ReactiveState reactiveState) {
            return new ArticleSemanticProjection(embedding.getIfAvailable(), index, Clock.systemUTC(), reactiveState);
        }
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.ai-context", name = "enabled", havingValue = "true")
    ArticleAiRetrievalProvider articleAiRetrievalProvider(ArticleWritingQueries queries) {
        return new ArticleAiRetrievalProvider(queries::retrieveAiSources);
    }

    @Bean
    @ConditionalOnMissingBean(ArticleProjectionService.class)
    ArticleProjectionService articleProjectionService(ObjectProvider<ArticleSearchIndex> index,
                                                      ObjectProvider<ArticleSemanticProjection> semantic,
                                                      ObjectProvider<ArticleProjectionService.ReactiveWork> reactiveWork) {
        var current = index.getIfAvailable();
        return new ArticleProjectionService(current, semantic.getIfAvailable(), current == null ? null : reactiveWork.getObject());
    }

    @Bean
    ArticleSearchController articleSearchController(ArticleProjectionService projection, ArticleWritingQueries queries,
                                                     ArticleRevisionCommands commands, ObjectProvider<ArticleSemanticProjection> semantic) {
        return new ArticleSearchController(projection, queries, commands, semantic.getIfAvailable() != null);
    }

    @Bean
    ArticlePublicSearchController articlePublicSearchController(ArticlePublicDeliveryQueries deliveries) {
        return new ArticlePublicSearchController(deliveries);
    }
}
