package com.arte.ai.application.execution;

import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore.CancellationTarget;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.context.Context;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** 运行中的调用共享一个定时检查，所有结果只发送给本次读取的等待者。 */
final class ExecutionCancellationPoller {
    private final ExecutionLookupStore lookups;
    private final Set<Watch> active = ConcurrentHashMap.newKeySet();
    private final Flux<Long> ticks;

    ExecutionCancellationPoller(ExecutionLookupStore lookups, Duration interval) {
        this.lookups = lookups;
        ticks = Flux.defer(() -> Flux.interval(interval)).onBackpressureLatest()
                .concatMap(tick -> checkActive().thenReturn(tick), 1)
                // 多个调用共用定时器，读取不能继承首个订阅者的事务或 trace。
                .contextWrite(ignored -> Context.empty())
                .publish().refCount(1);
    }

    Mono<Boolean> watch(CancellationTarget target, BooleanSupplier running) {
        return Mono.defer(() -> {
            var watch = new Watch(target, running, Sinks.one());
            active.add(watch);
            return Mono.firstWithSignal(watch.cancelled().asMono(), ticks.then(Mono.<Boolean>never()))
                    .doFinally(ignored -> active.remove(watch));
        });
    }

    private Mono<Void> checkActive() {
        return Flux.fromIterable(List.copyOf(active)).filter(watch -> watch.running().getAsBoolean())
                .buffer(ExecutionLookupStore.MAX_CANCELLATION_BATCH)
                .flatMap(this::checkBatch).then();
    }

    private Mono<Void> checkBatch(List<Watch> watches) {
        if (watches.size() == 1) return checkOne(watches.getFirst());
        var targets = watches.stream().map(Watch::target).collect(Collectors.toSet());
        return Mono.defer(() -> lookups.cancelledInvocations(targets))
                .doOnNext(cancelled -> watches.forEach(watch -> {
                    if (cancelled.contains(watch.target())) watch.cancelled().tryEmitValue(true);
                })).then()
                // 单条记录异常时沿用逐调用结果，避免让同批其他任务一起失败。
                .onErrorResume(error -> Flux.fromIterable(watches).flatMap(this::checkOne).then());
    }

    private Mono<Void> checkOne(Watch watch) {
        return Mono.defer(() -> {
            if (!active.contains(watch) || !watch.running().getAsBoolean()) return Mono.empty();
            return lookups.cancellationRequested(watch.target().owner(), watch.target().invocationId())
                    .doOnNext(cancelled -> {
                        if (cancelled) watch.cancelled().tryEmitValue(true);
                    }).then();
        }).onErrorResume(error -> {
            watch.cancelled().tryEmitError(error);
            return Mono.empty();
        });
    }

    private record Watch(CancellationTarget target, BooleanSupplier running, Sinks.One<Boolean> cancelled) { }
}
