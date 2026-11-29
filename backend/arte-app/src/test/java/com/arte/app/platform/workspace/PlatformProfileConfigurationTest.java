package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.DirectoryCursorProperties;
import com.arte.app.platform.persistence.PlatformOutboxProperties;
import com.arte.app.platform.persistence.PlatformRedisProperties;
import com.arte.app.web.controller.platform.WorkspaceAccessController;
import com.arte.app.web.controller.platform.WorkspaceController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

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
        runner.withPropertyValues("arte.platform.workspace.enabled=false")
                .withUserConfiguration(PlatformWorkspaceConfiguration.class, WorkspaceController.class, WorkspaceAccessController.class)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getEnvironment().getPropertySources().stream()
                            .anyMatch(source -> source.getName().contains("platform/config/application.properties")));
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
    void bindsTransactionCursorAndOutboxSettings() {
        runner.withUserConfiguration(BindingConfiguration.class)
                .withPropertyValues("arte.platform.workspace.enabled=true")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(15, context.getEnvironment().getProperty("arte.platform.transaction.timeout-seconds", Integer.class));
                    assertEquals(Duration.ofMinutes(10), context.getBean(DirectoryCursorProperties.class).ttl());
                    assertEquals("arte:platform:", context.getBean(PlatformRedisProperties.class).keyPrefix());
                    var outbox = context.getBean(PlatformOutboxProperties.class);
                    assertEquals(50, outbox.batchSize());
                    assertEquals(Duration.ofSeconds(30), outbox.lease());
                    assertEquals(Duration.ofSeconds(1), outbox.pollInterval());
                    assertEquals(Duration.ofSeconds(5), outbox.retryDelay());
                    assertTrue(context.getBean(PlatformWorkspaceProperties.class).enabled());
                    assertNull(context.getEnvironment().getProperty("arte.platform.workspace.personal-policy.creation-types"));
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({PlatformWorkspaceProperties.class, DirectoryCursorProperties.class,
            PlatformRedisProperties.class, PlatformOutboxProperties.class})
    static class BindingConfiguration {
    }
}
