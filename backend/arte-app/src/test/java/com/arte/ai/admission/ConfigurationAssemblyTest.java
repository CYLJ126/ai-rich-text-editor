package com.arte.ai.admission;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.api.entry.ChatService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.control.BudgetAccountQueryService;
import com.arte.ai.application.control.ChatConfigurationQueryService;
import com.arte.ai.config.AiAdmissionConfiguration;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.testing.TestSources;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.controller.AiBudgetController;
import com.arte.ai.web.controller.AiConfigurationController;
import com.arte.app.platform.persistence.AiReactiveTestStorageConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.AbstractDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 Spring 属性绑定、默认关闭、Bean 名隔离、物理数据源选择及启动零 SQL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
public class ConfigurationAssemblyTest {
    private static DataSource forbidden(String name) {
        return new AbstractDataSource() {
            public Connection getConnection() {
                throw new AssertionError("Startup must not access " + name);
            }

            public Connection getConnection(String username, String password) {
                return getConnection();
            }
        };
    }

    @Test
    public void disabledConfigurationRequiresNoDataSourceOrGrantsAndAddsNoRuntimeBeans() {
        try (var context = new AnnotationConfigApplicationContext()) {
            NoSqlAssemblyDatabase.install(context);
            context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class, com.arte.ai.config.AiToolConfiguration.class,
                    AiHttpContext.class, AiBudgetController.class, AiConfigurationController.class);
            TestSources.install(context);
            context.refresh();
            assertTrue(context.getBeansOfType(ChatService.class).isEmpty());
            assertTrue(context.getBeansOfType(com.arte.ai.spi.persistence.GenerationAdmissionStore.class).isEmpty());
            assertTrue(context.getBeansOfType(com.arte.ai.spi.persistence.ToolCatalogStore.class).isEmpty());
            assertTrue(context.getBeansOfType(com.arte.ai.spi.persistence.ToolReleaseStore.class).isEmpty());
            assertTrue(context.getBeansOfType(com.arte.ai.application.tool.discovery.StaticToolDiscovery.class).isEmpty());
            assertTrue(context.getBeansOfType(BudgetAccountQueryService.class).isEmpty());
            assertTrue(context.getBeansOfType(AiBudgetController.class).isEmpty());
            assertTrue(context.getBeansOfType(ChatConfigurationQueryService.class).isEmpty());
            assertTrue(context.getBeansOfType(AiConfigurationController.class).isEmpty());
            assertFalse(context.containsBean("aiPersistenceScheduler"));
        }
    }

    @Test
    public void enabledConfigurationBindsDeploymentParametersAndStartsWithoutDdlAccountsOrModelClients() {
        try (var context = new AnnotationConfigApplicationContext()) {
            var values = new LinkedHashMap<String, Object>();
            flatten("arte.ai", AdmissionFixture.properties(), values);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("ai-test", values));
            context.registerBean("appDataSource", DataSource.class, () -> forbidden("physical app datasource"));
            context.registerBean("chatService", String.class, () -> "existing-bean");
            NoSqlAssemblyDatabase.install(context);
            context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class, com.arte.ai.config.AiToolConfiguration.class,
                    AiHttpContext.class, AiBudgetController.class, AiConfigurationController.class);
            TestSources.install(context);
            context.refresh();
            assertEquals(AdmissionFixture.properties().deployment(), context.getBean(AiProperties.class));
            assertEquals("existing-bean", context.getBean("chatService"));
            assertNotNull(context.getBean("aiChatService", ChatService.class));
            assertNotNull(context.getBean(CapabilityCatalog.class));
            assertNotNull(context.getBean(BindingManager.class));
            assertNotNull(context.getBean(ConnectionManager.class));
            assertNotNull(context.getBean(InvocationCoordinator.class));
            assertTrue(context.getBeansOfType(com.arte.ai.spi.persistence.ToolCatalogStore.class).isEmpty());
            assertTrue(context.getBeansOfType(com.arte.ai.spi.persistence.ToolReleaseStore.class).isEmpty());
            assertTrue(context.getBeansOfType(com.arte.ai.application.tool.discovery.StaticToolDiscovery.class).isEmpty());
            assertNotNull(context.getBean(BudgetAccountQueryService.class));
            assertEquals(1, context.getBeansOfType(com.arte.ai.spi.control.PublishedAiCatalog.class).size());
            assertEquals(1, context.getBeansOfType(com.arte.ai.spi.control.BudgetDefinitionProvider.class).size());
            assertEquals(1, context.getBeansOfType(com.arte.ai.spi.control.AiResourceEntitlementService.class).size());
            assertEquals(1, context.getBeansOfType(com.arte.ai.spi.control.AiExecutionPolicyProvider.class).size());
            assertEquals(1, context.getBeansOfType(com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard.class).size());
            assertNotNull(context.getBean(AiBudgetController.class));
            assertNotNull(context.getBean(ChatConfigurationQueryService.class));
            assertNotNull(context.getBean(AiConfigurationController.class));
            assertTrue(context.getBeansOfType(ModelGateway.class).isEmpty());
        }
    }

    @Test
    public void automationSwitchesBindWithStrictAdmissionConfiguration() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("automation", Map.of(
                    "arte.ai.enabled", "true",
                    "arte.ai.release-ref", "release-v1",
                    "arte.ai.automation.enabled", "true",
                    "arte.ai.automation.agent-enabled", "true")));
            context.registerBean("appDataSource", DataSource.class, () -> forbidden("automation datasource"));
            NoSqlAssemblyDatabase.install(context);
            context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class);
            TestSources.install(context);
            context.refresh();
            AiProperties.Automation automation = context.getBean(AiProperties.class).automation();
            assertTrue(automation.enabled());
            assertTrue(automation.agentEnabled());
        }
    }

    @Test
    public void fixedGenerationConfigurationDoesNotSilentlyAcceptNewTargetFields() {
        try (var context = new AnnotationConfigApplicationContext()) {
            var values = new LinkedHashMap<String, Object>();
            flatten("arte.ai", AdmissionFixture.properties(), values);
            values.put("arte.ai.bindings[0].target.kind", "REMOTE");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("unsupported-target", values));
            context.registerBean("appDataSource", DataSource.class, () -> forbidden("strict target configuration"));
            NoSqlAssemblyDatabase.install(context);
            context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class);
            assertThrows(org.springframework.beans.BeansException.class, context::refresh);
        }
    }

    @Test
    public void removedDeploymentPropertiesFailStrictBinding() {
        var removed = Map.of(
                "arte.ai.conversation-metadata-backfill.enabled", "true",
                "arte.ai.persistence.threads", "4",
                "arte.ai.persistence.queued-tasks", "256");
        for (var property : removed.entrySet()) {
            try (var context = new AnnotationConfigApplicationContext()) {
                var values = new LinkedHashMap<String, Object>();
                flatten("arte.ai", AdmissionFixture.properties(), values);
                values.put(property.getKey(), property.getValue());
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("removed-deployment-property", values));
                context.registerBean("appDataSource", DataSource.class, () -> forbidden("invalid configuration datasource"));
                NoSqlAssemblyDatabase.install(context);
                context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class);
                TestSources.install(context);
                var error = assertThrows(org.springframework.beans.BeansException.class, context::refresh);
                assertTrue(error.getMostSpecificCause() instanceof
                        org.springframework.boot.context.properties.bind.UnboundConfigurationPropertiesException);
                assertTrue(error.getMostSpecificCause().getMessage().contains(property.getKey()));
            }
        }
    }

    @Test
    public void optedInButIncompleteConfigurationFailsInsteadOfPretendingReady() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("incomplete", Map.of("arte.ai.enabled", "true")));
            NoSqlAssemblyDatabase.install(context);
            context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class);
            assertThrows(org.springframework.beans.BeansException.class, context::refresh);
        }
    }

    @Test
    public void documentedYamlExampleBindsAndStartsWithoutOpeningConnections() throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            var sources = new YamlPropertySourceLoader().load("example",
                    new FileSystemResource("../arte-ai/examples/ai-admission.yml"));
            sources.forEach(source -> context.getEnvironment().getPropertySources().addFirst(source));
            context.registerBean("appDataSource", DataSource.class, () -> forbidden("example datasource"));
            NoSqlAssemblyDatabase.install(context);
            context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class);
            TestSources.install(context);
            context.refresh();
            AiProperties properties = context.getBean(AiProperties.class);
            assertEquals("example-release-v1", properties.releaseRef());
            assertEquals(java.time.Duration.ofMinutes(15), properties.limits().snapshotRetention());
            assertFalse(properties.automation().enabled());
            assertFalse(properties.automation().agentEnabled());
            assertNotNull(context.getBean(ChatService.class));
        }
    }

    static void flatten(String prefix, Object value, Map<String, Object> result) {
        if (value instanceof TestAiConfiguration data) value = data.deployment();
        if (value == null) {
            return;
        }
        if (value instanceof ResolvedBinding binding) {
            // 固定生成配置保持旧六字段格式，不能把新目标的 Java 结构当作已开放的配置格式。
            flatten(prefix + ".definition", binding.definition(), result);
            flatten(prefix + ".capability", binding.capability(), result);
            flatten(prefix + ".connection", binding.connection(), result);
            flatten(prefix + ".remote-operation", binding.remoteOperation(), result);
            flatten(prefix + ".context-window-tokens", binding.contextWindowTokens(), result);
            flatten(prefix + ".rate", binding.rate(), result);
        } else if (value instanceof Collection<?> collection) {
            int index = 0;
            for (var item : collection) {
                flatten(prefix + "[" + index++ + "]", item, result);
            }
        } else if (value.getClass().isRecord()) {
            for (var component : value.getClass().getRecordComponents()) {
                var name = component.getName().replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
                try {
                    flatten(prefix + "." + name, component.getAccessor().invoke(value), result);
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            }
        } else {
            result.put(prefix, value instanceof Enum<?> item ? item.name() : value.toString());
        }
    }
}
