package com.arte.ai.config;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.conversation.ConversationExecutionPolicy;
import com.arte.ai.application.execution.*;
import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.execution.ToolDispatcher;
import com.arte.ai.application.tool.observation.ToolObservationService;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.persistence.mybatis.*;
import com.arte.ai.spi.assistant.AssistantContextAccess;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.conversation.ConversationContentVisibility;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.*;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ListableBeanFactory;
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

import javax.sql.DataSource;
import java.time.Clock;

/**
 * 显式启用派发路由与读取；生成依赖 ModelGateway，TOOL 依赖宿主授权和 ToolGateway，至少具备一种派发器。
 * 不执行 DDL 或账户初始化。
 * Worker 自动启动另由 worker-enabled 开关控制；默认可手动 pollOnce 做完整集成测试。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 16:14 ✾
 */
@AutoConfiguration(after = {AiAdmissionConfiguration.class, AiGenerationConfiguration.class, AiToolExecutionConfiguration.class})
@ConditionalOnProperty(prefix = "arte.ai-new-execution", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({AiExecutionProperties.class, AiEventProperties.class, AiContinuationProperties.class})
public class AiExecutionConfiguration {

    @Bean
    @ConditionalOnMissingBean(ToolObservationStore.class)
    ToolObservationStore toolObservationStore(AiProperties properties, ListableBeanFactory beans,
                                              ExecutionRecordCodec codec,
                                               @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        return new MybatisToolObservationStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler);
    }

    @Bean
    ToolObservationService toolObservationService(
            ToolObservationStore store, AdmissionAuthorization authorization, @Qualifier("aiClock") Clock clock) {
        return new ToolObservationService(store, authorization, clock);
    }

    @Bean(name = "aiThinkingScheduler", destroyMethod = "dispose")
    @ConditionalOnBean(DataSource.class)
    Scheduler thinkingScheduler() {
        return Schedulers.newBoundedElastic(4, 128, "arte-ainew-thinking");
    }

    @Bean
    @ConditionalOnMissingBean(ThinkingSnapshotStore.class)
    ThinkingSnapshotStore thinkingSnapshotStore(AiProperties properties, ListableBeanFactory beans,
                                                ExecutionRecordCodec codec,
                                                @Qualifier("aiThinkingScheduler") Scheduler scheduler) {
        return new JdbcThinkingSnapshotStore(
                beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler);
    }

    @Bean("aiLiveTextNotifier")
    LiveTextNotifier liveTextNotifier() {
        return new LiveTextNotifier();
    }

    @Bean("aiGenerationDispatcher")
    @ConditionalOnBean(ModelGateway.class)
    GenerationDispatcher dispatcher(AdmissionAuthorization authorization, CapabilityCatalog capabilities, BindingManager bindings,
                                    PublishedAiCatalog published,
                                    ObjectProvider<MybatisExecutionPersistence> executions, ExecutionLookupStore lookups, ExecutionAttemptStore attempts,
                                    ExecutionCompletionStore completions,
                                    ExecutionEventStore events, ExecutionOutboxStore outbox, ExecutionRecoveryStore expired,
                                    ContextSnapshotReader snapshots, ExecutionResultStore results, BudgetService budgets, ModelGateway gateway,
                                    AiProperties admission, AiExecutionProperties execution, @Qualifier("aiClock") Clock clock,
                                    LiveTextNotifier liveText, ObjectProvider<ToolChatRunStore> runs,
                                    ObjectProvider<DispatchPreparationStore> preparations, AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard,
                                    ThinkingSnapshotStore thinking, ObjectProvider<ProviderContinuationStore> continuations) {
        var legacy = attempts instanceof ExecutionAttemptStore.ReactiveDispatch ? null : executions.getObject();
        var dispatcher = new GenerationDispatcher(authorization, capabilities, bindings, published, policies, guard, legacy, events, outbox, snapshots, results,
                budgets, gateway, admission, execution, clock, liveText).expiredExecutions(expired).executionLookups(lookups)
                .executionAttempts(attempts).executionCompletions(completions).thinkingSnapshots(thinking);
        var continuationStore = continuations.getIfAvailable();
        if (continuationStore != null) dispatcher.providerContinuations(continuationStore);
        var store = runs.getIfAvailable();
        if (store != null) {
            dispatcher.toolChats(store);
            var preparation = preparations.getIfAvailable();
            if (preparation != null) dispatcher.runDispatch(preparation);
        }
        return dispatcher;
    }

    @Bean("aiInvocationCoordinator")
    InvocationCoordinator coordinator(ObjectProvider<GenerationDispatcher> dispatcher, ObjectProvider<ToolDispatcher> tools,
                                      AdmissionAuthorization authorization, CapabilityCatalog capabilities, BindingManager bindings,
                                      ObjectProvider<MybatisExecutionPersistence> executions, ObjectProvider<MybatisPayloadPersistence> payloads,
                                      ExecutionLookupStore lookups, BudgetService budgets,
                                      AiProperties properties, @Qualifier("aiClock") Clock clock,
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

    @Bean("aiExecutionControl")
    ExecutionControl control(AdmissionAuthorization authorization, ExecutionLookupStore lookups, InvocationCoordinator coordinator) {
        return new DefaultExecutionControl(authorization, lookups, coordinator);
    }

    @Bean
    ConversationExecutionPolicy conversationExecutionPolicy(ConversationStateStore states) {
        return new ConversationExecutionPolicy(states);
    }

    @Bean("aiInvocationBudgetStatusResolver")
    InvocationBudgetStatusResolver budgetStatus(ExecutionLookupStore lookups, BudgetService budgets) {
        return new InvocationBudgetStatusResolver(lookups, budgets);
    }

    @Bean("aiExecutionEventService")
    ExecutionEventService events(AdmissionAuthorization authorization, ExecutionLookupStore lookups, ContextSnapshotReader snapshots,
                                 ExecutionEventStore events, ExecutionResultStore results, LocalExecutionEventNotifier notifier,
                                 @Qualifier("aiClock") Clock clock, InvocationBudgetStatusResolver budgetStatus, LiveTextNotifier liveText,
                                 ObjectProvider<ConversationContentVisibility> visibility,
                                 ExecutionReadStore reads,
                                 ThinkingSnapshotStore thinking,
                                 ObjectProvider<AssistantContextAccess> assistants, ConversationStateStore conversations,
                                 ObjectProvider<ToolChatRunStore> runs) {
        return new DefaultExecutionEventService(authorization, lookups, events, results, notifier, clock,
                budgetStatus, liveText, visibility.getIfAvailable(), reads, snapshots)
                .thinkingSnapshots(thinking, assistants.getIfAvailable(), conversations).thinkingRuns(runs.getIfAvailable());
    }

    @Bean(name = "aiWorkerScheduler", destroyMethod = "dispose")
    Scheduler scheduler() {
        return Schedulers.newSingle("arte-ainew-worker");
    }

    @Bean("aiExecutionEventBroadcast")
    ExecutionEventBroadcast broadcast(AiEventProperties properties, LocalExecutionEventNotifier notifier,
                                      ObjectProvider<RedissonClient> redis, AiExecutionProperties execution, LiveTextNotifier liveText,
                                      LocalDispatchNotifier dispatchNotifier) {
        if (properties.transport() == AiEventProperties.Transport.LOCAL) {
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

    @Bean("aiLiveTextPublisher")
    LiveTextPublisher liveTextPublisher(LiveTextNotifier liveText, ExecutionEventBroadcast broadcast) {
        return new LiveTextPublisher(liveText, broadcast);
    }

    @Bean("aiExecutionEventPublisher")
    ExecutionEventPublisher eventPublisher(ExecutionOutboxStore outbox, LocalExecutionEventNotifier notifier,
                                           AiExecutionProperties properties, @Qualifier("aiWorkerScheduler") Scheduler scheduler, ExecutionEventBroadcast broadcast) {
        return new ExecutionEventPublisher(outbox, notifier, properties, scheduler, broadcast);
    }

    @Bean("aiInvocationDispatchWorker")
    InvocationDispatchWorker worker(ExecutionLookupStore lookups, ExecutionOutboxStore outbox, InvocationCoordinator coordinator,
                                    AiExecutionProperties properties, @Qualifier("aiWorkerScheduler") Scheduler scheduler,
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
    @Bean("aiDispatchWakeupPublisher")
    DispatchWakeupPublisher dispatchWakeupPublisher(LocalDispatchNotifier notifier, ExecutionEventBroadcast broadcast,
                                                    @Qualifier("aiWorkerScheduler") Scheduler scheduler) {
        return new DispatchWakeupPublisher(notifier, broadcast, scheduler);
    }
}
