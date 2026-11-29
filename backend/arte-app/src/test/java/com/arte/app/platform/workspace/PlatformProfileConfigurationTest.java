package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformPersistenceConfiguration;
import com.arte.app.platform.persistence.PlatformPersistenceProperties;
import com.arte.app.web.controller.platform.WorkspaceAccessController;
import com.arte.app.web.controller.platform.WorkspaceController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the Maven-filtered runtime file through the application's real config import.
 */
class PlatformProfileConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            // Test resources also contain application.yml; select the filtered production file explicitly.
            .withPropertyValues("spring.config.location=" + PlatformWorkspaceConfiguration.class.getProtectionDomain()
                    .getCodeSource().getLocation().toExternalForm() + "application.yml");

    @Test
    void disabledWorkspaceImportsConfigurationWithoutRequiringDatabase() {
        runner.withPropertyValues("arte.platform.persistence.enabled=false",
                        "arte.platform.workspace.enabled=false")
                .withUserConfiguration(PlatformPersistenceConfiguration.class,
                        PlatformWorkspaceConfiguration.class, WorkspaceController.class, WorkspaceAccessController.class)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getEnvironment().getPropertySources().stream()
                            .anyMatch(source -> source.getName().contains("platform/config/application.properties")));
                    assertNotNull(context.getEnvironment().getProperty("arte.platform.persistence.workers", Integer.class));
                    assertTrue(context.getBeansOfType(WorkspaceController.class).isEmpty());
                });
    }

    @Test
    void importsTheAiActionSwitchFromTheFilteredPlatformConfiguration() {
        runner.run(context -> {
            var source = context.getEnvironment().getPropertySources().stream()
                    .filter(value -> value.getName().contains("platform/config/application.properties"))
                    .findFirst().orElseThrow();
            var enabled = source.getProperty("arte.ai-action.enabled");
            assertTrue("true".equals(enabled) || "false".equals(enabled));
        });
    }

    @Test
    void bindsPersistenceLimitsAndWorkspaceSwitch() {
        runner.withUserConfiguration(BindingConfiguration.class)
                .withPropertyValues("arte.platform.persistence.enabled=true", "arte.platform.workspace.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var persistence = context.getBean(PlatformPersistenceProperties.class);
                    assertTrue(persistence.workers() > 0);
                    assertTrue(persistence.transactionTimeoutSeconds() >= persistence.queryTimeoutSeconds());
                    assertFalse(persistence.cursorTtl().isNegative());
                    assertTrue(context.getBean(PlatformWorkspaceProperties.class).enabled());
                    assertNull(context.getEnvironment().getProperty("arte.platform.workspace.personal-policy.creation-types"));
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({PlatformPersistenceProperties.class,
            PlatformWorkspaceProperties.class})
    static class BindingConfiguration {
    }
}
