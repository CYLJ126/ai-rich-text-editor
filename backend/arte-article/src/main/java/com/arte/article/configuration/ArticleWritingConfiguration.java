package com.arte.article.configuration;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleResourceAccess;
import com.arte.article.application.ArticleSharingService;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleOrganizationStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.infrastructure.ArticleSharingStore;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleActorResolver;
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

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
@Import({ArticleWritingErrors.class, ArticleOrganizationConfiguration.class})
class ArticleWritingConfiguration {

    @Bean
    ArticleJdbcStore articleJdbcStore(ArticlePersistenceContext context) {
        var store = new ArticleJdbcStore(context);
        store.verifySchema();
        return store;
    }

    @Bean
    ArticleResourceAccess articleResourceAccess(ArticleJdbcStore store, ArticlePersistenceContext context,
                                                ObjectProvider<ArticleOrganizationStore> organization,
                                                ObjectProvider<ArticleSharingStore> sharing) {
        return new ArticleResourceAccess(store, context.transactions(), organization.getIfAvailable(),
                sharing.getIfAvailable(), Clock.systemUTC());
    }

    @Bean
    ArticleDocumentCodec articleDocumentCodec(ArticleContentLimits limits) {
        return new ArticleDocumentCodec(limits);
    }

    @Bean
    ArticleWritingService articleWritingService(ArticleJdbcStore store, ArticleDocumentCodec codec,
                                                ArticleResourceAccess resources,
                                                @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                WorkspaceWriteGuard guard, ResourceRegistrationService registration,
                                                ArticlePersistenceContext context, IdentityProvider identities,
                                                CommandReceiptStore receipts, PublicOutboxStore outbox, AuditSink audit,
                                                PlatformIdGenerator ids, ObjectProvider<ArticleSharingService> sharing) {
        return new ArticleWritingService(store, codec, resources, authorization, guard,
                registration, context.transactions(), identities, receipts, outbox, audit, ids, Clock.systemUTC(), sharing.getIfAvailable());
    }

    @Bean
    ArticleWritingController articleWritingController(ArticleWritingService service, ArticleActorResolver actors,
                                                      ArticlePersistenceContext context) {
        return new ArticleWritingController(service, actors, context.transactions());
    }
}
