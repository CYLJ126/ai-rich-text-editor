package com.arte.article.configuration;

import com.arte.ai.spi.gateway.LocalEmbeddingModel;
import com.arte.article.application.ArticleProjectionService;
import com.arte.article.application.ArticlePassageRetrieval;
import com.arte.article.application.ArticleSemanticProjection;
import com.arte.article.application.ArticleSemanticSearchService;
import com.arte.article.infrastructure.LocalArticleEmbedding;
import com.arte.article.spi.*;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.time.Clock;

/**
 * 装配文章检索服务及可选的索引投影。
 */
@Configuration(proxyBeanMethods = false)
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
        LocalArticleEmbedding localArticleEmbedding(ObjectProvider<LocalEmbeddingModel> models, ResourceLoader resources,
                                                    @Value("${arte.ai-local-embedding.model-uri:}") String weights,
                                                    @Value("${arte.ai-local-embedding.tokenizer-uri:}") String tokenizer) throws IOException {
            var model = models.getIfAvailable();
            return model == null ? null : new LocalArticleEmbedding(model, resources.getResource(weights), resources.getResource(tokenizer));
        }

        @Bean
        ArticleSemanticProjection articleSemanticProjection(ObjectProvider<LocalArticleEmbedding> embedding, ArticleSemanticIndex index,
                                                            ArticleSemanticProjection.ReactiveState reactiveState,
                                                            @Value("${arte.article.search.chat.contextual-bm25:false}") boolean contextualBm25) {
            return new ArticleSemanticProjection(embedding.getIfAvailable(), index, Clock.systemUTC(), reactiveState, contextualBm25);
        }

        @Bean
        ArticleSemanticSearchService articleSemanticSearchService(ArticleSemanticProjection projection, ArticleSemanticIndex index,
                                                                  ArticleSearchIndex titles,
                                                                  @Value("${arte.article.search.cursor-key:}") String cursorKey) {
            return new ArticleSemanticSearchService(projection, index, titles, cursorKey);
        }

        @Bean(destroyMethod = "dispose", defaultCandidate = false)
        Scheduler articlePassageScheduler() {
            return Schedulers.newBoundedElastic(4, 32, "article-passage");
        }

        @Bean
        ArticlePassageRetrieval articlePassageRetrieval(ArticleSemanticProjection projection, ArticleSemanticIndex index,
                                                        @Qualifier("articlePassageScheduler") Scheduler scheduler,
                                                        @Value("${arte.article.search.chat.multi-chapter:false}") boolean multiChapter,
                                                        @Value("${arte.article.search.chat.rerank:false}") boolean rerank) {
            return new ArticlePassageRetrieval(projection, index, scheduler, multiChapter, rerank);
        }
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
                                                    ArticleRevisionCommands commands, ObjectProvider<ArticleSemanticSearchService> semantic) {
        return new ArticleSearchController(projection, queries, commands, semantic.getIfAvailable() != null);
    }

    @Bean
    ArticlePublicSearchController articlePublicSearchController(ArticlePublicDeliveryQueries deliveries) {
        return new ArticlePublicSearchController(deliveries);
    }
}
