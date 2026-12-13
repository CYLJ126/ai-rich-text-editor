package com.arte.ai.application.execution;

import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** 合并实时提示与对账提示，在授权的订阅内串行执行回放。 */
final class ExecutionEventSubscription {
    private final LocalExecutionEventNotifier notifier;
    ExecutionEventSubscription(LocalExecutionEventNotifier notifier) {
        this.notifier = notifier;
    }

    Flux<ExecutionEvent<?>> watch(ExecutionOwner owner, String id, LongSupplier after,
                                 Duration firstCheck, Duration interval, Supplier<Mono<Void>> authorize,
                                 LongFunction<Mono<Boolean>> hasEventsAfter,
                                 Supplier<Flux<ExecutionEvent<?>>> drain) {
        var notifications = notifier.watch(owner, id).publishOn(Schedulers.parallel(), 1);
        var reconcile = Flux.interval(firstCheck, interval).onBackpressureLatest()
                .concatMap(tick -> authorize.get()
                        .then(Mono.defer(() -> hasEventsAfter.apply(after.getAsLong())))
                        .filter(Boolean::booleanValue).map(lagging -> 0L), 1);
        return Flux.merge(1, notifications, reconcile)
                .filter(hint -> hint == 0L || hint > after.getAsLong())
                .concatMap(hint -> drain.get(), 1);
    }
}
