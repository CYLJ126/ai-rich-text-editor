package com.arte.test.persistence;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.PoolMetrics;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 采样本地验收进程的 R2DBC 连接池和文章搜索回源指标。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 18:18 ✾
 */
public final class CapacityTelemetryFixture implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("capacityFixtureMeters", registry));
        context.addApplicationListener(event -> {
            if (event instanceof ApplicationReadyEvent) {
                ConnectionPool pool = context.getBean(ConnectionPool.class);
                PoolMetrics metrics = pool.getMetrics().orElseThrow();
                Path output = Path.of(System.getProperty("arte.fixture.capacity.file"));
                Thread.ofPlatform().daemon(true).name("local-capacity-telemetry").start(() -> sample(metrics, registry, output));
            }
        });
    }

    private static void sample(PoolMetrics pool, MeterRegistry registry, Path output) {
        while (!Thread.currentThread().isInterrupted()) {
            double admitted = registry.counter("arte.article.search.fallback.admitted").count();
            double rejected = registry.counter("arte.article.search.fallback.rejected", "reason", "disabled").count();
            String entry = String.format(Locale.ROOT,
                    "{\"epoch_ms\":%d,\"pool_limit\":%d,\"allocated\":%d,\"acquired\":%d,"
                            + "\"idle\":%d,\"pending\":%d,\"admitted\":%.0f,\"rejected_disabled\":%.0f}%n",
                    System.currentTimeMillis(), pool.getMaxAllocatedSize(), pool.allocatedSize(), pool.acquiredSize(),
                    pool.idleSize(), pool.pendingAcquireSize(), admitted, rejected);
            try {
                Files.writeString(output, entry, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                TimeUnit.MILLISECONDS.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException failed) {
                throw new IllegalStateException("Could not record local capacity telemetry", failed);
            }
        }
    }
}
