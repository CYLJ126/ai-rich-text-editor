package com.arte.ai.config;

import com.arte.ai.api.context.ContextService;
import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.GenerationDispatcher;
import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.application.tool.chat.*;
import com.arte.ai.application.tool.execution.ToolDispatcher;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.auth.ToolChatAccess;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;

import java.time.Clock;

/**
 * 显式开放真实工具聊天；缺失统一执行、预算或宿主授权则装配失败，不注册空循环。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 22:00 ✾
 */
@AutoConfiguration(after = {AiToolChatConfiguration.class, AiExecutionConfiguration.class})
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled", "ai-new-execution.enabled", "ai-new-tool-chat.enabled"}, havingValue = "true")
@EnableConfigurationProperties(AiToolChatProperties.class)
public class AiToolChatExecutionConfiguration {

    @Bean
    ToolChatEventPublisher toolChatEventPublisher(ExecutionOutboxStore outbox, ToolChatRunStore runs,
                                                  AiToolChatProperties properties, AiExecutionProperties execution,
                                                  @Qualifier("aiWorkerScheduler") Scheduler scheduler) {
        return new ToolChatEventPublisher(outbox, runs, properties, scheduler, execution.workerEnabled());
    }

    @Bean
    ToolChatService toolChatService(ToolChatRunStore runs, ConversationService conversations, ConversationStateStore states,
                                    AiResourceEntitlementService entitlements, ContextService contexts, ToolSetService sets, ToolChatBudgetSelector budgets,
                                    AdmissionAuthorization authorization, ToolChatAccess access, AiProperties properties,
                                    @Qualifier("aiClock") Clock clock, ObjectProvider<ModelGateway> gateways, AiExecutionPolicyProvider policies,
                                    AiAdmissionAuthorizationGuard guard, AiToolChatProperties chat) {
        return new ToolChatService(runs, conversations, states, entitlements, contexts, sets, budgets, authorization, access, properties, clock, gateways::getIfAvailable, policies, guard)
                .thinkingEnabled(chat.deepseekThinkingEnabled());
    }

    @Bean
    ToolChatContinuations toolChatContinuations(ToolChatRunStore runs, ExecutionLookupStore executions, ExecutionResultStore results,
                                                AiResourceEntitlementService entitlements, ObjectProvider<ProviderContinuationStore> store,
                                                AdmissionAuthorization authorization,
                                                @Qualifier("aiClock") Clock clock) {
        return new ToolChatContinuations(runs, executions, results, entitlements, store.getIfAvailable(), authorization, clock);
    }

    @Bean
    ToolChatCoordinator toolChatCoordinator(ToolChatRunStore runs, ExecutionLookupStore executions, ExecutionResultStore results,
                                            InvocationCoordinator invocations, ToolAdmissionService tools, ToolChatBudgetSelector budgets,
                                            AdmissionAuthorization authorization, ToolChatAccess access, ToolExecutionSnapshotReader toolSnapshots,
                                            AiProperties properties, @Qualifier("aiClock") Clock clock, AiToolChatProperties chat,
                                            GenerationDispatcher generation, AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard,
                                            ObjectProvider<InvocationControlStore> controls, ToolChatContinuations continuations,
                                            ObjectProvider<ToolDispatcher> toolDispatcher) {
        generation.toolChats(runs).toolChatContinuations(continuations);
        toolDispatcher.ifAvailable(dispatcher -> dispatcher.toolChatContinuations(continuations));
        return new ToolChatCoordinator(runs, executions, results, invocations, tools, budgets, authorization, access, toolSnapshots,
                properties, clock, chat.pollInterval(), policies, guard, controls.getIfAvailable()).continuations(continuations);
    }

    @Bean
    ToolChatWorker toolChatWorker(ToolChatRunStore runs, ToolChatCoordinator coordinator, AiToolChatProperties properties,
                                  AiExecutionProperties execution, @Qualifier("aiWorkerScheduler") Scheduler scheduler) {
        return new ToolChatWorker(runs, coordinator, properties, scheduler, execution.workerEnabled());
    }
}
