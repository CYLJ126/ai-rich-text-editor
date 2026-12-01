package com.arte.app.platform.persistence;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.PoolMetrics;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * 在同一个 MySQL 连接池中测量文章搜索与工作空间写入的混合负载。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/01 22:43 ✾
 */
final class ArticleSearchCapacityProbe {
    private static final Object ACQUIRE_TIMING = new Object();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(40);

    private final ConnectionPool pool;
    private final Duration window;
    private final Duration writePeriod;
    private final AtomicLong searchSql;
    private final AtomicLong indexFailures;
    private final AtomicLong fallbackResponses;

    ArticleSearchCapacityProbe(ConnectionPool pool, Duration window, int writesPerSecond, AtomicLong searchSql,
                               AtomicLong indexFailures, AtomicLong fallbackResponses) {
        this.pool = pool;
        this.window = window;
        this.writePeriod = Duration.ofSeconds(1).dividedBy(writesPerSecond);
        this.searchSql = searchSql;
        this.indexFailures = indexFailures;
        this.fallbackResponses = fallbackResponses;
    }

    ConnectionFactory measuredConnections() {
        return new ConnectionFactory() {
            @Override
            public Mono<Connection> create() {
                return Mono.deferContextual(context -> {
                    long started = System.nanoTime();
                    LongConsumer record = context.getOrDefault(ACQUIRE_TIMING, ignored -> { });
                    return pool.create().doOnNext(connection -> record.accept(System.nanoTime() - started));
                });
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return pool.getMetadata();
            }
        };
    }

    Map<String, Object> run(String stage, int searchConcurrency, Supplier<Mono<Void>> search, Supplier<Mono<Void>> write) {
        PoolMetrics poolMetrics = pool.getMetrics().orElseThrow();
        AtomicInteger pendingMax = new AtomicInteger();
        AtomicInteger acquiredMax = new AtomicInteger();
        ConcurrentLinkedQueue<Long> searchLatency = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> writeLatency = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> searchAcquire = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Long> writeAcquire = new ConcurrentLinkedQueue<>();
        Map<String, Integer> searchErrors = new ConcurrentHashMap<>();
        Map<String, Integer> writeErrors = new ConcurrentHashMap<>();
        long sqlStart = searchSql.get();
        long failuresStart = indexFailures.get();
        long fallbackStart = fallbackResponses.get();
        long started = System.nanoTime();
        long stopStarts = started + window.toNanos();
        int writeArrivals = Math.toIntExact(window.toNanos() / writePeriod.toNanos());
        Mono<Void> writes = Flux.interval(Duration.ZERO, writePeriod).take(writeArrivals).onBackpressureBuffer(writeArrivals)
                .concatMap(ticket -> observe(write, started + ticket * writePeriod.toNanos(), writeLatency, writeAcquire, writeErrors), 1)
                .then();
        Mono<Void> reads = Flux.range(0, searchConcurrency).flatMap(lane -> Mono.defer(() ->
                        observe(search, System.nanoTime(), searchLatency, searchAcquire, searchErrors))
                .repeat(() -> System.nanoTime() < stopStarts).then()).then();
        Disposable sampler = Flux.interval(Duration.ZERO, Duration.ofMillis(50)).subscribe(tick -> {
            pendingMax.accumulateAndGet(poolMetrics.pendingAcquireSize(), Math::max);
            acquiredMax.accumulateAndGet(poolMetrics.acquiredSize(), Math::max);
        });
        try {
            Mono.when(writes, reads).block(window.plus(REQUEST_TIMEOUT.multipliedBy(2)));
        } finally {
            sampler.dispose();
        }
        double seconds = (System.nanoTime() - started) / 1_000_000_000.0;
        return Map.ofEntries(Map.entry("stage", stage), Map.entry("searchConcurrency", searchConcurrency),
                Map.entry("elapsedSeconds", seconds), Map.entry("searchSql", searchSql.get() - sqlStart),
                Map.entry("indexFailures", indexFailures.get() - failuresStart), Map.entry("fallbackResponses", fallbackResponses.get() - fallbackStart),
                Map.entry("writesOffered", writeArrivals), Map.entry("poolPendingMax", pendingMax.get()), Map.entry("poolAcquiredMax", acquiredMax.get()),
                Map.entry("search", summary(searchLatency, searchAcquire, searchErrors, seconds)),
                Map.entry("write", summary(writeLatency, writeAcquire, writeErrors, seconds)));
    }

    private static Mono<Void> observe(Supplier<Mono<Void>> call, long arrived, Collection<Long> latency,
                                      Collection<Long> acquire, Map<String, Integer> errors) {
        LongConsumer recordAcquire = acquire::add;
        return Mono.defer(() -> {
                    Duration remaining = REQUEST_TIMEOUT.minusNanos(Math.max(0L, System.nanoTime() - arrived));
                    if (remaining.isZero() || remaining.isNegative()) {
                        return Mono.error(new TimeoutException("Request expired while waiting to start"));
                    }
                    return call.get().timeout(remaining);
                })
                .doOnSuccess(ignored -> latency.add(System.nanoTime() - arrived))
                .onErrorResume(Exception.class, failure -> {
                    errors.merge(failure.getClass().getSimpleName(), 1, Integer::sum);
                    return Mono.empty();
                }).contextWrite(context -> context.put(ACQUIRE_TIMING, recordAcquire));
    }

    private static Map<String, Object> summary(Collection<Long> latency, Collection<Long> acquire, Map<String, Integer> errors, double seconds) {
        return Map.of("completed", latency.size(), "successPerSecond", latency.size() / seconds,
                "errors", Map.copyOf(errors), "latencyMs", percentiles(latency), "acquireMs", percentiles(acquire));
    }

    private static Map<String, Number> percentiles(Collection<Long> durations) {
        List<Long> sorted = new ArrayList<>(durations);
        sorted.sort(Long::compareTo);
        if (sorted.isEmpty()) {
            return Map.of("samples", 0);
        }
        return Map.of("samples", sorted.size(), "p50", percentile(sorted, 0.50), "p95", percentile(sorted, 0.95),
                "p99", percentile(sorted, 0.99), "max", sorted.getLast() / 1_000_000.0);
    }

    private static double percentile(List<Long> sorted, double quantile) {
        return sorted.get((int) Math.ceil(sorted.size() * quantile) - 1) / 1_000_000.0;
    }
}
