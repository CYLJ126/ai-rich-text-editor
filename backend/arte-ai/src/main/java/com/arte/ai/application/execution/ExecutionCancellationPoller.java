package com.arte.ai.application.execution;

import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore.CancellationTarget;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.context.Context;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** 运行中的调用共享一个定时检查，所有结果只发送给本次读取的等待者。 */
final class ExecutionCancellationPoller {
    private final ExecutionLookupStore lookups;
    private final Set<Watch> active = ConcurrentHashMap.newKeySet();
    private final Flux<Long> ticks;
    private final Duration batchTimeout;
    private final Duration statementTimeout;
    private final Duration singleTimeout;

    ExecutionCancellationPoller(ExecutionLookupStore lookups, Duration interval) {
        this.lookups = lookups;
        // 留出半个周期，让单条查询在本轮超时后立即开始。
        batchTimeout = interval.dividedBy(2);
        // 在客户端退出前先让数据库结束查询，为连接可用留出传输时间。
        statementTimeout = batchTimeout.dividedBy(2);
        // 即使批次用完时限，单条回退也能在下一个周期前结束。
        singleTimeout = statementTimeout.plus(statementTimeout.dividedBy(2));
        ticks = Flux.defer(() -> Flux.interval(interval)).onBackpressureLatest()
                .concatMap(tick -> checkActive().thenReturn(tick), 1)
                // 多个调用共用定时器，读取不能继承首个订阅者的事务或 trace。
                .contextWrite(ignored -> Context.empty())
                .publish().refCount(1);
    }

    Mono<Boolean> watch(CancellationTarget target, BooleanSupplier running) {
        return Mono.defer(() -> {
            var watch = new Watch(target, running);
            active.add(watch);
            // 单条读取由各自的订阅持有，结束或失租时一起取消。
            var single = watch.singles.asFlux().concatMap(ignored -> checkOne(watch), 1)
                    .filter(Boolean::booleanValue).next().contextWrite(ignored -> Context.empty());
            return Mono.firstWithSignal(watch.cancelled.asMono(), single, ticks.then(Mono.<Boolean>never()))
                    .doFinally(ignored -> active.remove(watch));
        });
    }

    private Mono<Void> checkActive() {
        var batch = new ArrayList<Watch>();
        for (var watch : active) {
            if (!watch.running.getAsBoolean() || watch.singlePending.get()) continue;
            if (watch.individualOnly) watch.requestSingle();
            else batch.add(watch);
        }
        return Flux.fromIterable(batch).buffer(ExecutionLookupStore.MAX_CANCELLATION_BATCH)
                .flatMap(this::checkBatch).then();
    }

    private Mono<Void> checkBatch(List<Watch> watches) {
        if (watches.size() == 1) return Mono.fromRunnable(watches.getFirst()::requestSingle);
        var targets = watches.stream().map(watch -> watch.target).collect(Collectors.toSet());
        return Mono.defer(() -> lookups.cancelledInvocations(targets, statementTimeout))
                .timeout(batchTimeout)
                .doOnNext(cancelled -> watches.forEach(watch -> {
                    if (cancelled.contains(watch.target)) watch.cancelled.tryEmitValue(true);
                })).then()
                // 回退不占用定时器。单条读取持续慢时，其他调用仍按期检查。
                .onErrorResume(error -> Mono.fromRunnable(() -> watches.forEach(watch -> {
                    // 这批调用此后逐条检查，避免反复执行已经失败的批次。
                    watch.individualOnly = true;
                    watch.requestSingle();
                })));
    }

    private Mono<Boolean> checkOne(Watch watch) {
        return Mono.defer(() -> {
            if (!watch.running.getAsBoolean()) return Mono.empty();
            return lookups.cancellationRequested(watch.target.owner(), watch.target.invocationId(), statementTimeout);
        }).timeout(singleTimeout)
                // 读取超时没有得出取消事实，保留注册，在下一周期重新核对。
                .onErrorResume(TimeoutException.class, ignored -> Mono.empty())
                .doFinally(ignored -> watch.singlePending.set(false));
    }

    private static final class Watch {
        private final CancellationTarget target;
        private final BooleanSupplier running;
        private final Sinks.One<Boolean> cancelled = Sinks.one();
        private final Sinks.Many<Boolean> singles = Sinks.many().unicast().onBackpressureBuffer();
        private final AtomicBoolean singlePending = new AtomicBoolean();
        private volatile boolean individualOnly;

        private Watch(CancellationTarget target, BooleanSupplier running) {
            this.target = target;
            this.running = running;
        }

        private void requestSingle() {
            // 每个注册最多一个待执行或在途的单条检查。
            if (singlePending.compareAndSet(false, true) && singles.tryEmitNext(true).isFailure()) {
                singlePending.set(false);
            }
        }
    }
}
