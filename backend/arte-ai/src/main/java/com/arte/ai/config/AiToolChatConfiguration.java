package com.arte.ai.config;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.tool.binding.ToolBindingService;
import com.arte.ai.application.tool.chat.ToolChatBudgetSelector;
import com.arte.ai.application.tool.chat.ToolChatQueryService;
import com.arte.ai.persistence.mybatis.MybatisToolChatRunStore;
import com.arte.ai.spi.persistence.ToolChatRunStore;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.ExecutionResultStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * S4-03 Run 持久化及只读查询；装配零 SQL，不建表、不启动 Run Worker。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 16:20 ✾
 */
@AutoConfiguration(after = AiAdmissionConfiguration.class, before = AiSearchQueryConfiguration.class)
@ConditionalOnProperty(prefix = "arte", name = {"ai.enabled", "ai-tool.enabled"}, havingValue = "true")
public class AiToolChatConfiguration {

    @Bean
    @ConditionalOnBean(ConversationService.class)
    ToolChatQueryService toolChatQueryService(ToolChatRunStore runs,
                                              ConversationService conversations,
                                              AdmissionAuthorization authorization,
                                              ExecutionLookupStore executions, ExecutionResultStore results) {
        return new ToolChatQueryService(runs, conversations, authorization, executions, results);
    }

    @Bean
    @ConditionalOnBean(ConversationService.class)
    ToolChatBudgetSelector toolChatBudgetSelector(ToolChatRunStore runs,
                                                  AdmissionAuthorization authorization, AiResourceEntitlementService entitlements,
                                                  PublishedAiCatalog published,
                                                  BudgetDefinitionProvider definitions,
                                                  BudgetService budgets,
                                                  ObjectProvider<ToolBindingService> bindings,
                                                  @Qualifier("aiClock") Clock clock, ObjectProvider<com.arte.ai.application.tool.billing.ToolBillingService> billing) {
        return new ToolChatBudgetSelector(runs, authorization, entitlements, published, definitions, budgets, bindings.getIfAvailable(), clock).paid(billing.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean(ToolChatRunStore.class)
    MybatisToolChatRunStore toolChatRunStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                             @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                             ObjectProvider<com.arte.ai.persistence.mybatis.MybatisExecutionPersistence.ChatCommandGate> chatCommands) {
        return new MybatisToolChatRunStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler).withChatCommandGate(chatCommands.getIfAvailable());
    }
}
