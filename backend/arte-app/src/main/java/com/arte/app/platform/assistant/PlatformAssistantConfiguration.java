package com.arte.app.platform.assistant;

import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.execution.InvocationCoordinator;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.context.TextContextService;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.config.NewAiProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 组装使用 R2DBC 持久化助手试用和受理证据的业务入口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/7 00:09 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-assistant.enabled", "platform.identity.enabled",
        "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public class PlatformAssistantConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-execution", name = "enabled", havingValue = "true")
    AssistantTrialService assistantTrialService(R2dbcAssistantTrialStore store, TextContextService contexts,
                                                BindingManager bindings, InvocationCoordinator coordinator,
                                                AdmissionAuthorization authorization, NewAiProperties properties,
                                                NewAiExecutionProperties execution) {
        return new AssistantTrialService(store, contexts, bindings, coordinator, authorization, properties, execution);
    }
}
