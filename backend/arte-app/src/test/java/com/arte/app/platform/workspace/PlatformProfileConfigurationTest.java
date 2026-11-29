package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.DirectoryCursorProperties;
import com.arte.app.platform.persistence.PlatformOutboxProperties;
import com.arte.app.platform.persistence.PlatformRedisProperties;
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
    void importsOnlyTheGlobalAiSwitch() {
        runner.run(context -> {
            var source = context.getEnvironment().getPropertySources().stream()
                    .filter(value -> value.getName().contains("ai/config/application.properties"))
                    .findFirst().orElseThrow();
            var enabled = source.getProperty("arte.ai.enabled");
            assertTrue("true".equals(enabled) || "false".equals(enabled));
            assertNull(context.getEnvironment().getProperty("arte.ai-action.enabled"));
        });
    }

    @Test
    void bindsDirectoryTransactionCursorAndOutboxSettings() {
        runner.withUserConfiguration(BindingConfiguration.class)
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
                    assertEquals(com.arte.core.pojo.workspace.WorkspaceBrowseBudget.defaults(),
                            context.getBean(WorkspaceDirectoryProperties.class).budget());
                    assertNull(context.getEnvironment().getProperty("arte.platform.workspace.personal-policy.creation-types"));
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({WorkspaceDirectoryProperties.class, DirectoryCursorProperties.class,
            PlatformRedisProperties.class, PlatformOutboxProperties.class})
    static class BindingConfiguration {
    }
}
