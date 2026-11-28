package com.arte.ai.admission;

import com.arte.app.platform.persistence.AiReactiveTestStorageConfiguration;

import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.execution.DefaultInvocationCoordinator;
import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.config.AiAdmissionConfiguration;
import com.arte.ai.config.AiExecutionConfiguration;
import com.arte.ai.config.AiGenerationConfiguration;
import com.arte.ai.testing.TestSources;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.AbstractDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 启用执行但未启用 Worker 时，Spring 装配必须保持启动零 SQL／零模型交互。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 16:14 ✾
 */
public class ExecutionAssemblyTest {
    private AnnotationConfigApplicationContext context(boolean example) throws Exception {
        var context = new AnnotationConfigApplicationContext();
        if (example) {
            new YamlPropertySourceLoader().load("generation-example", new FileSystemResource("../arte-ai/examples/ai-generation.yml"))
                    .forEach(source -> context.getEnvironment().getPropertySources().addLast(source));
            context.registerBean("appDataSource", DataSource.class, () -> new AbstractDataSource() {
                @Override
                public Connection getConnection() {
                    throw new AssertionError("Assembly must not access the database");
                }

                @Override
                public Connection getConnection(String name, String password) {
                    return getConnection();
                }
            });
        }
        return context;
    }

    private void refresh(AnnotationConfigApplicationContext context) {
        NoSqlAssemblyDatabase.install(context);
        context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class, AiGenerationConfiguration.class, AiExecutionConfiguration.class);
        TestSources.install(context);
        context.refresh();
    }

    @Test
    public void defaultDisabledCreatesNoWorkerOrReadService() throws Exception {
        try (var context = context(false)) {
            refresh(context);
            assertTrue(context.getBeansOfType(InvocationDispatchWorker.class).isEmpty());
            assertTrue(context.getBeansOfType(ExecutionEventService.class).isEmpty());
        }
    }

    @Test
    public void explicitlyEnabledExecutionAssemblesWithoutAutomaticallyPolling() throws Exception {
        try (var context = context(true)) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("execution",
                    Map.of("arte.ai-execution.enabled", "true")));
            refresh(context);
            assertEquals(1, context.getBeansOfType(InvocationCoordinator.class).size());
            assertTrue(context.getBean(InvocationCoordinator.class) instanceof DefaultInvocationCoordinator);
            assertNotNull(context.getBean(ExecutionControl.class));
            assertNotNull(context.getBean(ExecutionEventService.class));
            var worker = context.getBean(InvocationDispatchWorker.class);
            assertFalse(worker.isRunning());
            assertFalse(worker.isAutoStartup());
        }
    }

    @Test
    public void enabledExecutionWithoutGatewayFailsRatherThanKeepingAnAdmissionOnlyCoordinator() throws Exception {
        try (var context = context(true)) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("execution",
                    Map.of("arte.ai-execution.enabled", "true", "arte.ai-generation.enabled", "false")));
            assertThrows(org.springframework.beans.BeansException.class, () -> refresh(context));
        }
    }

    @Test
    public void invalidLeaseAndUnknownExecutionOptionFailStrictly() throws Exception {
        try (var context = context(true)) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("bad-execution",
                    Map.of("arte.ai-execution.enabled", "true", "arte.ai-execution.attempt-lease", "1s")));
            assertThrows(org.springframework.beans.BeansException.class, () -> refresh(context));
        }
        try (var context = context(true)) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("typo",
                    Map.of("arte.ai-execution.enabled", "true", "arte.ai-execution.max-retries", "3")));
            assertThrows(org.springframework.beans.BeansException.class, () -> refresh(context));
        }
    }

    @Test
    public void redisTransportWithoutExistingClientFailsClearly() throws Exception {
        try (var context = context(true)) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("events",
                    Map.of("arte.ai-execution.enabled", "true", "arte.ai-events.transport", "redis")));
            var error = assertThrows(org.springframework.beans.BeansException.class, () -> refresh(context));
            assertTrue(error.getMessage().contains("RedissonClient"), error.getMessage());
        }
    }

    @Test
    public void notificationOptionsRejectTyposAndUnboundedTimeouts() {
        assertThrows(IllegalArgumentException.class, () -> new com.arte.ai.config.AiEventProperties(null, " ", null));
        assertThrows(IllegalArgumentException.class, () -> new com.arte.ai.config.AiEventProperties(null, null, java.time.Duration.ofMinutes(1)));
    }

    @Test
    public void redisHttpOnlyNodeAutomaticallySubscribesWithoutDatabaseAccess() throws Exception {
        String address = System.getProperty("arte.ai.test.redis-address");
        org.junit.jupiter.api.Assumptions.assumeTrue(address != null && address.startsWith("redis://127.0.0.1:"), "Use an isolated local test Redis");
        var redisConfig = new org.redisson.config.Config();
        redisConfig.useSingleServer().setAddress(address).setConnectionMinimumIdleSize(1).setConnectionPoolSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1).setSubscriptionConnectionPoolSize(2);
        var client = org.redisson.Redisson.create(redisConfig);
        try (var context = context(true)) {
            context.registerBean(org.redisson.api.RedissonClient.class, () -> client);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("events",
                    Map.of("arte.ai-execution.enabled", "true", "arte.ai-execution.worker-enabled", "false",
                            "arte.ai-events.transport", "redis", "arte.ai-events.channel", "arte-test:" + java.util.UUID.randomUUID())));
            refresh(context);
            var bus = context.getBean(com.arte.ai.application.execution.RedisExecutionEventBroadcast.class);
            long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!bus.isReady() && System.nanoTime() < end) {
                Thread.sleep(10);
            }
            assertTrue(bus.isRunning());
            assertTrue(bus.isReady());
            assertFalse(context.getBean(InvocationDispatchWorker.class).isRunning());
            assertFalse(context.getBean(com.arte.ai.application.execution.ExecutionEventPublisher.class).isRunning());
        } finally {
            client.shutdown();
        }
    }

}
