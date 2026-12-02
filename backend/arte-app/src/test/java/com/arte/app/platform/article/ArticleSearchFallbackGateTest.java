package com.arte.app.platform.article;

import com.arte.article.contract.ArticleFailure;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.arte.app.platform.article.ArticleSearchFallbackProperties.Mode.LEGACY;
import static com.arte.app.platform.article.ArticleSearchFallbackProperties.Mode.LIMITED;
import static com.arte.app.platform.article.ArticleSearchFallbackProperties.Mode.REJECT;
import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * 验证文章回源拒绝、启动间隔、异步许可和部署配置绑定。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/01 23:20 ✾
 */
class ArticleSearchFallbackGateTest {
    private static final String METRIC = "arte.article.search.fallback";
    private static final Duration INTERVAL = Duration.ofSeconds(2);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void bindsDeploymentEnvironmentAndRequiresAnExplicitLimitedBudget() {
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                "ARTE_ARTICLE_SEARCH_FALLBACK_MODE", "LIMITED",
                "ARTE_ARTICLE_SEARCH_FALLBACK_CONCURRENCY", "2",
                "ARTE_ARTICLE_SEARCH_FALLBACK_INTERVAL", "2s")));
        assertEquals(new ArticleSearchFallbackProperties(LIMITED, 2, INTERVAL), Binder.get(environment)
                .bindOrCreate("arte.article.search.fallback", ArticleSearchFallbackProperties.class));
        environment.getPropertySources().replace("test-systemEnvironment", new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
                "ARTE_ARTICLE_SEARCH_FALLBACK_MODE", "LEGACY",
                "ARTE_ARTICLE_SEARCH_FALLBACK_CONCURRENCY", "",
                "ARTE_ARTICLE_SEARCH_FALLBACK_INTERVAL", "")));
        assertEquals(LEGACY, Binder.get(environment).bindOrCreate("arte.article.search.fallback", ArticleSearchFallbackProperties.class).mode());
        assertThrows(IllegalArgumentException.class, () -> new ArticleSearchFallbackProperties(LIMITED, null, INTERVAL));
        assertThrows(IllegalArgumentException.class, () -> new ArticleSearchFallbackProperties(LIMITED, 1, Duration.ZERO));
    }

    @Test
    void registersTheConfiguredGateWithArticlePersistence() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment().withProperty("arte.article.writing.enabled", "true")
                    .withProperty("arte.article.search.fallback.mode", "REJECT"));
            ConnectionFactory connectionFactory = mock(ConnectionFactory.class, withSettings().mockMaker(MockMakers.PROXY));
            when(connectionFactory.create()).thenReturn(Mono.empty());
            context.registerBean(ConnectionFactory.class, () -> connectionFactory);
            context.register(ArticlePersistenceConfiguration.class);
            context.refresh();
            assertRejected(context.getBean(ArticleSearchFallbackGate.class).run(() -> Mono.just(1)));
        }
    }

    @Test
    void rejectModeDoesNotStartWorkAndLegacyPreservesIt() {
        AtomicInteger executed = new AtomicInteger();
        ArticleSearchFallbackGate gate = new ArticleSearchFallbackGate(new ArticleSearchFallbackProperties(REJECT, null, null), registry);
        assertRejected(gate.run(() -> Mono.fromSupplier(executed::incrementAndGet)));
        assertEquals(0, executed.get());
        assertEquals(1, registry.get(METRIC + ".rejected").tag("reason", "disabled").counter().count());
        assertEquals(1, ArticleSearchFallbackGate.legacy().run(() -> Mono.fromSupplier(executed::incrementAndGet)).block());
    }

    @Test
    void spacesOutAdmissionsAndReevaluatesEachSubscription() {
        AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 10L);
        AtomicInteger executed = new AtomicInteger();
        ArticleSearchFallbackGate gate = limited(registry, nanos);
        Mono<Integer> request = gate.run(() -> Mono.fromSupplier(executed::incrementAndGet));
        assertEquals(0, executed.get());
        assertEquals(1, request.block());
        nanos.addAndGet(INTERVAL.toNanos() - 1);
        assertRejected(request);
        nanos.incrementAndGet();
        assertEquals(2, request.block());
        assertEquals(2, registry.get(METRIC + ".admitted").counter().count());
        assertEquals(1, registry.get(METRIC + ".rejected").tag("reason", "rate").counter().count());
    }

    @Test
    void cancellationKeepsTheSlotUntilTheAdmittedWorkTerminates() {
        AtomicLong nanos = new AtomicLong();
        Sinks.One<Integer> work = Sinks.one();
        AtomicReference<String> retainedContext = new AtomicReference<>();
        ArticleSearchFallbackGate gate = limited(registry, nanos);
        Disposable client = gate.run(() -> work.asMono().flatMap(value -> Mono.deferContextual(context -> {
            retainedContext.set(context.getOrDefault("fixture-context", "missing"));
            return Mono.just(value);
        }))).contextWrite(context -> context.put("fixture-context", "original")).subscribe();
        client.dispose();
        nanos.addAndGet(INTERVAL.toNanos());
        assertEquals(1, registry.get(METRIC + ".inflight").gauge().value());
        assertRejected(gate.run(() -> Mono.just(2)));
        assertEquals(Sinks.EmitResult.OK, work.tryEmitValue(1));
        assertEquals("original", retainedContext.get());
        assertEquals(0, registry.get(METRIC + ".inflight").gauge().value());
        assertEquals(2, gate.run(() -> Mono.just(2)).block());
        assertEquals(1, registry.get(METRIC + ".rejected").tag("reason", "concurrency").counter().count());
    }

    @Test
    void sourceErrorsReleaseTheSlotAndPreserveTheFailure() {
        AtomicLong nanos = new AtomicLong();
        ArticleSearchFallbackGate gate = limited(registry, nanos);
        IllegalStateException original = new IllegalStateException("database fixture unavailable");
        StepVerifier.create(gate.run(() -> Mono.error(original))).expectErrorMatches(error -> error == original).verify();
        assertEquals(0, registry.get(METRIC + ".inflight").gauge().value());
        nanos.addAndGet(INTERVAL.toNanos());
        assertEquals(1, gate.run(() -> Mono.just(1)).block());
    }

    private static ArticleSearchFallbackGate limited(SimpleMeterRegistry registry, AtomicLong nanos) {
        return new ArticleSearchFallbackGate(new ArticleSearchFallbackProperties(LIMITED, 1, INTERVAL), registry, nanos::get);
    }

    private static void assertRejected(Mono<?> result) {
        StepVerifier.create(result).expectErrorMatches(error -> error instanceof ArticleFailure failure && failure.code() == INDEX_NOT_READY).verify();
    }
}
