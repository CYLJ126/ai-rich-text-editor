package com.arte.ai.config;

import com.arte.ai.api.context.ContextService;
import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.entry.AiActionService;
import com.arte.ai.api.entry.ExecutionReceiptService;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.context.ChatHistoryLoader;
import com.arte.ai.application.context.ResourceContexts;
import com.arte.ai.application.context.TextContextService;
import com.arte.ai.application.control.BudgetAccountQueryService;
import com.arte.ai.application.control.ChatConfigurationQueryService;
import com.arte.ai.application.control.EntitledConnectionManager;
import com.arte.ai.application.control.ModelControlService;
import com.arte.ai.application.conversation.DefaultConversationService;
import com.arte.ai.application.entry.*;
import com.arte.ai.application.execution.AdmissionInvocationCoordinator;
import com.arte.ai.application.execution.LocalDispatchNotifier;
import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.infrastructure.control.*;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.budget.BudgetDefinition;
import com.arte.ai.pojo.control.PublishedAiDefinitions;
import com.arte.ai.pojo.control.RateDefinition;
import com.arte.ai.spi.adapter.ResourceContextAdapter;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.auth.AiControlConfigurationSource;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ai.spi.auth.ToolInvocationAccess;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.conversation.ConversationArchiveReader;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.ModelAclAccess;
import com.arte.ai.spi.persistence.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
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
import java.time.Duration;
import java.util.List;

/**
 * AI 受理配置负责提供应用服务，数据库初始化和 Worker 由部署分别配置。
 * 使用宿主装配提供的执行、快照、预算和会话端口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({AiProperties.class, AiExecutionProperties.class, AiHttpProperties.class})
public class AiAdmissionConfiguration {
    private static final int PERSISTENCE_THREADS = 4;
    private static final int PERSISTENCE_QUEUED_TASKS_PER_THREAD = 256;

    @Bean("aiControlSourceSafety")
    org.springframework.beans.factory.SmartInitializingSingleton controlSourceSafety(ObjectProvider<AiControlConfigurationSource> sources) {
        return () -> {
            if (sources.stream().count() != 1) {
                throw new IllegalStateException("AI requires exactly one database control source");
            }
        };
    }

    /**
     * 应用层统一使用的 UTC 时钟，用于执行期限、上下文有效期及对象时间戳。
     * 可用同名 Bean 替换，便于测试；分布式租约仲裁仍使用存储层的数据库时钟。
     */
    @Bean("aiClock")
    @ConditionalOnMissingBean(name = "aiClock")
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * 隔离同步授权和控制配置读取的有界调度器。
     * 最多使用 4 个线程，每个线程最多排队 256 个任务。应用关闭时释放调度器资源。
     */
    @Bean(name = "aiPersistenceScheduler", destroyMethod = "dispose")
    Scheduler scheduler() {
        return Schedulers.newBoundedElastic(PERSISTENCE_THREADS, PERSISTENCE_QUEUED_TASKS_PER_THREAD, "arte-ai-db");
    }

    /**
     * 执行记录、上下文快照及结果的内部 JSON 编解码器，采用版本信封和稳定类型别名白名单。
     * 与全局 HTTP ObjectMapper 隔离；可由自定义 ExecutionRecordCodec 替换。
     */
    @Bean("aiRecordCodec")
    @ConditionalOnMissingBean(ExecutionRecordCodec.class)
    ExecutionRecordCodec codec() {
        return new JacksonExecutionRecordCodec();
    }

    /**
     * 单实例提交后唤醒／订阅通道，创建时不访问数据库或启动消费。
     */
    @Bean("aiLocalExecutionEventNotifier")
    LocalExecutionEventNotifier notifier() {
        return new LocalExecutionEventNotifier();
    }

    /**
     * 派发提交提示通道，单独装配时不访问数据库、不启动 Worker。
     */
    @Bean("aiLocalDispatchNotifier")
    LocalDispatchNotifier dispatchNotifier() {
        return new LocalDispatchNotifier();
    }

    /**
     * 应用服务边界的授权检查器：重新解析当前授权，检查操作权限、主体一致性和剩余执行期限。
     * 同时约束固定配置中的绑定／预算使用资格，防止任务权限范围扩大。
     */
    @Bean("aiAdmissionAuthorization")
    AdmissionAuthorization authorization(ExecutionAuthorizationResolver resolver, @Qualifier("aiClock") Clock clock,
                                         AiControlConfigurationSource source, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                         ObjectProvider<ToolInvocationAccess> toolInvocations, ObjectProvider<ResourceContextAdapter> adapters) {
        return new AdmissionAuthorization(resolver, clock, source, scheduler, toolInvocations.getIfAvailable())
                .resourceContexts(new ResourceContexts(adapters.orderedStream().toList()));
    }

    /**
     * 从 Spring 已认证身份创建 ExecutionContext，生成执行／追踪 ID 并固定权限及总期限。
     * 支持 MVC、WebFlux 入口和可信执行记录的上下文恢复；不在异步线程读取旧 ThreadLocal 身份。
     */
    @Bean("aiExecutionContextFactory")
    ExecutionContextFactory executionContextFactory(ExecutionAuthorizationResolver resolver, @Qualifier("aiClock") Clock clock) {
        return new ExecutionContextFactory(resolver, clock);
    }

    /**
     * 按业务端口组合模型能力及绑定入口，不再把固定配置兼容门面注册为生产 Bean。
     */
    @Bean("aiControlCatalog")
    ModelControlService controlCatalog(AiProperties properties, PublishedAiCatalog published,
                                       AiResourceEntitlementService entitlements, BudgetDefinitionProvider budgets, AiExecutionPolicyProvider policies,
                                       @Qualifier("aiClock") Clock clock) {
        return new ModelControlService(published, entitlements, budgets, policies, ExecutionPolicies.from(properties.limits()), clock);
    }

    @Bean("aiResourceEntitlementService")
    @ConditionalOnMissingBean(AiResourceEntitlementService.class)
    AiResourceEntitlementService modelEntitlements(AdmissionAuthorization authorization,
                                                   AiControlConfigurationSource source, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                   ObjectProvider<ModelAclAccess> modelAccess) {
        ModelAclAccess access = modelAccess.getIfAvailable();
        return new SourceAiResourceEntitlementService(source, scheduler, authorization, access);
    }

    /**
     * 连接准备与真正发送使用同一资格、授权和请求门控端口。
     */
    @Bean("aiConnectionManager")
    ConnectionManager connectionManager(AiResourceEntitlementService entitlements, AdmissionAuthorization authorization,
                                        AiAdmissionAuthorizationGuard guard) {
        return new EntitledConnectionManager(entitlements, authorization, guard);
    }

    /**
     * 授权预算账户查询门面；注册 Bean 不读账本、不初始化账户。
     */
    @Bean("aiBudgetAccountQueryService")
    BudgetAccountQueryService budgetQueryService(BudgetDefinitionProvider definitions, AdmissionAuthorization authorization,
                                                 com.arte.ai.api.execution.BudgetService store,
                                                 ObjectProvider<com.arte.ai.spi.auth.BudgetReconciliationAccess> access) {
        BudgetAccountQueryService service = new BudgetAccountQueryService(definitions, authorization, store);
        service.accountAccess(access.getIfAvailable());
        return service;
    }

    /**
     * 延迟读取实际网关的支持声明；注册时不创建模型客户端或访问任何数据源。
     */
    @Bean("aiChatConfigurationQueryService")
    ChatConfigurationQueryService chatConfigurationQueryService(AiProperties properties, AdmissionAuthorization authorization,
                                                                AiResourceEntitlementService entitlements, PublishedAiCatalog published,
                                                                BudgetDefinitionProvider definitions, ObjectProvider<ModelGateway> gateway, AiExecutionPolicyProvider policies,
                                                                ObjectProvider<com.arte.ai.application.tool.chat.ToolChatService> toolChat) {
        return new ChatConfigurationQueryService(properties, authorization, entitlements, published, definitions, gateway::getIfAvailable, policies)
                .toolChat(toolChat::getIfAvailable);
    }

    @Bean("aiPublishedCatalog")
    @ConditionalOnMissingBean(PublishedAiCatalog.class)
    PublishedAiCatalog publishedCatalog(AdmissionAuthorization authorization,
                                        AiControlConfigurationSource source,
                                        @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        var adapter = controlReads(authorization, source, scheduler);
        return new PublishedAiCatalog() {
            public <T> reactor.core.publisher.Mono<T> inSnapshot(ExecutionContext context,
                                                                 java.util.function.Function<PublishedAiDefinitions, reactor.core.publisher.Mono<T>> work) {
                return adapter.inSnapshot(context, work);
            }

            public <T> T inCurrentTransaction(ExecutionContext context, java.util.function.Function<PublishedAiDefinitions, T> work) {
                return adapter.inCurrentTransaction(context, work);
            }

            public reactor.core.publisher.Mono<RateDefinition> historicalRate(com.arte.core.pojo.reference.DefinitionRef reference) {
                return adapter.historicalRate(reference);
            }
        };
    }

    @Bean("aiBudgetDefinitionProvider")
    @ConditionalOnMissingBean(BudgetDefinitionProvider.class)
    BudgetDefinitionProvider budgetDefinitions(AdmissionAuthorization authorization,
                                               AiControlConfigurationSource source,
                                               @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        var adapter = controlReads(authorization, source, scheduler);
        return new BudgetDefinitionProvider() {
            public Mono<List<BudgetDefinition>> available(ExecutionContext context, Operation operation) {
                return adapter.available(context, operation);
            }

            public com.arte.ai.pojo.budget.BudgetDefinition resolveInCurrentTransaction(String ref, ExecutionContext context, Operation operation) {
                return adapter.resolveInCurrentTransaction(ref, context, operation);
            }
        };
    }

    @Bean("aiExecutionPolicyProvider")
    @ConditionalOnMissingBean(AiExecutionPolicyProvider.class)
    AiExecutionPolicyProvider executionPolicies(AiProperties properties, AiControlConfigurationSource source,
                                                @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        return new ConfigurationExecutionPolicyProvider(controlReader(source, scheduler), properties.limits());
    }

    @Bean("aiAdmissionAuthorizationGuard")
    @ConditionalOnMissingBean(AiAdmissionAuthorizationGuard.class)
    AiAdmissionAuthorizationGuard admissionGuard(AiProperties properties, AdmissionAuthorization authorization,
                                                 AiResourceEntitlementService entitlements, BudgetDefinitionProvider budgets, AiExecutionPolicyProvider policies,
                                                 AiControlConfigurationSource source, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                 @Qualifier("aiClock") Clock clock,
                                                 ObjectProvider<com.arte.ai.spi.assistant.AssistantContextAccess> assistants,
                                                 @Qualifier("aiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress,
                                                 ObjectProvider<AiAdmissionAuthorizationGuard.ReactiveDispatchAuthorization> reactiveDispatch) {
        return new ConfigurationAiAdmissionAuthorizationGuard(controlReader(source, scheduler), authorization,
                entitlements, budgets, policies, properties.limits(), clock).assistants(assistants.getIfAvailable())
                .egress(egress.getIfAvailable(), scheduler).reactiveDispatch(reactiveDispatch.getIfAvailable());
    }

    private ControlConfigurationReader controlReader(AiControlConfigurationSource source, Scheduler scheduler) {
        return new ControlConfigurationReader(source, scheduler);
    }

    private ControlReadAdapter controlReads(AdmissionAuthorization authorization,
                                            AiControlConfigurationSource source, Scheduler scheduler) {
        return new SourceControlReadAdapter(source, scheduler, authorization);
    }

    /**
     * 会话应用服务，负责幂等创建，以及校验当前权限和归属后的会话／Turn 读取。
     * 使用新会话存储；助手适配启用后可选用固定 ChatProfile。
     */
    @Bean("aiConversationService")
    ConversationService conversationService(ConversationStateStore states,
                                            AdmissionAuthorization authorization, @Qualifier("aiClock") Clock clock,
                                            ObjectProvider<ConversationArchiveReader> archives,
                                            ObjectProvider<com.arte.ai.spi.assistant.AssistantContextAccess> assistants) {
        return new DefaultConversationService(states, authorization, clock, archives.getIfAvailable(), assistants.getIfAvailable());
    }

    /**
     * 单条用户文本与最近十轮完整历史的上下文组装及快照读取服务，检查绑定、输入大小和上下文容量，标记 Token 估算。
     * assemble 只构造快照，由协调器受理时持久化；find 从字节存储读取并检查当前权限及归属。
     */
    @Bean("aiContextService")
    TextContextService contextService(AdmissionAuthorization authorization, BindingManager bindings,
                                  ContextSnapshotReader snapshots, ExecutionResultStore results,
                                  AiProperties properties, @Qualifier("aiClock") Clock clock,
                                  ConversationService conversations, ObjectProvider<ExecutionStore> executions, ExecutionLookupStore lookups,
                                      ObjectProvider<GenerationAdmissionStore> admissions,
                                      ObjectProvider<ToolChatRunStore> runs, AiExecutionPolicyProvider policies,
                                      ObjectProvider<com.arte.ai.spi.assistant.AssistantContextAccess> assistants,
                                      com.arte.ai.api.entry.ChatResultEvidenceService chatResults) {
        var admission = admissions.getIfAvailable();
        var history = new ChatHistoryLoader(conversations, authorization, admission == null ? executions.getObject() : null,
                snapshots, results, runs.getIfAvailable()).executionReads(lookups, admission);
        return new TextContextService(authorization, bindings, snapshots, properties.limits(), clock, history, policies)
                .assistants(assistants.getIfAvailable()).chatResults(chatResults);
    }

    /**
     * 可靠受理协调器，复核授权、固定配置、上下文及预算账户，计算语义摘要并处理耐久幂等重放。
     * 保存快照后原子受理 Invocation、Turn、会话版本、事件及派发 Outbox，提交成功才返回回执。
     * 当前仅实现 submit，派发、核对和控制尚未启用；受理阶段不预留预算或调用模型。
     */
    @Bean("aiInvocationCoordinator")
    @ConditionalOnProperty(prefix = "arte.ai-execution", name = "enabled", havingValue = "false", matchIfMissing = true)
    InvocationCoordinator invocationCoordinator(AdmissionAuthorization authorization, CapabilityCatalog capabilities, BindingManager bindings,
                                                BudgetService budgets, ObjectProvider<ExecutionStore> executions,
                                                ObjectProvider<ContextSnapshotStore> snapshots, AiProperties properties, @Qualifier("aiClock") Clock clock,
                                                AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard,
                                                PublishedAiCatalog published, BudgetDefinitionProvider definitions,
                                                ObjectProvider<GenerationAdmissionStore> admissions, ExecutionLookupStore lookups,
                                                ObjectProvider<InvocationControlStore> controls) {
        var store = admissions.getIfAvailable();
        return new AdmissionInvocationCoordinator(authorization, capabilities, bindings, budgets,
                store == null ? snapshots.getObject() : null, store == null ? executions.getObject() : null,
                properties, clock, policies, guard, published, definitions)
                .reactiveAdmission(store).reactiveControl(lookups, store == null ? null : controls.getObject());
    }

    /**
     * 预算管理员的人工账单核对；授权、账本及审计回执使用现有持久化组件。
     */
    @Bean("aiManualReconciliationService")
    com.arte.ai.application.budget.ManualReconciliationService manualReconciliationService(
            AdmissionAuthorization authorization, BudgetAccountQueryService accounts, com.arte.ai.spi.persistence.ReconciliationStore executions,
            ObjectProvider<com.arte.ai.spi.auth.BudgetReconciliationAccess> access) {
        var service = new com.arte.ai.application.budget.ManualReconciliationService(authorization, accounts, executions);
        service.accountAccess(access.getIfAvailable());
        return service;
    }

    /**
     * 普通消息创建新 Turn，重新生成追加最新 Turn 的候选；均通过可靠受理事务创建独立 Invocation。
     */
    @Bean
    AiActionService aiActionService(AdmissionAuthorization authorization, BindingManager bindings,
                                    ContextService contexts, InvocationCoordinator coordinator) {
        return new DefaultAiActionService(authorization, bindings, contexts, coordinator);
    }

    @Bean
    ExecutionReceiptService executionReceiptService(AdmissionAuthorization authorization, ConversationService conversations,
                                                    ObjectProvider<GenerationAdmissionStore> admissions,
                                                    ObjectProvider<ExecutionStore> executions) {
        var store = admissions.getIfAvailable();
        return store == null ? new DefaultExecutionReceiptService(authorization, conversations, executions.getObject())
                : new DefaultExecutionReceiptService(authorization, conversations, store);
    }

    @Bean
    com.arte.ai.api.entry.ChatResultEvidenceService chatResultEvidenceService(ConversationService conversations,
                                                                                 AdmissionAuthorization authorization,
                                                                                 ObjectProvider<DefaultChatResultEvidenceService.TransactionalExecutionReads> executions,
                                                                                 ObjectProvider<DefaultChatResultEvidenceService.TransactionalPayloadReads> payloads,
                                                                                 ExecutionLookupStore lookups, ContextSnapshotReader snapshots, ExecutionResultStore results,
                                                                                 ConversationStateStore states, ObjectProvider<GenerationAdmissionStore> admissions,
                                                                                 ObjectProvider<ToolChatRunStore> runs,
                                                                                 ObjectProvider<com.arte.ai.spi.conversation.ConversationContentVisibility> visibility) {
        boolean legacy = admissions.getIfAvailable() == null;
        return new DefaultChatResultEvidenceService(conversations, authorization,
                legacy ? executions.getObject() : null, legacy ? payloads.getObject() : null,
                runs.getIfAvailable(), visibility.getIfAvailable()).executionReads(lookups, snapshots, results).conversationStates(states);
    }

    @Bean("aiChatService")
    DefaultChatService chatService(AdmissionAuthorization authorization, ConversationService conversations, BindingManager bindings,
                            ContextService contexts, InvocationCoordinator coordinator, @Qualifier("aiClock") Clock clock,
                            ObjectProvider<ExecutionStore> executions, ConversationStateStore states, AiProperties properties,
                            ExecutionLookupStore lookups, ObjectProvider<GenerationAdmissionStore> admissions) {
        var admission = admissions.getIfAvailable();
        return new DefaultChatService(authorization, conversations, bindings, contexts, coordinator, clock,
                admission == null ? executions.getObject() : null, states, properties).executionReads(lookups, admission);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-chat-command", name = "gate-enabled", havingValue = "true")
    @ConditionalOnBean(ChatCommandService.ReactiveChatStore.class)
    SmartInitializingSingleton aiChatCommandSchema(ChatCommandService.ReactiveChatStore commands) {
        return () -> commands.verifySchema().block(Duration.ofSeconds(30));
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-chat-command", name = "gate-enabled", havingValue = "true")
    ChatCommandService chatCommandService(ObjectProvider<ChatCommandService.SynchronousChatStore> commands, ConversationService conversations, DefaultChatService chat,
                                          InvocationCoordinator coordinator,
                                          ObjectProvider<com.arte.ai.application.tool.chat.ToolChatService> tools,
                                          ObjectProvider<com.arte.ai.application.tool.chat.ToolSetService> toolSets,
                                          ObjectProvider<com.arte.ai.spi.assistant.AssistantContextAccess> assistants,
                                          AdmissionAuthorization authorization, AiAdmissionAuthorizationGuard guard,
                                          AiResourceEntitlementService entitlements, PublishedAiCatalog catalog, AiExecutionPolicyProvider policies,
                                          ObjectProvider<ModelGateway> gateways, BudgetService budgets,
                                          ObjectProvider<ChatCommandService.ReactiveChatStore> reactiveChatStore,
                                          @Qualifier("aiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress,
                                          @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                          @Qualifier("aiClock") Clock clock, AiProperties properties,
                                          @org.springframework.beans.factory.annotation.Value("${arte.ai-chat-command.send-enabled:false}") boolean enabled,
                                          AiExecutionProperties execution) {
        var reactive = reactiveChatStore.getIfAvailable();
        return new ChatCommandService(reactive == null ? commands.getObject() : null, reactive, conversations, chat, coordinator,
                tools, toolSets, assistants, authorization, guard, entitlements, catalog, policies, gateways, egress.getIfAvailable(),
                scheduler, budgets, clock, properties.limits(), enabled && execution.enabled());
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-chat-command", name = "gate-enabled", havingValue = "true")
    ChatCommandExpiry chatCommandExpiry(ObjectProvider<ChatCommandService.SynchronousChatStore> commands,
                                        ObjectProvider<ChatCommandService.ReactiveChatStore> reactiveChatStore) {
        var reactive = reactiveChatStore.getIfAvailable();
        return new ChatCommandExpiry(reactive == null ? commands.getObject()::expire : reactive::expire);
    }
}
