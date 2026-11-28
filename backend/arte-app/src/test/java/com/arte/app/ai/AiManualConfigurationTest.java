package com.arte.app.ai;

import com.alibaba.druid.pool.DruidDataSource;
import com.arte.ai.api.entry.ChatService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.execution.DefaultInvocationCoordinator;
import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.config.*;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.app.platform.identity.PlatformIdentityConfiguration;
import com.arte.app.platform.identity.RbacAccountMapperConfiguration;
import com.arte.app.platform.identity.RbacAccountReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证手动联调容器可以独立装配，并绑定物理连接池；不访问数据库或模型。
 */
class AiManualConfigurationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void assemblesAndBindsPhysicalPoolWithoutBootDataSourceAutoConfiguration(boolean identityEnabled) throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            // 示例 profile 同样只有 bindings 的构建参数，没有运行资源中的嵌套 capability。
            AiManualIT.loadConfiguration(context, new FileSystemResource("../profile/app.properties.example"));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test-only", Map.of(
                    "arte.ai.enabled", "true",
                    "arte.ai-generation.enabled", "true",
                    "arte.ai-execution.enabled", "true",
                    "arte.ai-execution.worker-enabled", "false",
                    "spring.datasource.druid.app.url", "jdbc:mysql://127.0.0.1:1/no_connection_expected",
                    "spring.datasource.druid.app.username", "test-user",
                    "spring.datasource.druid.app.password", "test-password",
                    "spring.datasource.druid.app.initial-size", "0",
                    "spring.datasource.druid.app.max-active", "3")));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("identity-test",
                    Map.of("arte.platform.identity.enabled", identityEnabled, "arte.platform.identity.legacy-user-id-ceiling", "0",
                            "arte.ai-chat-command.gate-enabled", "false",
                            "arte.ai-events.transport", "LOCAL")));
            context.registerBean("testCredentialResolver", ConnectionCredentialResolver.class,
                    () -> (secret, execution) -> Mono.error(new AssertionError("Assembly must not read credentials")));
            context.register(AiManualIT.PhysicalDataSourceConfiguration.class,
                    PlatformIdentityConfiguration.class, RbacAccountReader.class, RbacAccountMapperConfiguration.class,
                    AiAdmissionConfiguration.class, com.arte.ai.testing.AiStorageFixtureConfiguration.class, AiGenerationConfiguration.class, AiExecutionConfiguration.class);
            context.registerBean(com.arte.ai.spi.auth.AiControlConfigurationSource.class, () -> org.mockito.Mockito.mock(com.arte.ai.spi.auth.AiControlConfigurationSource.class));
            context.registerBean(ExecutionAuthorizationResolver.class, () -> org.mockito.Mockito.mock(ExecutionAuthorizationResolver.class));
            context.refresh();

            assertTrue(context.getBeansOfType(DataSourceProperties.class).isEmpty());
            var pool = context.getBean("appDataSource", DruidDataSource.class);
            assertEquals(DruidDataSource.class, pool.getClass());
            assertEquals("jdbc:mysql://127.0.0.1:1/no_connection_expected", pool.getUrl());
            assertEquals("test-user", pool.getUsername());
            assertEquals("test-password", pool.getPassword());
            assertEquals(3, pool.getMaxActive());
            assertFalse(pool.isInited(), "Assembly must not initialize database connections");
            assertEquals(0, pool.getCreateCount());
            assertNotNull(context.getBean(ChatService.class));
            assertNotNull(context.getBean(ExecutionAuthorizationResolver.class));
            assertInstanceOf(DefaultInvocationCoordinator.class, context.getBean(InvocationCoordinator.class));
            assertEquals("ARTE_DEEPSEEK_API_KEY", context.getBean(AiGenerationProperties.class)
                    .secrets().getFirst().environmentVariable());
            var properties = context.getBean(AiProperties.class);
            assertFalse(context.getBean(InvocationDispatchWorker.class).isRunning());
        }
    }

    @Test
    void localProfileOnlySuppliesPhysicalDataSourceAndCannotOverrideAiListsOrStartWorker() throws Exception {
        var profile = """
                spring.datasource.druid.app.url=jdbc:mysql://127.0.0.1:1/local_test
                arte.ai.bindings[0].remote-operation=must-not-override-runtime
                arte.ai-execution.worker-enabled=true
                """;
        try (var context = new AnnotationConfigApplicationContext()) {
            AiManualIT.loadConfiguration(context, new ByteArrayResource(profile.getBytes(StandardCharsets.UTF_8)));
            var local = context.getEnvironment().getPropertySources().get("local-data-source");
            assertNotNull(local);
            assertEquals("jdbc:mysql://127.0.0.1:1/local_test", local.getProperty("spring.datasource.druid.app.url"));
            assertNull(local.getProperty("arte.ai.bindings[0].remote-operation"));
            assertNull(context.getEnvironment().getProperty("arte.ai.bindings[0].remote-operation"));
            assertNull(context.getEnvironment().getProperty("arte.ai.bindings[0].capability.definition.type"));
            assertEquals("false", context.getEnvironment().getProperty("arte.ai-execution.worker-enabled"));
        }
    }
}
