package com.arte.article.configuration;

import com.arte.article.application.*;
import com.arte.article.infrastructure.*;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.article.spi.ArticleReadSessionExchange;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.transport.ArticleCollaborationController;
import com.arte.article.transport.ArticlePublicController;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.spi.access.ContainerGrantService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.workspace.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * 装配批注、附件、文件交付和文章分享服务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.collaboration", name = "enabled", havingValue = "true")
@Import(ArticleSearchConfiguration.class)
class ArticleCollaborationConfiguration {

    @Bean
    ArticleCollaborationStore articleCollaborationStore(ArticlePersistenceContext context, ObjectProvider<ArticleSearchStore> search) {
        ArticleCollaborationStore store = new ArticleCollaborationStore(context, search.getIfAvailable());
        store.verifySchema();
        return store;
    }

    @Bean
    ArticleAttachmentStore articleAttachmentStore(ArticlePersistenceContext context) {
        return new ArticleAttachmentStore(context);
    }

    @Bean
    ArticleDeliveryStore articleDeliveryStore(ArticlePersistenceContext context, ObjectProvider<ArticleSearchStore> search) {
        return new ArticleDeliveryStore(context, search.getIfAvailable());
    }

    @Bean
    ArticleExportStore articleExportStore(ArticlePersistenceContext context) {
        return new ArticleExportStore(context);
    }

    @Bean(destroyMethod = "close")
    ArticleAttachmentService articleAttachmentService(ArticleAttachmentStore attachments, ArticleJdbcStore articles,
                                                      ArticleOrganizationCommands commands, ArticleResourceAccess descriptors,
                                                      ResourceRegistrationService registration, ArticlePersistenceContext context,
                                                      ObjectProvider<ArticlePrivateObjectStore> objects) {
        return new ArticleAttachmentService(attachments, articles, commands, descriptors, registration,
                context.transactions(), objects.getIfAvailable());
    }

    @Bean
    ArticleDeliveryService articleDeliveryService(ArticleDeliveryStore store, ArticleJdbcStore articles,
                                                  ArticleOrganizationStore organization, ArticleAttachmentService attachments,
                                                  ArticleOrganizationCommands commands, ArticlePersistenceContext context,
                                                  WorkspaceStore workspaces, TenantStore tenants, WorkspaceWriteGuard guard,
                                                  ContainerGrantService grants, IdentityProvider identities,
                                                  ObjectProvider<ArticleGovernanceService> governance) {
        return new ArticleDeliveryService(store, articles, organization, attachments, commands, context.transactions(),
                workspaces, tenants, guard, grants, identities, governance.getIfAvailable());
    }

    @Bean
    ArticleCollaborationService articleCollaborationService(ArticleCollaborationStore store, ArticleJdbcStore articles,
                                                            ArticleOrganizationStore organization, ArticleDeliveryStore deliveries,
                                                            ArticleOrganizationCommands commands, ContainerGrantService grants,
                                                            ArticlePersistenceContext context, ObjectProvider<ArticleGovernanceService> governance) {
        return new ArticleCollaborationService(store, articles, organization, deliveries, commands, grants, context.transactions(),
                governance.getIfAvailable());
    }

    @Bean
    ArticleFileExchangeService articleFileExchangeService(ArticleExportStore store, ArticleJdbcStore articles,
                                                          ArticleWritingService writing, ArticleAttachmentService attachments,
                                                          ArticleDocumentCodec codec, ArticleOrganizationCommands commands,
                                                          ArticlePersistenceContext context, WorkspaceWriteGuard guard,
                                                          IdentityProvider identities, ObjectProvider<ArticleOrganizationService> organization,
                                                          ArticleDeliveryService deliveries, TenantStore tenants, WorkspaceStore workspaces,
                                                          TenantMembershipStore tenantMembers, WorkspaceMembershipStore workspaceMembers,
                                                          PreferenceStore preferences) {
        var locks = new WorkspaceGovernanceLocks(context.transactions(), tenants, workspaces, tenantMembers, workspaceMembers, preferences);
        return new ArticleFileExchangeService(store, articles, writing, attachments, codec, commands, context.transactions(), guard,
                identities, organization.getIfAvailable(), deliveries, locks);
    }

    @Bean
    ArticleRemoteImages articleRemoteImages() {
        return new ArticleRemoteImages();
    }

    @Bean
    ArticleRemoteImageService articleRemoteImageService(ArticleRemoteImages download, ArticleDeliveryService delivery,
                                                        ArticleAttachmentService attachments, ArticleOrganizationCommands commands,
                                                        PolicyStore policies) {
        return new ArticleRemoteImageService(download, delivery, attachments, commands, policies);
    }

    @Bean
    ArticleCollaborationController articleCollaborationController(ArticleCollaborationService collaboration,
                                                                  ArticleAttachmentService attachments, ArticleDeliveryService delivery,
                                                                  ArticleFileExchangeService files, ArticleRemoteImageService remote,
                                                                  ArticleActorResolver actors,
                                                                  ArticlePersistenceContext context, ArticleWritingQueries queries,
                                                                  ArticleRevisionCommands revisions) {
        return new ArticleCollaborationController(collaboration, attachments, delivery, files, remote, actors, context.transactions(), queries, revisions);
    }

    @Bean
    ArticlePublicController articlePublicController(ArticleDeliveryService deliveries, ArticleReadSessionExchange sessions) {
        return new ArticlePublicController(deliveries, sessions);
    }
}
