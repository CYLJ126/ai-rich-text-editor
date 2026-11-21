package com.arte.article.configuration;

import com.arte.ainew.context.ExecutionContextFactory;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleAiExecutionContext;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleCanvasController;
import com.arte.article.transport.ArticleWritingController;
import com.arte.article.transport.ArticleWritingErrors;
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
    ArticleDocumentCodec articleDocumentCodec(ArticleContentLimits limits, Environment environment) {
        return new ArticleDocumentCodec(limits, attachmentsEnabled(environment));
    }

    @Bean
    ArticleCanvasController articleCanvasController(ArticleRevisionCommands revisions, ArticleWritingQueries queries, Environment environment) {
        boolean canvas = environment.getProperty("arte.article.canvas.enabled", Boolean.class, false);
        boolean handwriting = canvas && environment.getProperty("arte.article.canvas.handwriting.enabled", Boolean.class, false);
        if (handwriting && !attachmentsEnabled(environment)) {
            throw new IllegalStateException("手绘白板需要 AC3 附件链，请安装 AC3 表并启用 arte.article.collaboration.enabled");
        }
        return new ArticleCanvasController(revisions, queries, canvas, handwriting);
    }

    private static boolean attachmentsEnabled(Environment environment) {
        return environment.getProperty("arte.article.organization.enabled", Boolean.class, false)
                && environment.getProperty("arte.article.collaboration.enabled", Boolean.class, false);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.ai-context", name = "enabled", havingValue = "true")
    ArticleAiContextAdapter articleAiContextAdapter(ArticleAiContextAdapter.ReactiveSources sources) {
        return new ArticleAiContextAdapter(sources);
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.article.ai-context.enabled", "arte.ai-new.enabled"}, havingValue = "true")
    ArticleAiExecutionContext articleAiExecutionContext(ExecutionContextFactory factory) {
        return new ArticleAiExecutionContext(factory);
    }

    @Bean
    ArticleWritingController articleWritingController(ArticleRevisionCommands revisions, ArticleWritingQueries queries) {
        return new ArticleWritingController(revisions, queries);
    }
}
