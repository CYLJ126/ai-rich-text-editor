package com.arte.article.configuration;

import com.arte.article.application.*;
import com.arte.article.infrastructure.*;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.article.spi.ArticleReadSessionExchange;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.transport.ArticleCollaborationController;
import com.arte.article.transport.ArticlePublicController;
import com.arte.core.api.access.ResourceRegistrationService;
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
    ArticleAttachmentStore articleAttachmentStore(ArticlePersistenceContext context) {
        return new ArticleAttachmentStore(context);
    }

    @Bean
    ArticleDeliveryStore articleDeliveryStore(ArticlePersistenceContext context, ObjectProvider<ArticleSearchStore> search) {
        return new ArticleDeliveryStore(context, search.getIfAvailable());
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
    ArticleRemoteImages articleRemoteImages() {
        return new ArticleRemoteImages();
    }

    @Bean
    ArticleCollaborationController articleCollaborationController(ArticleRemoteImages remote,
                                                                    ArticleWritingQueries queries, ArticleRevisionCommands revisions) {
        return new ArticleCollaborationController(remote, queries, revisions);
    }

    @Bean
    ArticlePublicController articlePublicController(ArticlePublicDeliveryQueries deliveries, ArticleReadSessionExchange sessions) {
        return new ArticlePublicController(deliveries, sessions);
    }
}
