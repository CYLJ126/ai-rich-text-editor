package com.arte.ai.tool.chat;

import com.arte.ai.application.tool.chat.ToolChatService;
import com.arte.ai.application.tool.chat.ToolChatWorker;
import com.arte.ai.config.AiProperties;
import com.arte.ai.config.AiToolChatExecutionConfiguration;
import com.arte.ai.config.AiToolChatProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 Maven 过滤后的 AI 总开关和运行时覆盖控制 Tool Chat 的服务与 Worker 注册。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/21 09:00 ✾
 */
public class ToolChatProfileConfigurationTest {
    private static final String AI_ENABLED = "arte.ai.enabled";

    private Properties profile(String name) throws IOException {
        var result = new Properties();
        try (var input = Files.newInputStream(Path.of("../profile", name))) {
            result.load(input);
        }
        return result;
    }

    private StandardEnvironment isolatedEnvironment() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        return environment;
    }

    private StandardEnvironment filteredRuntime() throws IOException {
        var properties = new Properties();
        try (var input = new ClassPathResource("ai/config/application.properties").getInputStream()) {
            properties.load(input);
        }
        var environment = isolatedEnvironment();
        environment.getPropertySources().addFirst(new PropertiesPropertySource("filtered-runtime", properties));
        return environment;
    }

    private DefaultListableBeanFactory assertToolChatRegistration(StandardEnvironment environment, boolean enabled) {
        // 处理真实配置类的 Bean 定义，保持 Worker 和数据库依赖未实例化。
        var factory = new DefaultListableBeanFactory();
        new AnnotatedBeanDefinitionReader(factory, environment).register(AiToolChatExecutionConfiguration.class);
        var processor = new ConfigurationClassPostProcessor();
        processor.setEnvironment(environment);
        processor.postProcessBeanDefinitionRegistry(factory);
        int expected = enabled ? 1 : 0;
        assertEquals(expected, factory.getBeanNamesForType(ToolChatService.class, false, false).length);
        assertEquals(expected, factory.getBeanNamesForType(ToolChatWorker.class, false, false).length);
        return factory;
    }

    @Test
    public void missingAiFlagDoesNotRegisterToolChatOrItsWorker() {
        assertToolChatRegistration(isolatedEnvironment(), false);
    }

    @Test
    public void mavenFilteredAiFlagBindsAndControlsToolChatRegistration() throws Exception {
        var expected = profile("common.properties");
        expected.putAll(profile("app.properties"));
        var environment = filteredRuntime();
        assertEquals(expected.getProperty(AI_ENABLED), environment.getRequiredProperty(AI_ENABLED));
        boolean enabled = environment.getRequiredProperty(AI_ENABLED, Boolean.class);
        assertEquals(enabled, Binder.get(environment).bind("arte.ai", AiProperties.class).get().enabled());
        assertToolChatRegistration(environment, enabled);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void runtimeAiFlagOverridesTheFilteredProfile(boolean enabled) throws Exception {
        var environment = filteredRuntime();
        environment.getPropertySources().addFirst(new MapPropertySource("explicit-deployment", Map.of(AI_ENABLED, enabled)));
        var factory = assertToolChatRegistration(environment, enabled);
        if (enabled) {
            var defaults = factory.getBean(AiToolChatProperties.class);
            assertEquals(new AiToolChatProperties(true, true, Duration.ofSeconds(1), Duration.ofSeconds(45), 8), defaults);
        }
    }
}
