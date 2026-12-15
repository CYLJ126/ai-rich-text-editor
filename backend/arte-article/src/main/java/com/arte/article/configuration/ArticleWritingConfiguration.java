package com.arte.article.configuration;

import com.arte.ai.context.ExecutionContextFactory;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleAiExecutionContext;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleCanvasController;
import com.arte.article.transport.ArticleWritingController;
import com.arte.article.transport.ArticleWritingErrors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/**
 * 装配文章读写、正文校验和 HTTP 入口。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
@Import({ArticleWritingErrors.class, ArticleOrganizationConfiguration.class, ArticleAiConfiguration.class, ArticleCanvasAiConfiguration.class,
        ArticleWritingActions.class})
class ArticleWritingConfiguration {

    @Bean
    ArticleDocumentCodec articleDocumentCodec(ArticleContentLimits limits) {
        return new ArticleDocumentCodec(limits, true);
    }

    @Bean
    ArticleCanvasController articleCanvasController(ArticleRevisionCommands revisions, ArticleWritingQueries queries, Environment environment) {
        boolean canvas = environment.getProperty("arte.article.canvas.enabled", Boolean.class, false);
        return new ArticleCanvasController(revisions, queries, canvas, canvas);
    }

    @Bean
    @ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
    ArticleAiContextAdapter articleAiContextAdapter(ArticleAiContextAdapter.ReactiveSources sources,
                                                    ObjectProvider<ArticleAiContextAdapter.ChatPassages> passages) {
        return new ArticleAiContextAdapter(sources, passages.getIfAvailable());
    }

    @Bean
    @ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
    ArticleAiExecutionContext articleAiExecutionContext(ExecutionContextFactory factory) {
        return new ArticleAiExecutionContext(factory);
    }

    @Bean
    ArticleWritingController articleWritingController(ArticleRevisionCommands revisions, ArticleWritingQueries queries) {
        return new ArticleWritingController(revisions, queries);
    }
}
