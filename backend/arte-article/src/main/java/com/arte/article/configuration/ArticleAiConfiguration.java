package com.arte.article.configuration;

import com.arte.ainew.api.context.ContextService;
import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.conversation.ConversationService;
import com.arte.ainew.api.entry.AiActionService;
import com.arte.ainew.api.entry.ChatService;
import com.arte.ainew.api.entry.ExecutionReceiptService;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.api.execution.ExecutionEventService;
import com.arte.ainew.config.NewAiProperties;
import com.arte.article.application.*;
import com.arte.article.infrastructure.ArticleAiStore;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.transport.ArticleAiController;
import com.arte.article.transport.ArticleKnowledgeController;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.platform.CurrentPrincipalResolver;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.CommandReceiptStore;
import com.arte.core.spi.platform.IdentityProvider;
import com.arte.core.spi.platform.PlatformIdGenerator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 文章 AI 相关配置
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 16:38 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"arte.article.ai-writing.enabled", "arte.article.ai-context.enabled", "arte.ai-new.enabled",
        "arte.ai-new-execution.enabled"}, havingValue = "true")
class ArticleAiConfiguration {

    @Bean
    ArticleAiStore articleAiStore(ArticlePersistenceContext persistence) {
        return new ArticleAiStore(persistence);
    }

    @Bean
    ArticleAiService articleAiService(ArticleAiStore store, ArticleJdbcStore articles, ArticleWritingService writing,
                                      @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                      WorkspaceWriteGuard guard, ArticlePersistenceContext persistence, ArticleAiExecutionContext contexts,
                                      ConversationService conversations, ChatService chat, AiActionService actions, BindingManager bindings,
                                      ExecutionReceiptService receipts, ExecutionControl execution, ExecutionEventService events,
                                      ContextService snapshots, NewAiProperties properties, ObjectProvider<ArticleCollectionService> collections,
                                      ObjectProvider<ArticleGovernanceService> governance) {
        return new ArticleAiService(store, articles, writing, authorization, guard, persistence.transactions(), contexts,
                conversations, chat, actions, bindings, receipts, execution, events, snapshots, properties, Clock.systemUTC(),
                collections.getIfAvailable(), governance.getIfAvailable());
    }

    @Bean
    ArticleAiAdoptionService articleAiAdoptionService(ArticleAiService ai, ArticleAiStore store, ArticleWritingService writing, ArticleJdbcStore articles,
                                                      ArticleDocumentCodec codec, ArticleAiContextAdapter sources,
                                                      @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                      WorkspaceWriteGuard guard, ArticlePersistenceContext persistence,
                                                      IdentityProvider identities, CommandReceiptStore receipts, PlatformIdGenerator ids) {
        var tx = persistence.transactions();
        var commands = new DefaultCommandExecutor(tx, new CurrentPrincipalResolver(identities), receipts, ids, Clock.systemUTC());
        return new ArticleAiAdoptionService(ai, store, writing, articles, codec, sources, authorization, guard, tx, commands, receipts);
    }

    @Bean
    ArticleAiController articleAiController(ArticleAiService service, ArticleAiAdoptionService adoption, ArticleActorResolver actors) {
        return new ArticleAiController(service, adoption, actors);
    }

    @Bean
    ArticleKnowledgeService articleKnowledgeService(ArticleJdbcStore articles, ArticleAiContextAdapter sources, ArticleWritingService writing,
                                                    ArticleDocumentCodec codec,
                                                    @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                    WorkspaceWriteGuard guard, ArticlePersistenceContext persistence,
                                                    IdentityProvider identities, CommandReceiptStore receipts, PlatformIdGenerator ids,
                                                    ObjectProvider<ArticleSearchService> search, ObjectProvider<ArticleCollectionService> collections) {
        var tx = persistence.transactions();
        var commands = new DefaultCommandExecutor(tx, new CurrentPrincipalResolver(identities), receipts, ids, Clock.systemUTC());
        return new ArticleKnowledgeService(articles, sources, writing, codec, authorization, guard, tx, commands, search, collections);
    }

    @Bean
    ArticleKnowledgeController articleKnowledgeController(ArticleKnowledgeService knowledge, ArticleActorResolver actors,
                                                          ArticlePersistenceContext persistence) {
        return new ArticleKnowledgeController(knowledge, actors, persistence.transactions());
    }
}
