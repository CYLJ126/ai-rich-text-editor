package com.arte.app.ai;

import com.arte.ai.web.controller.*;
import com.arte.app.AIRichTextEditorApplication;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 验证真实启动类的扫描范围与开关条件；不启动数据库、Worker 或模型调用。
 */
public class AiWebScanningTest {

    private Set<String> discoverControllers(boolean enabled) {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("web-scan-test", Map.of(
                "arte.ai.enabled", enabled)));
        var scanner = new ClassPathScanningCandidateComponentProvider(false, environment);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        var controllers = new HashSet<String>();
        var packages = AIRichTextEditorApplication.class.getAnnotation(ComponentScan.class).basePackages();
        for (var basePackage : packages) {
            for (var candidate : scanner.findCandidateComponents(basePackage)) {
                var name = candidate.getBeanClassName();
                if (name != null && name.startsWith("com.arte.ai.web.controller.")) {
                    controllers.add(name);
                }
            }
        }
        return controllers;
    }

    @Test
    public void applicationScanDiscoversAllEnabledAiControllers() {
        assertEquals(Set.of(AiConversationController.class.getName(), AiChatController.class.getName(),
                        AiBudgetController.class.getName(), AiInvocationController.class.getName(),
                        AiConfigurationController.class.getName(), AiReconciliationController.class.getName(),
                        AiToolInvocationController.class.getName(), AiToolObservationController.class.getName(),
                        AiToolController.class.getName(), AiToolChatController.class.getName(), AiToolChatCommandController.class.getName(),
                        AiToolApprovalController.class.getName(), AiToolSubmissionController.class.getName(), AiToolReconciliationController.class.getName(),
                        AiActionConfigurationController.class.getName(), AiActionTemplateTrialController.class.getName(),
                        AiConversationSearchController.class.getName(), AiChatCommandController.class.getName()),
                discoverControllers(true));
    }

    @Test
    public void disabledAiDoesNotExposeControllers() {
        assertEquals(Set.of(), discoverControllers(false));
    }

}
