package com.arte.app.platform.persistence;

import com.arte.app.api.platform.OutboxDeliveryService;
import com.arte.app.config.R2dbcTransactionConfiguration;
import com.arte.core.api.workspace.WorkspaceService;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class PlatformPersistenceConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(R2dbcAutoConfiguration.class, R2dbcTransactionManagerAutoConfiguration.class))
            .withUserConfiguration(PlatformPersistenceConfiguration.class, R2dbcTransactionConfiguration.class,
                    R2dbcCommandReceiptStore.class, R2dbcPublicOutboxStore.class)
            .withPropertyValues("spring.r2dbc.url=r2dbc:h2:mem:///persistenceConfiguration")
            .withBean(RedissonClient.class, () -> mock(RedissonClient.class));

    @Test
    void infrastructureUsesASingleConnectionFactoryAndAssemblesReactiveStores() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            var factory = context.getBean(ConnectionFactory.class);
            assertEquals(1, context.getBeansOfType(R2dbcTransactionManager.class).size());
            assertSame(factory, context.getBean(R2dbcTransactionManager.class).getConnectionFactory());
            assertSame(factory, context.getBean(DatabaseClient.class).getConnectionFactory());
            assertEquals(1, context.getBeansOfType(PublicTransactionRunner.class).size());
            assertEquals(1, context.getBeansOfType(R2dbcCommandReceiptStore.class).size());
            assertEquals(1, context.getBeansOfType(WorkspaceCursorStore.class).size());
            assertSame(context.getBean(PublicOutboxStore.class), context.getBean(OutboxDeliveryService.class));
            assertTrue(context.getBeansOfType(PlatformTransactionManager.class).isEmpty());
            assertTrue(context.getBeansOfType(RedisOutboxPublisher.class).isEmpty());
            assertTrue(context.getBeansOfType(WorkspaceService.class).isEmpty());
        });
    }

    @Test
    void rejectsInvalidOutboxCursorAndTransactionSettings() {
        for (String property : List.of("arte.platform.outbox.batch-size=101",
                "arte.platform.outbox.lease=4s", "arte.platform.directory-cursor.ttl=0s",
                "arte.platform.transaction.timeout-seconds=0")) {
            runner.withPropertyValues(property).run(context -> assertNotNull(context.getStartupFailure(), property));
        }
    }
}
