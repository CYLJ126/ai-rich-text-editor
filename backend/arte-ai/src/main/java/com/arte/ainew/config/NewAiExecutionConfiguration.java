package com.arte.ainew.config;

import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.control.CapabilityCatalog;
import com.arte.ainew.api.execution.BudgetService;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.api.execution.ExecutionEventService;
import com.arte.ainew.api.execution.InvocationCoordinator;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.conversation.ConversationExecutionPolicy;
import com.arte.ainew.application.execution.*;
import com.arte.ainew.application.tool.discovery.StaticToolDiscovery;
import com.arte.ainew.application.tool.execution.ToolDispatcher;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ainew.persistence.mybatis.MybatisPayloadPersistence;
import com.arte.ainew.persistence.mybatis.MybatisToolObservationStore;
import com.arte.ainew.spi.persistence.ToolObservationStore;
import com.arte.ainew.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ainew.spi.control.AiExecutionPolicyProvider;
import com.arte.ainew.spi.control.BudgetDefinitionProvider;
import com.arte.ainew.spi.control.PublishedAiCatalog;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.spi.persistence.ExecutionOutboxStore;
import com.arte.ainew.spi.persistence.ExecutionLookupStore;
import com.arte.ainew.spi.persistence.ExecutionAttemptStore;
import com.arte.ainew.spi.persistence.ExecutionCompletionStore;
import com.arte.ainew.spi.persistence.ExecutionEventStore;
import com.arte.ainew.spi.persistence.ContextSnapshotReader;
import com.arte.ainew.spi.persistence.DispatchPreparationStore;
import com.arte.ainew.spi.persistence.ExecutionRecoveryStore;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.ainew.spi.persistence.GenerationAdmissionStore;
import com.arte.ainew.spi.persistence.ConversationStateStore;
import com.arte.ainew.spi.persistence.InvocationControlStore;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;

/**
 * 显式启用派发路由与读取；生成依赖 ModelGateway，TOOL 依赖宿主授权和 ToolGateway，至少具备一种派发器。
 * 不执行 DDL 或账户初始化。
 * Worker 自动启动另由 worker-enabled 开关控制；默认可手动 pollOnce 做完整集成测试。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 16:14 ✾
 */
@AutoConfiguration(after = {NewAiAdmissionConfiguration.class, NewAiGenerationConfiguration.class, NewAiToolExecutionConfiguration.class})
@ConditionalOnProperty(prefix = "arte.ai-new-execution", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({NewAiExecutionProperties.class, NewAiEventProperties.class})
public class NewAiExecutionConfiguration {

    @Bean
    @ConditionalOnMissingBean(ToolObservationStore.class)
    ToolObservationStore toolObservationStore(NewAiProperties properties, org.springframework.beans.factory.ListableBeanFactory beans,
                                               com.arte.ainew.spi.persistence.ExecutionRecordCodec codec,
                                               @Qualifier("newAiPersistenceScheduler") Scheduler scheduler) {
        return new MybatisToolObservationStore(beans.getBean(properties.dataSourceBean(), javax.sql.DataSource.class), codec, scheduler);
    }

    @Bean
    com.arte.ainew.application.tool.observation.ToolObservationService toolObservationService(
            ToolObservationStore store, AdmissionAuthorization authorization, @Qualifier("newAiClock") Clock clock) {
        return new com.arte.ainew.application.tool.observation.ToolObservationService(store, authorization, clock);
    }

    @Bean("newAiLiveTextNotifier")
    LiveTextNotifier liveTextNotifier() {
        return new LiveTextNotifier();
    }

    @Bean("newAiGenerationDispatcher")
    @ConditionalOnBean(ModelGateway.class)
    GenerationDispatcher dispatcher(AdmissionAuthorization authorization, CapabilityCatalog capabilities, BindingManager bindings,
                                    PublishedAiCatalog published,
                                    ObjectProvider<MybatisExecutionPersistence> executions, ExecutionLookupStore lookups, ExecutionAttemptStore attempts,
                                    ExecutionCompletionStore completions,
                                    ExecutionEventStore events, ExecutionOutboxStore outbox, ExecutionRecoveryStore expired,
                                    ContextSnapshotReader snapshots, ExecutionResultStore results, BudgetService budgets, ModelGateway gateway,
                                    NewAiProperties admission, NewAiExecutionProperties execution, @Qualifier("newAiClock") Clock clock,
                                    LiveTextNotifier liveText, ObjectProvider<com.arte.ainew.spi.persistence.ToolChatRunStore> runs,
                                    ObjectProvider<DispatchPreparationStore> preparations, AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard) {
        var legacy = attempts instanceof ExecutionAttemptStore.ReactiveDispatch ? null : executions.getObject();
        var dispatcher = new GenerationDispatcher(authorization, capabilities, bindings, published, policies, guard, legacy, events, outbox, snapshots, results,
                budgets, gateway, admission, execution, clock, liveText).expiredExecutions(expired).executionLookups(lookups)
                .executionAttempts(attempts).executionCompletions(completions);
        var store = runs.getIfAvailable();
        if (store != null) {
            dispatcher.toolChats(store);
            var preparation = preparations.getIfAvailable();
            if (preparation != null) dispatcher.runDispatch(preparation);
        }
        return dispatcher;
    }

    @Bean("newAiInvocationCoordinator")
    InvocationCoordinator coordinator(ObjectProvider<GenerationDispatcher> dispatcher, ObjectProvider<ToolDispatcher> tools,
                                      AdmissionAuthorization authorization, CapabilityCatalog capabilities, BindingManager bindings,
                                      ObjectProvider<MybatisExecutionPersistence> executions, ObjectProvider<MybatisPayloadPersistence> payloads,
                                      ExecutionLookupStore lookups, BudgetService budgets,
                                      NewAiProperties properties, @Qualifier("newAiClock") Clock clock,
                                      AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard,
                                      PublishedAiCatalog published, BudgetDefinitionProvider definitions,
                                      ObjectProvider<GenerationAdmissionStore> reactiveAdmission, ObjectProvider<InvocationControlStore> reactiveControl) {
        var store = reactiveAdmission.getIfAvailable();
        var admission = new AdmissionInvocationCoordinator(authorization, capabilities, bindings, budgets,
                store == null ? payloads.getObject() : null, store == null ? executions.getObject() : null,
                properties, clock, policies, guard, published, definitions)
                .reactiveAdmission(store).reactiveControl(lookups, store == null ? reactiveControl.getIfAvailable() : reactiveControl.getObject());
        return new DefaultInvocationCoordinator(admission, dispatcher.getIfAvailable(), lookups, tools.getIfAvailable());
    }

    @Bean("newAiExecutionControl")
    ExecutionControl control(AdmissionAuthorization authorization, ExecutionLookupStore lookups, InvocationCoordinator coordinator) {
        return new DefaultExecutionControl(authorization, lookups, coordinator);
    }

    @Bean
    ConversationExecutionPolicy conversationExecutionPolicy(ConversationStateStore states) {
        return new ConversationExecutionPolicy(states);
    }

    @Bean("newAiInvocationBudgetStatusResolver")
    InvocationBudgetStatusResolver budgetStatus(ExecutionLookupStore lookups, BudgetService budgets) {
        return new InvocationBudgetStatusResolver(lookups, budgets);
    }

    @Bean("newAiExecutionEventService")
    ExecutionEventService events(AdmissionAuthorization authorization, ExecutionLookupStore lookups, ContextSnapshotReader snapshots,
                                 ExecutionEventStore events, ExecutionResultStore results, LocalExecutionEventNotifier notifier,
                                 @Qualifier("newAiClock") Clock clock, InvocationBudgetStatusResolver budgetStatus, LiveTextNotifier liveText,
                                 org.springframework.beans.factory.ObjectProvider<com.arte.ainew.spi.conversation.ConversationContentVisibility> visibility,
                                 com.arte.ainew.spi.persistence.ExecutionReadStore reads) {
        return new DefaultExecutionEventService(authorization, lookups, events, results, notifier, clock,
                budgetStatus, liveText, visibility.getIfAvailable(), reads, snapshots);
    }

    @Bean(name = "newAiWorkerScheduler", destroyMethod = "dispose")
    Scheduler scheduler() {
        return Schedulers.newSingle("arte-ainew-worker");
    }

    @Bean("newAiExecutionEventBroadcast")
    ExecutionEventBroadcast broadcast(NewAiEventProperties properties, LocalExecutionEventNotifier notifier,
                                      ObjectProvider<RedissonClient> redis, NewAiExecutionProperties execution, LiveTextNotifier liveText,
                                      LocalDispatchNotifier dispatchNotifier) {
        if (properties.transport() == NewAiEventProperties.Transport.LOCAL) {
            return message -> Mono.fromRunnable(() -> notifier.publish(message));
        }
        ContractChecks.require(properties.publishTimeout().compareTo(execution.outboxLease()) < 0,
                "Event publish timeout must be shorter than the outbox lease");
        var client = redis.getIfAvailable();
        if (client == null) {
            throw new IllegalStateException("Redis event transport requires the existing RedissonClient bean");
        }
        return new RedisExecutionEventBroadcast(client, notifier, properties, liveText, dispatchNotifier);
    }

    @Bean("newAiLiveTextPublisher")
    LiveTextPublisher liveTextPublisher(LiveTextNotifier liveText, ExecutionEventBroadcast broadcast) {
        return new LiveTextPublisher(liveText, broadcast);
    }

    @Bean("newAiExecutionEventPublisher")
    ExecutionEventPublisher eventPublisher(ExecutionOutboxStore outbox, LocalExecutionEventNotifier notifier,
                                           NewAiExecutionProperties properties, @Qualifier("newAiWorkerScheduler") Scheduler scheduler, ExecutionEventBroadcast broadcast) {
        return new ExecutionEventPublisher(outbox, notifier, properties, scheduler, broadcast);
    }

    @Bean("newAiInvocationDispatchWorker")
    InvocationDispatchWorker worker(ExecutionLookupStore lookups, ExecutionOutboxStore outbox, InvocationCoordinator coordinator,
                                    NewAiExecutionProperties properties, @Qualifier("newAiWorkerScheduler") Scheduler scheduler,
                                    LocalDispatchNotifier notifier,
                                    ObjectProvider<StaticToolDiscovery> discovery) {
        return new InvocationDispatchWorker(outbox,
                lookups, coordinator, properties, scheduler, notifier, properties.scheduling(), () -> {
            var source = discovery.getIfAvailable();
            if (source == null) return null;
            var state = source.state();
            return state.discoveryHealthy() && state.snapshot() != null ? state.snapshot().checksum() : null;
        });
    }

    /**
     * 仅受理节点也广播提交提示；Worker 在远端仍通过数据库领取。
     */
    @Bean("newAiDispatchWakeupPublisher")
    DispatchWakeupPublisher dispatchWakeupPublisher(LocalDispatchNotifier notifier, ExecutionEventBroadcast broadcast,
                                                    @Qualifier("newAiWorkerScheduler") Scheduler scheduler) {
        return new DispatchWakeupPublisher(notifier, broadcast, scheduler);
    }
}
