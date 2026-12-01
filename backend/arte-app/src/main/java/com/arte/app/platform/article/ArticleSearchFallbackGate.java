package com.arte.app.platform.article;

import com.arte.article.contract.ArticleFailure;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;

/**
 * 在开启数据库快照前按实例控制站内文章搜索回源，限额满时立即拒绝。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/01 23:19 ✾
 */
public final class ArticleSearchFallbackGate {
    private static final Logger LOG = LoggerFactory.getLogger(ArticleSearchFallbackGate.class);
    private static final String METRIC = "arte.article.search.fallback";
    private static final long WARN_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private static final ArticleSearchFallbackGate LEGACY = new ArticleSearchFallbackGate(
            new ArticleSearchFallbackProperties(null, null, null), null);

    private final ArticleSearchFallbackProperties.Mode mode;
    private final LongSupplier nanos;
    private final Semaphore permits;
    private final int concurrency;
    private final long intervalNanos;
    private final AtomicLong nextStart;
    private final AtomicLong nextWarning;
    private final AtomicLong rejectedTotal = new AtomicLong();
    private final Counter admitted;
    private final Map<String, Counter> rejected;

    public ArticleSearchFallbackGate(ArticleSearchFallbackProperties properties, MeterRegistry registry) {
        this(properties, registry, System::nanoTime);
    }

    ArticleSearchFallbackGate(ArticleSearchFallbackProperties properties, MeterRegistry registry, LongSupplier nanos) {
        this.mode = properties.mode();
        this.nanos = nanos;
        this.concurrency = mode == ArticleSearchFallbackProperties.Mode.LIMITED ? properties.concurrency() : 0;
        this.intervalNanos = mode == ArticleSearchFallbackProperties.Mode.LIMITED ? properties.interval().toNanos() : 0;
        this.permits = new Semaphore(concurrency);
        long now = nanos.getAsLong();
        this.nextStart = new AtomicLong(now);
        this.nextWarning = new AtomicLong(now);
        if (registry == null || mode == ArticleSearchFallbackProperties.Mode.LEGACY) {
            this.admitted = null;
            this.rejected = Map.of();
        } else {
            this.admitted = registry.counter(METRIC + ".admitted");
            this.rejected = Map.of(
                    "disabled", registry.counter(METRIC + ".rejected", "reason", "disabled"),
                    "rate", registry.counter(METRIC + ".rejected", "reason", "rate"),
                    "concurrency", registry.counter(METRIC + ".rejected", "reason", "concurrency"));
            Gauge.builder(METRIC + ".inflight", this, ArticleSearchFallbackGate::inFlight).register(registry);
        }
    }

    static ArticleSearchFallbackGate legacy() {
        return LEGACY;
    }

    <T> Mono<T> run(Supplier<Mono<T>> work) {
        return Mono.deferContextual(context -> switch (mode) {
            case LEGACY -> Mono.defer(work);
            case REJECT -> Mono.error(reject("disabled"));
            // 每次订阅单独持有许可，客户端取消后由已开始的事务结束来归还。
            case LIMITED -> Mono.using(this::acquire, permit -> Mono.defer(work), Semaphore::release)
                    .contextWrite(context).cache();
        });
    }

    private Semaphore acquire() {
        if (!permits.tryAcquire()) {
            throw reject("concurrency");
        }
        long allowed = nextStart.get();
        long now = nanos.getAsLong();
        if (now - allowed < 0 || !nextStart.compareAndSet(allowed, now + intervalNanos)) {
            permits.release();
            throw reject("rate");
        }
        if (admitted != null) {
            admitted.increment();
        }
        return permits;
    }

    private int inFlight() {
        return concurrency - permits.availablePermits();
    }

    private ArticleFailure reject(String reason) {
        Counter counter = rejected.get(reason);
        if (counter != null) {
            counter.increment();
        }
        long total = rejectedTotal.incrementAndGet();
        long warningAt = nextWarning.get();
        long now = nanos.getAsLong();
        if (now - warningAt >= 0 && nextWarning.compareAndSet(warningAt, now + WARN_INTERVAL_NANOS)) {
            LOG.warn("ARTICLE_SEARCH_FALLBACK_REJECTED mode={} reason={} rejectedTotal={} inFlight={}",
                    mode, reason, total, inFlight());
        }
        return new ArticleFailure(INDEX_NOT_READY);
    }
}
