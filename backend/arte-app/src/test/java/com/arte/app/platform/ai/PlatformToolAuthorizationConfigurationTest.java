package com.arte.app.platform.ai;

import com.arte.ai.spi.auth.ToolInvocationAccess;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.r2dbc.core.DatabaseClient;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PlatformToolAuthorizationConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(PlatformToolManagementConfiguration.class, PlatformToolInvocationConfiguration.class,
                    R2dbcToolUseAuthorization.class)
            .withBean("aiClock", Clock.class, Clock::systemUTC)
            .withPropertyValues("arte.ai.enabled=true", "arte.ai-tool.enabled=true", "arte.ai-execution.enabled=true",
                    "arte.platform.identity.enabled=true", "arte.platform.identity.legacy-user-id-ceiling=0",
                    "arte.platform.persistence.enabled=true", "arte.platform.workspace.enabled=true");

    @Test
    void enabledToolAuthorizationUsesTheSharedReactiveAuthority() {
        context.withBean(DatabaseClient.class, () -> mock(DatabaseClient.class))
                .withBean(PublicTransactionRunner.class, () -> mock(PublicTransactionRunner.class))
                .withBean(R2dbcRbacIdentityService.class, () -> mock(R2dbcRbacIdentityService.class))
                .withBean(PlatformJson.class, PlatformJson::new)
                .run(started -> {
                    assertThat(started.getBean(PlatformToolManagementAccess.class)).isInstanceOf(R2dbcToolManagementAccess.class);
                    assertThat(started.getBean(ToolInvocationAccess.class)).isInstanceOf(PlatformToolInvocationAccess.class);
                    assertThat(started).doesNotHaveBean(javax.sql.DataSource.class);
                });
    }

    @Test
    void missingReactiveAuthorityFailsStartup() {
        context.run(failed -> assertThat(failed.getStartupFailure()).hasRootCauseInstanceOf(org.springframework.beans.factory.NoSuchBeanDefinitionException.class)
                .hasStackTraceContaining("org.springframework.r2dbc.core.DatabaseClient"));
    }
}
