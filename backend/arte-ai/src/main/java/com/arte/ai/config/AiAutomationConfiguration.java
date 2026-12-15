package com.arte.ai.config;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.entry.AiActionService;
import com.arte.ai.api.entry.ExecutionReceiptService;
import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.api.orchestrator.AgentRuntime;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.automation.DefaultAutomationRuntime;
import com.arte.ai.application.automation.DefaultSkillRegistry;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.persistence.AutomationStateStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import java.time.Clock;

@AutoConfiguration(after = {AiAdmissionConfiguration.class, AiExecutionConfiguration.class})
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.ai.automation.enabled"}, havingValue = "true")
public class AiAutomationConfiguration {

    @Bean
    DefaultSkillRegistry aiSkillRegistry(AutomationStateStore store, AdmissionAuthorization authorization,
                                            AiActionService actions, BindingManager bindings,
                                            @Qualifier("aiClock") Clock clock) {
        return new DefaultSkillRegistry(store, authorization, actions, bindings, clock);
    }

    @Bean
    DefaultAutomationRuntime aiWorkflowRuntime(AutomationStateStore store, AdmissionAuthorization authorization,
                                                  BindingManager bindings, PublishedAiCatalog catalog, AiActionService actions,
                                                  ExecutionReceiptService receipts, ExecutionEventService events, ExecutionControl control, AiProperties properties,
                                                  ExecutionLookupStore executions, BudgetService budgets,
                                                  @Qualifier("aiClock") Clock clock) {
        return new DefaultAutomationRuntime(store, authorization, bindings, catalog, actions, receipts, events, control, clock,
                properties.limits().maximumTimeout(), properties.automation().agentEnabled(), executions, budgets);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai.automation", name = "agent-enabled", havingValue = "true")
    AgentRuntime aiAgentRuntime(DefaultAutomationRuntime workflow) {
        return workflow::startAgent;
    }
}
