package com.arte.ainew.config;

import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.entry.AiActionService;
import com.arte.ainew.api.entry.ExecutionReceiptService;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.api.execution.ExecutionEventService;
import com.arte.ainew.api.orchestrator.AgentRuntime;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.automation.DefaultAutomationRuntime;
import com.arte.ainew.application.automation.DefaultSkillRegistry;
import com.arte.ainew.infrastructure.automation.JdbcAutomationStore;
import com.arte.ainew.spi.control.PublishedAiCatalog;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.time.Clock;

@AutoConfiguration(after = {NewAiAdmissionConfiguration.class, NewAiExecutionConfiguration.class})
@ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-execution.enabled", "arte.ai-new.automation.enabled"}, havingValue = "true")
public class NewAiAutomationConfiguration {

    @Bean
    JdbcAutomationStore newAiAutomationStore(ListableBeanFactory beans, NewAiProperties properties) {
        return new JdbcAutomationStore(beans.getBean(properties.dataSourceBean(), DataSource.class));
    }

    @Bean
    DefaultSkillRegistry newAiSkillRegistry(JdbcAutomationStore store, AdmissionAuthorization authorization,
                                            AiActionService actions, BindingManager bindings,
                                            @Qualifier("newAiPersistenceScheduler") Scheduler scheduler,
                                            @Qualifier("newAiClock") Clock clock) {
        return new DefaultSkillRegistry(store, authorization, actions, bindings, scheduler, clock);
    }

    @Bean
    DefaultAutomationRuntime newAiWorkflowRuntime(JdbcAutomationStore store, AdmissionAuthorization authorization,
                                                  BindingManager bindings, PublishedAiCatalog catalog, AiActionService actions,
                                                  ExecutionReceiptService receipts, ExecutionEventService events, ExecutionControl control, NewAiProperties properties,
                                                  @Qualifier("newAiPersistenceScheduler") Scheduler scheduler,
                                                  @Qualifier("newAiClock") Clock clock,
                                                  @Value("${arte.ai-new.automation.agent-enabled:false}") boolean agentEnabled) {
        return new DefaultAutomationRuntime(store, authorization, bindings, catalog, actions, receipts, events, control, scheduler, clock,
                properties.limits().maximumTimeout(), agentEnabled);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new.automation", name = "agent-enabled", havingValue = "true")
    AgentRuntime newAiAgentRuntime(DefaultAutomationRuntime workflow) {
        return workflow::startAgent;
    }
}
