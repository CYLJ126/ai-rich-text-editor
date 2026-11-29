package com.arte.ai.tool.discovery;

import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.config.AiToolConfiguration;
import com.arte.ai.spi.adapter.BusinessToolAdapter;
import com.arte.ai.spi.adapter.StaticToolDefinitionSource;
import com.arte.ai.spi.persistence.ToolCatalogStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static com.arte.ai.tool.discovery.LocalToolFixtures.adapter;
import static com.arte.ai.tool.discovery.LocalToolFixtures.fixture;
import static org.junit.jupiter.api.Assertions.*;

/**
 * TOOL 独立开关、严格属性、显式登记、启动零副作用及资源释放。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 09:30
 */
public class StaticToolDiscoveryAssemblyTest {

    @Test
    public void aiDisabledConfigurationNeedsNoDependencies() {
        for (var properties : List.of(Map.<String, Object>of(), Map.<String, Object>of("arte.ai.enabled", false))) {
            try (var context = new AnnotationConfigApplicationContext()) {
                configure(context, properties);
                context.refresh();
                assertTrue(context.getBeansOfType(StaticToolDiscovery.class).isEmpty());
                assertTrue(context.getBeansOfType(com.arte.ai.application.tool.release.ToolReleaseService.class).isEmpty());
                assertFalse(context.containsBean("aiToolDiscoveryScheduler"));
            }
        }
    }

    @Test
    public void enabledAssemblyDiscoversExplicitSourcesOnly() {
        var reads = new AtomicInteger();
        var fixture = fixture("text", "v1");
        var store = new StaticToolDiscoveryTest.MemoryStore();
        reactor.core.scheduler.Scheduler scheduler;
        try (var context = new AnnotationConfigApplicationContext()) {
            dependencies(context, store);
            context.registerBean(StaticToolRegistry.class, () -> new StaticToolRegistry(List.of(fixture.registration(() -> {
                reads.incrementAndGet();
                return Mono.just(fixture.definitions());
            }))));
            context.registerBean("unlistedSource", StaticToolDefinitionSource.class, () -> () -> {
                throw new AssertionError("No arbitrary source scanning");
            });
            context.registerBean("unlistedAdapter", BusinessToolAdapter.class, () -> adapter(fixture("other", "v1").revision().tool().discoveredCapability()));
            configure(context, enabled());
            context.refresh();
            assertEquals(1, reads.get());
            assertEquals(1, store.calls.get());
            assertNotNull(context.getBean(StaticToolDiscovery.class));
            assertNotNull(context.getBean(com.arte.ai.application.tool.release.ToolReleaseService.class));
            assertNotNull(context.getBean(com.arte.ai.application.tool.release.StaticToolPublicationValidator.class));
            scheduler = context.getBean("aiToolDiscoveryScheduler", reactor.core.scheduler.Scheduler.class);
            assertFalse(scheduler.isDisposed());
            assertEquals(StaticToolDiscovery.Code.REPLAYED, context.getBean(StaticToolDiscovery.class).refresh().block(Duration.ofSeconds(10)).code());
            assertEquals(2, reads.get());
            assertEquals(2, store.calls.get());
        }
        assertTrue(scheduler.isDisposed());
    }

    @Test
    public void enabledWithoutExplicitRegistryFailsRatherThanScanningSourceBeans() {
        try (var context = new AnnotationConfigApplicationContext()) {
            dependencies(context, new StaticToolDiscoveryTest.MemoryStore());
            context.registerBean(StaticToolDefinitionSource.class, () -> () -> Mono.just(fixture("text", "v1").definitions()));
            configure(context, enabled());
            assertThrows(BeansException.class, context::refresh);
        }
    }



    @Test
    public void toolProfileDefaultsExampleAndFilteredResourceStayConsistent() throws Exception {
        var defaults = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("../profile/common.properties"), StandardCharsets.UTF_8)) {
            defaults.load(reader);
        }
        var example = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("../profile/app.properties.example"), StandardCharsets.UTF_8)) {
            example.load(reader);
        }
        var template = Files.readString(Path.of("src/main/resources/ai/config/application.properties"));
        for (var key : List.of("arte.ai-tool.enabled", "arte.ai-tool.discovery.source-timeout",
                "arte.ai-tool.discovery.refresh-on-startup")) {
            assertFalse(defaults.containsKey(key));
            assertFalse(example.containsKey(key));
            assertFalse(template.contains(key));
        }
    }

    private static Map<String, Object> enabled() {
        return Map.of("arte.ai.enabled", true);
    }

    private static void dependencies(AnnotationConfigApplicationContext context, ToolCatalogStore store) {
        context.registerBean(ToolCatalogStore.class, () -> store);
        context.registerBean(com.arte.ai.spi.persistence.ToolBindingStore.class, () ->
                (com.arte.ai.spi.persistence.ToolBindingStore) java.lang.reflect.Proxy.newProxyInstance(
                        com.arte.ai.spi.persistence.ToolBindingStore.class.getClassLoader(),
                        new Class<?>[]{com.arte.ai.spi.persistence.ToolBindingStore.class}, (proxy, method, args) -> {
                            throw new AssertionError("Assembly must not access bindings");
                        }));
        context.registerBean(com.arte.ai.spi.persistence.ToolReleaseStore.class, () -> new com.arte.ai.spi.persistence.ToolReleaseStore() {
            public Mono<com.arte.ai.pojo.tool.ToolRelease> find(com.arte.core.pojo.reference.DefinitionRef tool) {
                throw new AssertionError("Assembly must not read releases");
            }

            public Mono<ToolCatalogStore.Page<com.arte.ai.pojo.tool.ToolReleaseReceipt>> history(
                    com.arte.core.pojo.reference.DefinitionRef tool, String cursor, int limit) {
                throw new AssertionError("Assembly must not read release history");
            }

            public Mono<com.arte.ai.pojo.execution.StoreOutcome<com.arte.ai.pojo.tool.ToolReleaseReceipt>> execute(
                    com.arte.core.pojo.platform.TrustedActor actor, com.arte.ai.pojo.tool.ToolReleaseCommand command,
                    com.arte.ai.pojo.tool.ToolPublicationValidation validation) {
                throw new AssertionError("Assembly must not publish tools");
            }
        });
        context.registerBean("aiClock", Clock.class, Clock::systemUTC);
    }

    private static void configure(AnnotationConfigApplicationContext context, Map<String, Object> values) {
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("tool-test", values));
        context.register(AiToolConfiguration.class);
    }
}
