package com.arte.app.platform.identity;

import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.app.config.R2dbcTransactionConfiguration;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.PlatformTransactionManager;

import static org.junit.jupiter.api.Assertions.*;

class PlatformIdentityConfigurationTest {

    @Test
    void identityAssemblesWithTheAppConnectionFactoryWithoutReplacingTheManager() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(R2dbcAutoConfiguration.class, R2dbcTransactionManagerAutoConfiguration.class))
                .withUserConfiguration(R2dbcTransactionConfiguration.class, R2dbcRbacIdentityService.class)
                .withPropertyValues("spring.r2dbc.url=r2dbc:h2:mem:///identityConfiguration")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(1, context.getBeansOfType(R2dbcRbacIdentityService.class).size());
                    assertEquals(1, context.getBeansOfType(PublicTransactionRunner.class).size());
                    assertEquals(1, context.getBeansOfType(R2dbcTransactionManager.class).size());
                    var source = context.getBean(ConnectionFactory.class);
                    assertSame(source, context.getBean(R2dbcTransactionManager.class).getConnectionFactory());
                    assertSame(source, context.getBean(DatabaseClient.class).getConnectionFactory());
                    assertTrue(context.getBeansOfType(ExecutionAuthorizationResolver.class).isEmpty());
                    assertTrue(context.getBeansOfType(PlatformTransactionManager.class).isEmpty());
                });
    }
}
