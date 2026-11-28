package com.arte.ai.config;

import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.application.tool.approval.ToolApprovalPolicy;
import com.arte.ai.application.tool.approval.ToolApprovalRecovery;
import com.arte.ai.application.tool.approval.ToolApprovalService;
import com.arte.ai.application.tool.binding.ToolBindingService;
import com.arte.ai.application.tool.execution.ToolDispatcher;
import com.arte.ai.application.tool.schema.ToolSchemaValidator;
import com.arte.ai.persistence.mybatis.*;
import com.arte.ai.pojo.tool.ToolExecutionPolicy;
import com.arte.ai.spi.auth.ToolAdmissionAccess;
import com.arte.ai.spi.auth.ToolApprovalAccess;
import com.arte.ai.spi.auth.ToolExecutionAccess;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.gateway.ToolGateway;
import com.arte.ai.spi.persistence.*;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;

/**
 * 当前宿主明确提供受理／执行授权后才接通内部 TOOL 受理和派发；不注册 HTTP，不自动发现或创建默认绑定。
 * 与通用执行共用持久化及 Worker；三个开关共同开启，缺少真正执行依赖时失败，不提供默认放行或空派发器。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 20:00 ✾
 */
@AutoConfiguration(after = {AiAdmissionConfiguration.class, AiToolGatewayConfiguration.class})
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled"}, havingValue = "true")
@ConditionalOnBean({ToolAdmissionAccess.class, ToolExecutionAccess.class})
@EnableConfigurationProperties({AiExecutionProperties.class, AiToolApprovalProperties.class, AiToolOutcomeProperties.class})
public class AiToolExecutionConfiguration {

    @Bean
    @ConditionalOnBean({com.arte.ai.application.auth.AdmissionAuthorization.class, PublishedAiCatalog.class, BudgetDefinitionProvider.class})
    com.arte.ai.application.tool.billing.ToolBillingService toolBillingService(com.arte.ai.application.auth.AdmissionAuthorization authorization,
                                                                                  PublishedAiCatalog catalog,
                                                                                  BudgetDefinitionProvider definitions, BudgetService budgets,
                                                                                  ExecutionLookupStore executions, ToolBillingStore bills,
                                                                                  org.springframework.core.env.Environment environment) {
        return new com.arte.ai.application.tool.billing.ToolBillingService(authorization, catalog, definitions, budgets, executions, bills)
                .enabled(environment.getProperty("arte.ai-new-tool-billing.enabled", Boolean.class, false));
    }

    @Bean
    com.arte.ai.application.tool.outcome.ToolOutcomeQueryRegistry toolOutcomeQueryRegistry(
            ObjectProvider<com.arte.ai.spi.adapter.ToolOutcomeQueryAdapter> adapters) {
        return new com.arte.ai.application.tool.outcome.ToolOutcomeQueryRegistry(adapters.orderedStream().toList());
    }

    @Bean("aiToolOutcomeStore")
    @ConditionalOnMissingBean(ToolOutcomeRecoveryStore.class)
    @ConditionalOnProperty(prefix = "arte.ai-new-tool-outcome", name = "enabled", havingValue = "true")
    MybatisToolOutcomeStore toolOutcomeStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                             MybatisExecutionPersistence executions, com.arte.ai.application.tool.outcome.ToolOutcomeQueryRegistry registry,
                                             AiExecutionProperties execution, @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        var scheduling = execution.scheduling();
        var store = new MybatisToolOutcomeStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, executions, registry, scheduling, scheduler);
        executions.configureToolOutcomeRecorder(store::recordUnknownInCurrentTransaction);
        return store;
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-tool-outcome", name = "enabled", havingValue = "true")
    com.arte.ai.application.tool.outcome.ToolOutcomeWorker toolOutcomeWorker(ToolOutcomeRecoveryStore recovery,
                                                                                com.arte.ai.spi.persistence.ToolOutcomeClaimStore claims,
                                                                                com.arte.ai.spi.persistence.ToolOutcomeEvidenceStore evidence,
                                                                                com.arte.ai.spi.persistence.ToolReconciliationStore reviews,
                                                                                com.arte.ai.application.tool.outcome.ToolOutcomeQueryRegistry registry, AiToolOutcomeProperties properties,
                                                                                AiExecutionProperties execution, @Qualifier("aiPersistenceScheduler") Scheduler scheduler, @Qualifier("aiClock") Clock clock) {
        if (!execution.scheduling().enabled()) throw new IllegalStateException("Tool outcome requires classified scheduling");
        return new com.arte.ai.application.tool.outcome.ToolOutcomeWorker(recovery, claims, evidence, reviews::alertReviews,
                registry, properties, scheduler, clock, execution.workerEnabled());
    }

    /**
     * 人工核对与自动任务共用原调用和核对工作项。
     */
    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-tool-outcome", name = "enabled", havingValue = "true")
    com.arte.ai.application.tool.outcome.ToolReconciliationService toolReconciliationService(com.arte.ai.spi.persistence.ToolReconciliationStore store) {
        return new com.arte.ai.application.tool.outcome.ToolReconciliationService(store);
    }

    @Bean("aiToolAdmissionStore")
    @ConditionalOnMissingBean(ReactiveToolAdmissionStore.class)
    MybatisToolAdmissionStore toolAdmissionStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                                 @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                                 @Qualifier("aiClock") Clock clock, MybatisExecutionPersistence executions,
                                                 MybatisToolBindingStore bindings, MybatisToolCatalogStore catalog) {
        return new MybatisToolAdmissionStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, executions, bindings, catalog, clock);
    }

    /**
     * 审批事务 Store 不自带授权或启动 IO；公开用例另行要求显式宿主能力。
     */
    @Bean("aiToolApprovalStore")
    @ConditionalOnMissingBean(ToolApprovalDecisionStore.class)
    MybatisToolApprovalStore toolApprovalStore(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                               @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                               MybatisExecutionPersistence executions, MybatisToolBindingStore bindings) {
        return new MybatisToolApprovalStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler, executions, bindings);
    }

    @Bean("aiToolApprovalRecovery")
    @ConditionalOnProperty(prefix = "arte", name = {"ai-new-tool-approval.enabled", "ai-new-execution.worker-enabled"}, havingValue = "true")
    ToolApprovalRecovery toolApprovalRecovery(ToolApprovalExpiryStore store, AiToolApprovalProperties properties,
                                              @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        return new ToolApprovalRecovery(store, properties, scheduler);
    }

    /**
     * 受理用例由可信宿主权限端口门控；公开 HTTP 只提交意图并确认预览，不注入默认授权。
     */
    @Bean("aiToolAdmissionService")
    ToolAdmissionService toolAdmissionService(ToolBindingService bindings, ToolCatalogStore catalog,
                                              ObjectProvider<ToolAdmissionStore> legacy, ToolAdmissionAccess access, AiProperties properties,
                                              @Qualifier("aiToolDiscoveryScheduler") Scheduler scheduler, @Qualifier("aiClock") Clock clock,
                                              AiToolApprovalProperties approvals, ObjectProvider<ToolApprovalAccess> approvalAccess,
                                              ToolApprovalReadStore approvalStore, ObjectProvider<com.arte.ai.application.tool.billing.ToolBillingService> billing,
                                              ObjectProvider<ReactiveToolAdmissionStore> reactive) {
        var limits = properties.limits();
        var policy = new ToolExecutionPolicy(limits.maximumTimeout(), 10, Duration.ZERO, limits.maxInputBytes(), limits.maxOutputBytes(),
                ToolExecutionPolicy.ApprovalMode.NONE);
        return new ToolAdmissionService(bindings, catalog, legacy.getIfAvailable(), access, new ToolSchemaValidator(), policy, scheduler, clock,
                new ToolApprovalPolicy(approvals, approvalAccess.getIfAvailable(), approvalStore), reactive.getIfAvailable()).paid(billing.getIfAvailable());
    }

    @Bean
    @ConditionalOnBean(ToolApprovalAccess.class)
    ToolApprovalService toolApprovalService(ObjectProvider<ToolApprovalStore> approvals, ToolApprovalReadStore reads, ToolExecutionSnapshotReader snapshots,
                                            ExecutionLookupStore executions, ToolApprovalAccess access,
                                            ObjectProvider<ToolApprovalDecisionStore> decisions) {
        return new ToolApprovalService(approvals.getIfAvailable(), reads, snapshots, executions, access, decisions.getIfAvailable());
    }

    /**
     * 工作流仅消费既有受理与已授权结果；装配不创建工作流引擎、后台轮询或数据库记录。
     */
    @Bean
    com.arte.ai.api.orchestrator.WorkflowToolExecution workflowToolExecution(
            ToolAdmissionService admission, ToolExecutionSnapshotReader snapshots,
            com.arte.ai.api.execution.ExecutionEventService events, @Qualifier("aiClock") Clock clock) {
        return new com.arte.ai.application.tool.workflow.WorkflowToolService(admission, snapshots, events, clock);
    }

    /**
     * 构造不访问数据库或业务工具；通用协调器在读取权威能力后路由到本派发器。
     */
    @Bean("aiToolDispatcher")
    ToolDispatcher toolDispatcher(ExecutionOutboxStore outbox,
                                  DispatchPreparationStore preparation, ToolRecoveryStore recovery, ExecutionRecoveryStore expired,
                                  ExecutionLookupStore lookups, ExecutionAttemptStore attempts, ExecutionCompletionStore completions,
                                  ToolExecutionSnapshotReader snapshots,
                                  ToolBindingService bindings, ToolAdmissionAccess access, ToolGateway gateway,
                                  ExecutionResultStore results, ExecutionRecordCodec codec, AiExecutionProperties properties,
                                  @Qualifier("aiToolDiscoveryScheduler") Scheduler scheduler, @Qualifier("aiClock") Clock clock,
                                  ObjectProvider<com.arte.ai.application.tool.billing.ToolBillingService> billing,
                                  ObjectProvider<ToolApprovalReadStore> approvals) {
        return new ToolDispatcher(lookups, attempts, completions, expired, recovery, outbox, preparation, snapshots, bindings, access,
                gateway, results, codec, scheduler, clock, properties.attemptLease()).paid(billing.getIfAvailable()).approvalDeadlines(approvals.getIfAvailable());
    }
}
