package com.arte.article.configuration;

import com.arte.article.application.*;
import com.arte.article.infrastructure.*;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleOrganizationController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceAccessService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.WorkspaceMembershipStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.time.Clock;

/**
 * 装配文章目录、集合、共享和治理服务。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.organization", name = "enabled", havingValue = "true")
@Import({ArticleCollaborationConfiguration.class, ArticleGovernanceConfiguration.class})
class ArticleOrganizationConfiguration {

    @Bean
    ArticleOrganizationStore articleOrganizationStore(ArticlePersistenceContext context) {
        ArticleOrganizationStore store = new ArticleOrganizationStore(context);
        store.verifySchema();
        return store;
    }

    @Bean
    ArticleSharingStore articleSharingStore(ArticlePersistenceContext context) {
        return new ArticleSharingStore(context);
    }

    @Bean
    ArticleOrganizationCommands articleOrganizationCommands(
            @Qualifier("platformAuthorizationService") AuthorizationService authorization, WorkspaceWriteGuard guard,
            ArticlePersistenceContext context, IdentityProvider identities, CommandReceiptStore receipts,
            JdbcOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids) {
        return new ArticleOrganizationCommands(authorization, guard, context.transactions(), identities,
                receipts, outbox, audit, ids, Clock.systemUTC());
    }

    @Bean
    ArticleSharingService articleSharingService(ArticleOrganizationStore organization, ArticleSharingStore store,
                                                ArticleJdbcStore articles,
                                                @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                ContainerGrantService grants, IdentityProvider identities,
                                                ArticleOrganizationCommands commands, ArticlePersistenceContext context) {
        return new ArticleSharingService(organization, store, articles, authorization, grants, identities, commands, context.transactions());
    }

    @Bean
    ArticleCollectionService articleCollectionService(ArticleOrganizationStore store,
                                                      @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                      ResourceRegistrationService registration, ArticleResourceAccess descriptors,
                                                      ArticleOrganizationCommands commands, ArticlePersistenceContext context,
                                                      ArticleSharingService sharing) {
        return new ArticleCollectionService(store, authorization, registration, descriptors, commands, context.transactions(), sharing);
    }

    @Bean
    ArticleOrganizationService articleOrganizationService(ArticleOrganizationStore store, ArticleJdbcStore articles,
                                                          ArticleResourceAccess descriptors,
                                                          @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                          ResourceRegistrationService registration, ResourceAccessService acl,
                                                          ContainerGrantService grants, WorkspaceMembershipStore members, ArticleSharingService sharing,
                                                          ArticleOrganizationCommands commands, ArticlePersistenceContext context,
                                                          ArticleDocumentCodec codec, JdbcOutboxStore outbox,
                                                          ObjectProvider<ArticleAttachmentService> attachments,
                                                          ObjectProvider<ArticleDeliveryStore> deliveries,
                                                          ObjectProvider<ArticleGovernanceStore> governance) {
        return new ArticleOrganizationService(store, articles, descriptors, authorization, registration, acl, grants, members,
                sharing, commands, context.transactions(), codec, outbox,
                attachments.getIfAvailable(), deliveries.getIfAvailable(), governance.getIfAvailable());
    }

    @Bean
    ArticleOrganizationController articleOrganizationController(ArticleOrganizationService organization,
                                                                ArticleCollectionService collections, ArticleSharingService sharing,
                                                                ArticleWritingService writing, ResourceAccessService acl,
                                                                ArticleActorResolver actors, ArticlePersistenceContext context,
                                                                ArticleWritingQueries queries, ArticleRevisionCommands revisions) {
        return new ArticleOrganizationController(organization, collections, sharing, writing, acl, actors, context.transactions(), queries, revisions);
    }
}
