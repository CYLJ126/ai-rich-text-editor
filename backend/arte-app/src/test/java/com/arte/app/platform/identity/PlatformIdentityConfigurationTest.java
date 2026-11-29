package com.arte.app.platform.identity;

import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.core.spi.platform.IdentityProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;

class PlatformIdentityConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Database.class, PlatformIdentityConfiguration.class);

    @Test
    void identityAssemblesWithoutConfigurationOrReplacingTransactionManager() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertInstanceOf(RbacIdentityProvider.class, context.getBean(IdentityProvider.class));
            assertTrue(context.getBeansOfType(ExecutionAuthorizationResolver.class).isEmpty());
            assertTrue(context.getBeansOfType(org.springframework.transaction.PlatformTransactionManager.class).isEmpty());
        });
    }

    @Configuration(proxyBeanMethods = false)
    @Import({RbacAccountReader.class, RbacAccountTestConfiguration.class})
    static class Database {
        @Bean(name = "appDataSource")
        DataSource source() {
            return new DriverManagerDataSource("jdbc:h2:mem:identityConfiguration", "sa", "");
        }
    }

}
