package com.arte.article.configuration;

import com.arte.ainew.context.ExecutionContextFactory;
import com.arte.article.application.*;
import com.arte.article.infrastructure.*;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleCanvasController;
import com.arte.article.transport.ArticleWritingController;
import com.arte.article.transport.ArticleWritingErrors;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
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
        store.verifySchema();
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
    ArticleWritingService articleWritingService(ArticleJdbcStore store, ArticleDocumentCodec codec,
                                                ArticleResourceAccess resources,
                                                @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                WorkspaceWriteGuard guard, ResourceRegistrationService registration,
                                                ArticlePersistenceContext context, IdentityProvider identities,
                                                CommandReceiptStore receipts, JdbcOutboxStore outbox, AuditSink audit,
                                                PlatformIdGenerator ids, ObjectProvider<ArticleSharingService> sharing,
                                                ObjectProvider<ArticleAttachmentService> attachments,
                                                ObjectProvider<ArticleDeliveryStore> deliveries, ArticleCanvasStore canvases) {
        return new ArticleWritingService(store, codec, resources, authorization, guard,
                registration, context.transactions(), identities, receipts, outbox, audit, ids, Clock.systemUTC(),
                sharing.getIfAvailable(), attachments.getIfAvailable(), deliveries.getIfAvailable(), canvases);
    }

    @Bean
    ArticleCanvasStore articleCanvasStore(ArticlePersistenceContext context, Environment environment) {
        var store = new ArticleCanvasStore(context);
        if (environment.getProperty("arte.article.canvas.enabled", Boolean.class, false)) store.verifySchema();
        return store;
    }

    @Bean
    ArticleCanvasService articleCanvasService(ArticleCanvasStore store, ArticleJdbcStore articles, ArticleWritingService writing,
                                              ArticleDocumentCodec codec, ObjectProvider<ArticleOrganizationCommands> organization,
                                              ArticlePersistenceContext context, CommandReceiptStore receipts, Environment environment,
                                              @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                              WorkspaceWriteGuard guard, IdentityProvider identities,
                                              JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids,
                                              ObjectProvider<ArticleAttachmentService> attachments) {
        var commands = organization.getIfAvailable(() -> new ArticleOrganizationCommands(authorization, guard, context.transactions(),
                identities, receipts, outbox, audit, ids, Clock.systemUTC()));
        if (environment.getProperty("arte.article.canvas.enabled", Boolean.class, false)
                && environment.getProperty("arte.article.canvas.handwriting.enabled", Boolean.class, false) && attachments.getIfAvailable() == null) {
            throw new IllegalStateException("手绘白板需要 AC3 附件链，请安装 AC3 表并启用 arte.article.collaboration.enabled");
        }
        return new ArticleCanvasService(store, articles, writing, codec, commands, context.transactions(),
                environment.getProperty("arte.article.canvas.enabled", Boolean.class, false),
                environment.getProperty("arte.article.canvas.handwriting.enabled", Boolean.class, false), attachments.getIfAvailable());
    }

    @Bean
    ArticleCanvasController articleCanvasController(ArticleCanvasService service, ArticleActorResolver actors, ArticleRevisionCommands revisions,
                                                    ArticleWritingQueries queries) {
        return new ArticleCanvasController(service, actors, revisions, queries);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.article.ai-context", name = "enabled", havingValue = "true")
    ArticleAiContextAdapter articleAiContextAdapter(ArticleJdbcStore store, ArticlePersistenceContext context,
                                                    @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                    WorkspaceWriteGuard guard, IdentityProvider identities, ObjectProvider<ArticleCanvasAiStore> canvasMaterials,
                                                    ObjectProvider<ArticleAiContextAdapter.DispatchSources> dispatchSources) {
        return new ArticleAiContextAdapter(store, authorization, guard, identities, context.transactions(), Clock.systemUTC())
                .canvasMaterials(canvasMaterials::getIfAvailable).dispatchSources(dispatchSources.getIfAvailable());
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.article.ai-context.enabled", "arte.ai-new.enabled"}, havingValue = "true")
    ArticleAiExecutionContext articleAiExecutionContext(ExecutionContextFactory factory) {
        return new ArticleAiExecutionContext(factory);
    }

    @Bean
    ArticleWritingController articleWritingController(ArticleWritingService service, ArticleActorResolver actors,
                                                      ArticleRevisionCommands revisions, ObjectProvider<ArticleWritingQueries> queries) {
        return new ArticleWritingController(service, actors, revisions, queries.getIfAvailable());
    }
}
