package com.arte.ai.admission;

import com.arte.ai.api.entry.ChatService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.entry.ChatCommandService.ReactiveChatStore;
import com.arte.ai.application.execution.DefaultInvocationCoordinator;
import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.config.*;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.app.platform.persistence.AiReactiveTestStorageConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.AbstractDataSource;
import reactor.core.publisher.Mono;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 Maven 参数实际进入运行时配置，完整示例可绑定；不访问数据库、凭据值或模型。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 19:35 ✾
 */
public class ProfileConfigurationTest {
    private static final String RESOURCE = "ai/config/application.properties";

    private void verifyAssembly(List<PropertySource<?>> sources) {
        try (var context = new AnnotationConfigApplicationContext()) {
            sources.forEach(source -> context.getEnvironment().getPropertySources().addLast(source));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("manual-test",
                    Map.of("arte.ai-events.transport", "local")));
            context.registerBean("appDataSource", DataSource.class, () -> new AbstractDataSource() {
                @Override
                public Connection getConnection() {
                    throw new AssertionError("Configuration must not access database");
                }

                @Override
                public Connection getConnection(String username, String password) {
                    return getConnection();
                }
            });
            context.registerBean("testCredentialResolver", ConnectionCredentialResolver.class, () -> (secret, execution) ->
                    Mono.error(new AssertionError("Configuration must not read credential values")));
            AtomicBoolean schemaChecked = new AtomicBoolean();
            ReactiveChatStore chatCommands = (ReactiveChatStore) Proxy.newProxyInstance(
                    ReactiveChatStore.class.getClassLoader(), new Class<?>[]{ReactiveChatStore.class}, (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            return switch (method.getName()) {
                                case "equals" -> proxy == args[0];
                                case "hashCode" -> System.identityHashCode(proxy);
                                default -> "ReactiveChatStore fixture";
                            };
                        }
                        assertEquals("verifySchema", method.getName(), "Unexpected database call during assembly");
                        return Mono.fromRunnable(() -> schemaChecked.set(true));
                    });
            context.registerBean(ReactiveChatStore.class, () -> chatCommands, bean -> bean.setPrimary(true));
            context.addBeanFactoryPostProcessor(factory -> factory.getBeanDefinition(
                    com.arte.app.platform.ai.R2dbcConversationStateStore.class.getName()).setPrimary(false));
            NoSqlAssemblyDatabase.install(context);
            context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class, AiGenerationConfiguration.class, AiExecutionConfiguration.class);
            com.arte.ai.testing.TestSources.install(context);
            context.refresh();
            assertTrue(schemaChecked.get());
            assertNotNull(context.getBean(ChatService.class));
            assertTrue(context.getBean(InvocationCoordinator.class) instanceof DefaultInvocationCoordinator);
            assertNotNull(context.getBean(AiProperties.class).limits());
            assertTrue(context.getBean(InvocationDispatchWorker.class).isRunning());
            var execution = context.getBean(AiExecutionProperties.class);
            assertTrue(execution.dispatchLimits().enabled());
            assertTrue(execution.scheduling().enabled());
            assertEquals(execution.scheduling().slots().total(), execution.concurrency());
            assertEquals(16, execution.dispatchLimits().globalConcurrency());
            assertEquals(3, execution.retry().maxAttempts());
        }
    }

    @Test
    public void mavenFilteredProfileConfigurationIsCompleteAndCanAssemble() throws Exception {
        var resource = new ClassPathResource(RESOURCE);
        var text = resource.getContentAsString(StandardCharsets.UTF_8);
        assertFalse(text.contains("@arte.ai"), "Unresolved Maven profile parameters");
        assertFalse(text.contains("arte.ai-generation."));
        verifyAssembly(new PropertiesPropertySourceLoader().load("filtered-profile", resource));
    }

    @Test
    public void checkedInExampleProvidesAllTemplateParametersAndBinds() throws Exception {
        var parameters = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("../profile/common.properties"), StandardCharsets.UTF_8)) {
            parameters.load(reader);
        }
        try (var reader = Files.newBufferedReader(Path.of("../profile/app.properties.example"), StandardCharsets.UTF_8)) {
            parameters.load(reader);
        }
        var template = Files.readString(Path.of("../arte-ai/src/main/resources/" + RESOURCE));
        var matcher = Pattern.compile("@([^@\\s]+)@").matcher(template);
        var rendered = new StringBuilder();
        while (matcher.find()) {
            var value = parameters.getProperty(matcher.group(1));
            assertNotNull(value, "Missing example parameter: " + matcher.group(1));
            matcher.appendReplacement(rendered, java.util.regex.Matcher.quoteReplacement(value));
        }
        matcher.appendTail(rendered);
        var values = new Properties();
        values.load(new java.io.StringReader(rendered.toString()));
        var source = new org.springframework.core.env.PropertiesPropertySource("example-profile", values);
        verifyAssembly(List.of(source));
    }

    @Test
    public void hostImportsRuntimeConfigurationWithoutLegacyProviderAutoConfiguration() throws Exception {
        var host = Files.readString(Path.of("src/main/resources/application.yml"));
        assertTrue(host.contains("classpath:" + RESOURCE));
        assertFalse(new ClassPathResource("application-ai.yml").exists());
        var resource = new ClassPathResource(RESOURCE);
        var configured = new PropertiesPropertySourceLoader().load("ai-runtime", resource).getFirst();
        assertTrue(configured.containsProperty("arte.ai-search.sync.generation"));
        assertTrue(configured.containsProperty("arte.ai-local-embedding.provider"));
        var runtime = resource.getContentAsString(StandardCharsets.UTF_8);
        assertFalse(Pattern.compile("sk-[a-zA-Z0-9]{20,}").matcher(runtime).find(), "Credential values must not enter application resource");
    }
}
