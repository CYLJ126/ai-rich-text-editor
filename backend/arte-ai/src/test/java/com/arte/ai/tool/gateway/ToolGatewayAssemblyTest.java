package com.arte.ai.tool.gateway;

import com.arte.ai.application.gateway.DefaultToolGateway;
import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.config.AiToolConfiguration;
import com.arte.ai.config.AiToolGatewayConfiguration;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.spi.auth.ToolExecutionAccess;
import com.arte.ai.spi.gateway.ToolGateway;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.ToolBindingStore;
import com.arte.ai.spi.persistence.ToolCatalogStore;
import com.arte.ai.spi.persistence.ToolReleaseStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static com.arte.ai.tool.discovery.LocalToolFixtures.fixture;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 双开关、显式宿主执行授权及资源释放；构造期间禁止存储、发现、授权或业务执行。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 15:21 ✾
 */
public class ToolGatewayAssemblyTest {

    @Test
    public void aiMustBeEnabled() {
        for (var flags : List.of(Map.<String, Object>of(), Map.<String, Object>of("arte.ai.enabled", false))) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", flags));
                access(context);
                context.register(AiToolGatewayConfiguration.class);
                context.refresh();
                assertTrue(context.getBeansOfType(ToolGateway.class).isEmpty());
                assertFalse(context.containsBean("aiToolInvocationScheduler"));
            }
        }
    }

    @Test
    public void managementOnlyInstallationDoesNotInventExecutionAuthorization() {
        try (var context = context()) {
            dependencies(context);
            context.register(AiToolConfiguration.class, AiToolGatewayConfiguration.class);
            context.refresh();
            assertNotNull(context.getBean(StaticToolDiscovery.class));
            assertTrue(context.getBeansOfType(ToolGateway.class).isEmpty());
            assertFalse(context.containsBean("aiToolInvocationScheduler"));
        }
    }

    @Test
    public void explicitAccessAssemblesWithDiscoveryAndDisposesResources() {
        Scheduler invocation, metadata;
        try (var context = context()) {
            dependencies(context);
            access(context);
            context.register(AiToolConfiguration.class, AiToolGatewayConfiguration.class);
            context.refresh();
            assertTrue(context.getBean(ToolGateway.class) instanceof DefaultToolGateway);
            assertNotNull(context.getBean(StaticToolDiscovery.class).state().snapshot());
            invocation = context.getBean("aiToolInvocationScheduler", Scheduler.class);
            metadata = context.getBean("aiToolDiscoveryScheduler", Scheduler.class);
            assertFalse(invocation.isDisposed());
            assertFalse(metadata.isDisposed());
        }
        assertTrue(invocation.isDisposed());
        assertTrue(metadata.isDisposed());
    }

    @Test
    public void incompleteExecutionDependenciesCannotProduceAFallbackGateway() {
        try (var context = context()) {
            access(context);
            context.register(AiToolGatewayConfiguration.class);
            assertThrows(BeansException.class, context::refresh);
        }
    }

    @Test
    public void gatewayConfigurationIsRegisteredForBootAutoconfiguration() throws Exception {
        var declarations = new ClassPathResource("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")
                .getContentAsString(StandardCharsets.UTF_8).lines().toList();
        assertTrue(declarations.contains(AiToolGatewayConfiguration.class.getName()));
    }

    private AnnotationConfigApplicationContext context() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("arte.ai.enabled", true)));
        return context;
    }

    private void access(AnnotationConfigApplicationContext context) {
        context.registerBean(ToolExecutionAccess.class, () -> call -> {
            throw new AssertionError("No startup authorization");
        });
    }

    private void dependencies(AnnotationConfigApplicationContext context) {
        context.registerBean(ToolCatalogStore.class, () -> (ToolCatalogStore) Proxy.newProxyInstance(
                ToolCatalogStore.class.getClassLoader(), new Class<?>[]{ToolCatalogStore.class}, (proxy, method, args) -> {
                    if ("put".equals(method.getName())) {
                        return Mono.just(com.arte.ai.pojo.execution.StoreOutcome.applied(args[0]));
                    }
                    throw new AssertionError(method.getName());
                }));
        context.registerBean(ToolBindingStore.class, () -> noIo(ToolBindingStore.class));
        context.registerBean(ToolReleaseStore.class, () -> noIo(ToolReleaseStore.class));
        context.registerBean(ExecutionRecordCodec.class, JacksonExecutionRecordCodec::new);
        context.registerBean("aiClock", Clock.class, Clock::systemUTC);
        context.registerBean(StaticToolRegistry.class, () -> {
            var fixture = fixture("text", "v1");
            return new StaticToolRegistry(List.of(fixture.registration()));
        });
    }

    private <T> T noIo(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "toString" -> "NoIoTestStore";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> throw new AssertionError(method.getName());
            };
            throw new AssertionError("No startup storage operation");
        }));
    }
}
