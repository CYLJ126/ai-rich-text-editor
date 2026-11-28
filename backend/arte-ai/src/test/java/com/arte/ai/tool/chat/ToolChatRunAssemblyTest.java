package com.arte.ai.tool.chat;

import com.arte.ai.config.AiToolChatConfiguration;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.ai.spi.persistence.ToolChatRunStore;
import com.arte.ai.testing.AiStorageFixtureConfiguration;
import com.arte.ai.testing.TestAiConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class ToolChatRunAssemblyTest {

    @Test
    public void bothSwitchesAreRequiredAndDisabledConfigurationNeedsNoStorageDependencies() {
        for (var flags : List.of(Map.<String, Object>of(), Map.<String, Object>of("arte.ai.enabled", true), Map.<String, Object>of("arte.ai-tool.enabled", true))) {
            try (var c = new AnnotationConfigApplicationContext()) {
                c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", flags));
                c.register(AiToolChatConfiguration.class, AiStorageFixtureConfiguration.ToolChat.class);
                c.refresh();
                assertTrue(c.getBeansOfType(ToolChatRunStore.class).isEmpty());
            }
        }
    }

    @Test
    public void enabledAssemblyDoesNotConnectWriteDdlOrStartWorkersAndRequiresTheRealDatasource() {
        var connections = new AtomicInteger();
        try (var c = configured()) {
            c.registerBean("runDataSource", DataSource.class, () -> (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
                if (method.getName().equals("getConnection")) {
                    connections.incrementAndGet();
                    throw new AssertionError("No startup SQL");
                }
                return null;
            }));
            c.refresh();
            assertNotNull(c.getBean(ToolChatRunStore.class));
            assertEquals(0, connections.get());
        }
        try (var missing = configured()) {
            assertThrows(BeansException.class, missing::refresh);
        }
    }

    private AnnotationConfigApplicationContext configured() {
        var c = new AnnotationConfigApplicationContext();
        c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("arte.ai.enabled", true, "arte.ai-tool.enabled", true)));
        c.registerBean(com.arte.ai.config.AiProperties.class, () -> new TestAiConfiguration(true, "runDataSource", "release", null, null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()).deployment());
        c.registerBean(ExecutionRecordCodec.class, JacksonExecutionRecordCodec::new);
        c.registerBean("aiPersistenceScheduler", Scheduler.class, () -> Schedulers.newBoundedElastic(1, 8, "run-assembly-test"), definition -> definition.setDestroyMethodName("dispose"));
        c.register(AiToolChatConfiguration.class, AiStorageFixtureConfiguration.ToolChat.class);
        return c;
    }
}
