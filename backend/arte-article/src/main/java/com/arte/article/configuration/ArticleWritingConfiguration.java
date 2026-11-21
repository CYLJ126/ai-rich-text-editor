package com.arte.article.configuration;

import com.arte.ainew.context.ExecutionContextFactory;
import com.arte.article.application.*;
import com.arte.article.infrastructure.*;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleCanvasController;
import com.arte.article.transport.ArticleWritingController;
import com.arte.article.transport.ArticleWritingErrors;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import java.time.Clock;

/**
 * 装配文章读写、正文校验和 HTTP 入口。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
@Import({ArticleWritingErrors.class, ArticleOrganizationConfiguration.class, ArticleAiConfiguration.class, ArticleCanvasAiConfiguration.class,
        ArticleWritingActions.class, ArticleTagConfiguration.class})
class ArticleWritingConfiguration {

    @Bean
    ArticleJdbcStore articleJdbcStore(ArticlePersistenceContext context, ObjectProvider<ArticleSearchStore> search, Environment environment) {
        ArticleJdbcStore store = new ArticleJdbcStore(context, search.getIfAvailable(), ArticleTagConfiguration.enabled(environment));
        if (!context.hostSchemaChecks()) store.verifySchema();
        return store;
    }

    @Bean
    ArticleResourceAccess articleResourceAccess(ArticleJdbcStore store, ArticlePersistenceContext context,
                                                ObjectProvider<ArticleOrganizationStore> organization,
                                                ObjectProvider<ArticleSharingStore> sharing,
                                                ObjectProvider<ArticleAttachmentStore> attachments) {
        return new ArticleResourceAccess(store, context.transactions(), organization.getIfAvailable(),
                sharing.getIfAvailable(), Clock.systemUTC(), attachments.getIfAvailable());
    }

    @Bean
    ArticleDocumentCodec articleDocumentCodec(ArticleContentLimits limits, ObjectProvider<ArticleAttachmentStore> attachments) {
        return new ArticleDocumentCodec(limits, attachments.getIfAvailable() != null);
    }

    @Bean
    ArticleCanvasController articleCanvasController(ArticleRevisionCommands revisions, ArticleWritingQueries queries,
                                                   Environment environment, ObjectProvider<ArticleAttachmentStore> attachments) {
        boolean canvas = environment.getProperty("arte.article.canvas.enabled", Boolean.class, false);
        boolean handwriting = canvas && environment.getProperty("arte.article.canvas.handwriting.enabled", Boolean.class, false);
        if (handwriting && attachments.getIfAvailable() == null) {
            throw new IllegalStateException("手绘白板需要 AC3 附件链，请安装 AC3 表并启用 arte.article.collaboration.enabled");
        }
        return new ArticleCanvasController(revisions, queries, canvas, handwriting);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.ai-context", name = "enabled", havingValue = "true")
    ArticleAiContextAdapter articleAiContextAdapter(ArticleJdbcStore store, ArticlePersistenceContext context,
                                                    @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                    WorkspaceWriteGuard guard, IdentityProvider identities,
                                                    ObjectProvider<ArticleAiContextAdapter.ReactiveSources> reactiveSources) {
        return new ArticleAiContextAdapter(store, authorization, guard, identities, context.transactions(), Clock.systemUTC())
                .reactiveSources(reactiveSources.getIfAvailable());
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
