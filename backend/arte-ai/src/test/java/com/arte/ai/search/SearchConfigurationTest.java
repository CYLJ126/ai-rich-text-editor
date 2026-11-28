package com.arte.ai.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.Jackson3JsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.ai.api.conversation.ConversationArchiveCommands;
import com.arte.ai.api.conversation.ConversationSearchService;
import com.arte.ai.application.conversation.UnsupportedConversationArchiveCommands;
import com.arte.ai.application.search.ConversationSearchMaintenance;
import com.arte.ai.common.search.SearchFailure;
import com.arte.ai.config.*;
import com.arte.ai.infrastructure.search.ConversationSearchBootstrap;
import com.arte.ai.infrastructure.search.RedisConversationSearchSessions;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ai.spi.conversation.ConversationArchiveReader;
import com.arte.ai.spi.conversation.ConversationContentVisibility;
import com.arte.ai.spi.search.*;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class SearchConfigurationTest {
    private AnnotationConfigApplicationContext context(Map<String, Object> values) {
        var c = new AnnotationConfigApplicationContext();
        c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("search-test", values));
        c.register(AiSearchConfiguration.class);
        return c;
    }

    @Test
    public void fullyDisabledDoesNotCreatePortsOrInfrastructure() {
        try (var c = context(Map.of())) {
            c.refresh();
            assertTrue(c.getBeansOfType(ConversationArchiveReader.class).isEmpty());
            assertTrue(c.getBeansOfType(ConversationSearchIndex.class).isEmpty());
        }
    }

    @Test
    public void aiEnabledSearchDisabledNeedsNoRemoteDependencies() {
        try (var c = context(Map.of("arte.ai.enabled", true))) {
            c.refresh();
            assertNotNull(c.getBean(ConversationArchiveReader.class));
            assertFalse(c.getBean(ConversationArchiveCommands.class).isSupported());
            assertTrue(c.getBeansOfType(ConversationSearchIndex.class).isEmpty());
            var p = c.getBean(AiSearchProperties.class);
            assertFalse(p.enabled());
            assertFalse(p.queryEnabled());
            assertFalse(p.scanEnabled());
            assertFalse(p.initializeOnStartup());
            assertEquals(Duration.ofMinutes(10), p.session().idleTimeout());
            assertEquals(Duration.ofMinutes(30), p.session().maxLifetime());
            assertEquals(3, p.session().maxPerSubject().intValue());
            assertFalse(p.diagnostics().sqlEnabled());
            assertEquals(Duration.ofMillis(500), p.diagnostics().slowSqlThreshold());
            assertEquals(Duration.ofSeconds(5), p.sync().idleMax());
        }
    }

    @Test
    public void backgroundSqlDiagnosticsBindSeparatelyAndRejectInvalidThreshold() {
        try (var c = context(Map.of("arte.ai.enabled", true,
                "arte.ai-search.diagnostics.sql-enabled", true,
                "arte.ai-search.diagnostics.slow-sql-threshold", "2s"))) {
            c.refresh();
            var p = c.getBean(AiSearchProperties.class);
            assertTrue(p.diagnostics().sqlEnabled());
            assertEquals(Duration.ofSeconds(2), p.diagnostics().slowSqlThreshold());
        }
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties.Diagnostics(false, Duration.ZERO));
    }

    @Test
    public void idleBackoffBindsAndCannotBeShorterThanActiveTick() {
        try (var c = context(Map.of("arte.ai.enabled", true, "arte.ai-search.sync.idle-max", "2s"))) {
            c.refresh();
            assertEquals(Duration.ofSeconds(2), c.getBean(AiSearchProperties.class).sync().idleMax());
        }
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties.Sync(null, null, null, null, null,
                null, null, null, null, null, Duration.ofMillis(249)));
    }

    @Test
    public void shippedPropertiesEnableInitializationQueriesAndSynchronization() throws Exception {
        var properties = new java.util.Properties();
        try (var stream = getClass().getResourceAsStream("/ai/config/conversation-search.properties")) {
            properties.load(stream);
        }
        try (var c = context(Map.of("arte.ai.enabled", true))) {
            c.getEnvironment().getPropertySources().addLast(new org.springframework.core.env.PropertiesPropertySource("shipped", properties));
            c.registerBean("index", ConversationSearchIndex.class, () -> proxy(ConversationSearchIndex.class));
            c.refresh();
            var actual = c.getBean(AiSearchProperties.class);
            assertTrue(actual.enabled());
            assertTrue(actual.initializeOnStartup());
            assertEquals("conversation-search-v2-g01", actual.sync().generation());
            assertTrue(actual.queryEnabled());
            assertTrue(actual.scanEnabled());
            assertTrue(actual.backfillEnabled());
            assertTrue(actual.reconcileEnabled());
            assertFalse(actual.diagnostics().sqlEnabled());
            assertEquals(Duration.ofMillis(500), actual.diagnostics().slowSqlThreshold());
        }
    }

    @Test
    public void realArchiveAdaptersReplaceDefaultsWithoutFallback() {
        var owner = new ExecutionOwner("tenant", "space", "subject");
        ConversationArchiveReader reader = (o, ids) -> Mono.just(Set.of("conv"));
        ConversationArchiveCommands commands = new UnsupportedConversationArchiveCommands();
        try (var c = context(Map.of("arte.ai.enabled", true))) {
            c.registerBean("realArchiveReader", ConversationArchiveReader.class, () -> reader);
            c.registerBean("realArchiveCommands", ConversationArchiveCommands.class, () -> commands);
            c.refresh();
            assertEquals(1, c.getBeansOfType(ConversationArchiveReader.class).size());
            assertSame(reader, c.getBean(ConversationArchiveReader.class));
            assertEquals(Set.of("conv"), c.getBean(ConversationArchiveReader.class).findArchivedConversationIds(owner, Set.of("conv")).block());
            assertSame(commands, c.getBean(ConversationArchiveCommands.class));
        }
    }

    @Test
    public void enabledSearchAssemblesWithoutProbingEsOrRedis() {
        try (var c = context(Map.of("arte.ai.enabled", true, "arte.ai-search.enabled", true))) {
            var transport = (ElasticsearchTransport) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{ElasticsearchTransport.class}, (p, m, args) -> {
                        throw new AssertionError("No ES call at startup: " + m.getName());
                    });
            var redis = (RedissonClient) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{RedissonClient.class},
                    (p, m, args) -> {
                        throw new AssertionError("No Redis call at startup: " + m.getName());
                    });
            c.registerBean(ElasticsearchClient.class, () -> new ElasticsearchClient(transport));
            c.registerBean(ReactiveElasticsearchClient.class, () -> new ReactiveElasticsearchClient(transport));
            c.registerBean(RedissonClient.class, () -> redis);
            c.refresh();
            assertNotNull(c.getBean(ConversationSearchIndex.class));
            assertTrue(c.containsBean("aiSearchScheduler"));
            assertDoesNotThrow(() -> new RedisConversationSearchSessions(redis, c.getBean(AiSearchProperties.class)));
        }
    }

    @Test
    public void scanAssemblyRequiresFixedGenerationAndDoesNotStartBeforeApplicationReady() {
        try (var c = context(Map.of("arte.ai.enabled", true, "arte.ai-search.enabled", true,
                "arte.ai-search.scan-enabled", true, "arte.ai-search.sync.generation", "conversation-search-v2-g01"))) {
            c.register(AiSearchSyncConfiguration.class);
            c.registerBean("rawRead", ConversationSearchIndex.class, () -> proxy(ConversationSearchIndex.class));
            c.registerBean("source", ConversationSearchSource.class, () -> proxy(ConversationSearchSource.class));
            c.registerBean("progress", ConversationSearchSyncStore.class, () -> proxy(ConversationSearchSyncStore.class));
            c.registerBean("writer", ConversationSearchWriter.class, () -> proxy(ConversationSearchWriter.class));
            c.registerBean("indexLock", ConversationSearchIndexLock.class, () -> proxy(ConversationSearchIndexLock.class));
            c.refresh();
            assertNotNull(c.getBean(ConversationSearchScanLifecycle.class));
            assertNotNull(c.getBean(ConversationSearchMaintenance.class));
        }
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties(true, false, true, false, false, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties(true, false, true, false, false, null, null, null,
                new AiSearchProperties.Sync("wrong-prefix-g01", null, null, null, null, null, null, null, null)));
    }

    @SuppressWarnings("unchecked")
    private <T> T proxy(Class<T> type) {
        return (T) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{type}, (p, m, args) -> {
            if (m.getName().equals("toString")) return "TestPort";
            throw new AssertionError("No backend operation before ApplicationReady: " + m.getName());
        });
    }

    @Test
    public void querySwitchSeparatelyAssemblesWithoutRemoteCallsAndDefaultsRemainClosed() {
        try (var c = context(Map.of("arte.ai.enabled", true))) {
            c.register(AiSearchQueryConfiguration.class);
            c.refresh();
            assertTrue(c.getBeansOfType(ConversationSearchService.class).isEmpty());
        }
        try (var c = context(Map.of("arte.ai.enabled", true, "arte.ai-search.enabled", true, "arte.ai-search.query-enabled", true))) {
            c.register(AiSearchQueryConfiguration.class);
            c.registerBean("index", ConversationSearchIndex.class, () -> proxy(ConversationSearchIndex.class));
            c.registerBean("sessions", ConversationSearchSessions.class, () -> proxy(ConversationSearchSessions.class));
            c.registerBean("reads", ConversationSearchReads.class, () -> proxy(ConversationSearchReads.class));
            c.registerBean("aiClock", java.time.Clock.class, java.time.Clock::systemUTC);
            c.registerBean(ExecutionAuthorizationResolver.class, () -> (name, t, w, s) -> Mono.error(new AssertionError("No startup authorization")));
            c.refresh();
            assertNotNull(c.getBean(ConversationSearchService.class));
            assertNotNull(c.getBean(ConversationContentVisibility.class));
        }
    }

    @Test
    public void invalidLimitsAndVersionMismatchAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties(true, false, false, false, false, null, null, null, null, true));
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties(false, false, false, false, false, null, null, null,
                new AiSearchProperties.Sync("conversation-search-v2-g01", null, null, null, null, null, null, null, null), true));
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties.Session(null, Duration.ofMinutes(31), Duration.ofMinutes(30), 3, null));
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties.Index(null, null, null, null, null, null, "9.4.2", "9.3.2", null, null));
        assertThrows(IllegalArgumentException.class, () -> new AiSearchProperties(false, true, false, false, false, null, null, null));
        try (var c = context(Map.of("arte.ai.enabled", true, "arte.ai-search.session.max-per-subject", 0))) {
            assertThrows(RuntimeException.class, c::refresh);
        }
    }

    @Test
    public void initializationBindsSeparatelyFromScanningAndIsGatedByBothMasters() {
        try (var c = context(Map.of("arte.ai.enabled", true, "arte.ai-search.enabled", true,
                "arte.ai-search.initialize-on-startup", true, "arte.ai-search.sync.generation", "conversation-search-v2-g01"))) {
            c.registerBean("index", ConversationSearchIndex.class, () -> proxy(ConversationSearchIndex.class));
            c.refresh();
            assertTrue(c.getBean(AiSearchProperties.class).initializeOnStartup());
            assertFalse(c.getBean(AiSearchProperties.class).scanEnabled());
        }
        try (var c = context(Map.of("arte.ai.enabled", true))) {
            c.register(AiSearchSyncConfiguration.class);
            c.refresh();
            assertTrue(c.getBeansOfType(com.arte.ai.infrastructure.search.ConversationSearchBootstrap.class).isEmpty());
            assertTrue(c.getBeansOfType(ConversationSearchScanLifecycle.class).isEmpty());
        }
    }

    @Test
    public void initializationOnlyAssemblyDefersAllRemoteOperationsUntilApplicationReady() throws Exception {
        var rest = Rest5Client.builder(org.apache.hc.core5.http.HttpHost.create("http://127.0.0.1:1")).build();
        var transport = new Rest5ClientTransport(rest, new Jackson3JsonpMapper(JsonMapper.builder().build()));
        try (transport; var c = context(Map.of("arte.ai.enabled", true, "arte.ai-search.enabled", true,
                "arte.ai-search.initialize-on-startup", true, "arte.ai-search.sync.generation", "conversation-search-v2-g01",
                "arte.ai.release-ref", "test-release"))) {
            c.register(AiSearchSyncConfiguration.class);
            c.register(PropertiesBinding.class);
            c.registerBean(ElasticsearchClient.class, () -> new ElasticsearchClient(transport));
            c.registerBean(ReactiveElasticsearchClient.class, () -> new ReactiveElasticsearchClient(transport));
            c.registerBean(RedissonClient.class, () -> proxy(RedissonClient.class));
            c.registerBean("source", ConversationSearchSource.class, () -> proxy(ConversationSearchSource.class));
            c.registerBean("progress", ConversationSearchSyncStore.class, () -> proxy(ConversationSearchSyncStore.class));
            c.registerBean("indexLock", ConversationSearchIndexLock.class, () -> proxy(ConversationSearchIndexLock.class));
            c.refresh();
            var bootstrap = c.getBean(ConversationSearchBootstrap.class);
            assertFalse(bootstrap.isReady());
            assertNotNull(c.getBean(ConversationSearchScanLifecycle.class));
            assertEquals(SearchFailure.Code.DEPENDENCY_UNAVAILABLE,
                    assertThrows(SearchFailure.class,
                            () -> c.getBean(ConversationSearchIndex.class).open(Duration.ofSeconds(10)).block()).code());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AiProperties.class)
    static class PropertiesBinding {
    }
}
