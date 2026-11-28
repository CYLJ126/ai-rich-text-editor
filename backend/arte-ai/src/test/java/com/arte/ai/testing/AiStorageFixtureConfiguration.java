package com.arte.ai.testing;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.control.BudgetAccountInitializer;
import com.arte.ai.application.execution.LocalDispatchNotifier;
import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.config.AiProperties;
import com.arte.ai.persistence.mybatis.*;
import com.arte.ai.pojo.tool.ToolExecutionPolicy;
import com.arte.ai.spi.auth.ToolAdmissionAccess;
import com.arte.ai.spi.auth.ToolExecutionAccess;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.persistence.*;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.time.Clock;

/** Registers JDBC fixtures for tests that exercise the original transaction assertions. */
@TestConfiguration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
@Import({AiStorageFixtureConfiguration.ToolExecution.class, AiStorageFixtureConfiguration.ToolChat.class})
public class AiStorageFixtureConfiguration {

    @Bean("aiExecutionPersistence")
    @ConditionalOnMissingBean(GenerationAdmissionStore.class)
    MybatisExecutionPersistence executionPersistence(AiProperties properties, ListableBeanFactory beans,
                                                     ExecutionRecordCodec codec, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                     LocalExecutionEventNotifier notifier, LocalDispatchNotifier dispatchNotifier, AiExecutionProperties executionProperties,
                                                     ObjectProvider<MybatisExecutionPersistence.ChatCommandGate> chatCommands) {
        return new MybatisExecutionPersistence(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler,
                notifier::wakePublisher, dispatchNotifier::committed, executionProperties.scheduling(), true)
                .withChatCommandGate(chatCommands.getIfAvailable());
    }

    @Bean("aiPayloadPersistence")
    @ConditionalOnMissingBean(GenerationAdmissionStore.class)
    MybatisPayloadPersistence payloadPersistence(AiProperties properties,
                                                 ListableBeanFactory beans,
                                                 ExecutionRecordCodec codec,
                                                 @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        return new MybatisPayloadPersistence(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler);
    }

    @Bean("aiToolCatalogStore")
    @ConditionalOnBean(DataSource.class)
    @ConditionalOnMissingBean(ToolCatalogStore.class)
    MybatisToolCatalogStore toolCatalogStore(AiProperties properties, ListableBeanFactory beans,
                                             ExecutionRecordCodec codec, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                             @Qualifier("aiClock") Clock clock) {
        return new MybatisToolCatalogStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, clock);
    }

    @Bean("aiToolReleaseStore")
    @ConditionalOnBean(DataSource.class)
    @ConditionalOnMissingBean(ToolReleaseStore.class)
    MybatisToolReleaseStore toolReleaseStore(AiProperties properties, ListableBeanFactory beans,
                                             ExecutionRecordCodec codec, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                             @Qualifier("aiClock") Clock clock) {
        return new MybatisToolReleaseStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, clock);
    }

    @Bean("aiToolDiscoveryManagementStore")
    @ConditionalOnBean(DataSource.class)
    @ConditionalOnMissingBean(ToolDiscoveryManagementStore.class)
    MybatisToolDiscoveryManagementStore toolDiscoveryManagementStore(AiProperties properties, ListableBeanFactory beans,
                                                                     ExecutionRecordCodec codec, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                                     @Qualifier("aiClock") Clock clock, MybatisToolCatalogStore catalog) {
        return new MybatisToolDiscoveryManagementStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, clock, catalog);
    }

    @Bean("aiToolBindingStore")
    @ConditionalOnBean(DataSource.class)
    @ConditionalOnMissingBean(ToolBindingStore.class)
    MybatisToolBindingStore toolBindingStore(AiProperties properties, ListableBeanFactory beans,
                                             ExecutionRecordCodec codec, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                             @Qualifier("aiClock") Clock clock, MybatisToolCatalogStore catalog, MybatisToolReleaseStore releases) {
        var limits = properties.limits();
        var policy = new ToolExecutionPolicy(limits.maximumTimeout(), 10, java.time.Duration.ZERO, limits.maxInputBytes(),
                limits.maxOutputBytes(), ToolExecutionPolicy.ApprovalMode.NONE);
        return new MybatisToolBindingStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, clock, policy, catalog, releases);
    }

    @Bean("aiBudgetInitializer")
    @ConditionalOnMissingBean(GenerationAdmissionStore.class)
    BudgetAccountInitializer budgetInitializer(BudgetDefinitionProvider definitions, AdmissionAuthorization authorization, MybatisExecutionPersistence store) {
        return new BudgetAccountInitializer(definitions, authorization, store, store);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "arte", name = {"ai.enabled", "ai-tool.enabled", "ai-execution.enabled"}, havingValue = "true")
    @ConditionalOnBean({ToolAdmissionAccess.class, ToolExecutionAccess.class})
    static class ToolExecution {
        @Bean("aiToolOutcomeStore")
        @ConditionalOnMissingBean(ToolOutcomeRecoveryStore.class)
        @ConditionalOnProperty(prefix = "arte.ai-tool-outcome", name = "enabled", havingValue = "true")
        MybatisToolOutcomeStore toolOutcomeStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                                 MybatisExecutionPersistence executions, com.arte.ai.application.tool.outcome.ToolOutcomeQueryRegistry registry,
                                                 AiExecutionProperties execution, @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
            var scheduling = execution.scheduling();
            var store = new MybatisToolOutcomeStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, executions, registry, scheduling, scheduler);
            executions.configureToolOutcomeRecorder(store::recordUnknownInCurrentTransaction);
            return store;
        }

        @Bean("aiToolAdmissionStore")
        @ConditionalOnMissingBean(ReactiveToolAdmissionStore.class)
        MybatisToolAdmissionStore toolAdmissionStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                                     @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                     @Qualifier("aiClock") Clock clock, MybatisExecutionPersistence executions,
                                                     MybatisToolBindingStore bindings, MybatisToolCatalogStore catalog) {
            return new MybatisToolAdmissionStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, executions, bindings, catalog, clock);
        }

        @Bean("aiToolApprovalStore")
        @ConditionalOnMissingBean(ToolApprovalDecisionStore.class)
        MybatisToolApprovalStore toolApprovalStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                                   @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                   MybatisExecutionPersistence executions, MybatisToolBindingStore bindings) {
            return new MybatisToolApprovalStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, executions, bindings);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "arte", name = {"ai.enabled", "ai-tool.enabled"}, havingValue = "true")
    public static class ToolChat {
        @Bean
        @ConditionalOnMissingBean(ToolChatRunStore.class)
        MybatisToolChatRunStore toolChatRunStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                                 @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                 ObjectProvider<com.arte.ai.persistence.mybatis.MybatisExecutionPersistence.ChatCommandGate> chatCommands) {
            return new MybatisToolChatRunStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler).withChatCommandGate(chatCommands.getIfAvailable());
        }
    }
}
