package com.arte.ai.application.execution;

import com.arte.core.pojo.platform.ExecutionOwner;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** 取消提示与定时检查共用同一个持久事实查询。 */
@Slf4j
public final class ExecutionCancellationMonitor {
    private final LocalExecutionEventNotifier notifier = new LocalExecutionEventNotifier();
    private final Semaphore pendingBroadcasts = new Semaphore(32);

    public void wake(ExecutionOwner owner, String id) {
        notifier.publish(owner, id, 1);
    }

    /** 已提交的取消回执可立即返回，远端提示失败或积压由查询周期兜底。 */
    public void committed(ExecutionOwner owner, String id, ExecutionEventBroadcast broadcast) {
        wake(owner, id);
        if (!pendingBroadcasts.tryAcquire()) return;
        Mono.defer(() -> broadcast.publishCancellationWakeup(owner, id))
                .subscribeOn(Schedulers.parallel())
                .doFinally(ignored -> pendingBroadcasts.release())
                .subscribe(ignored -> {}, error -> log.warn("AI cancellation wakeup failed, type={}", error.getClass().getName()));
    }

    Mono<Void> watch(ExecutionOwner owner, String id, Duration interval, Supplier<Mono<Boolean>> cancelled,
                     Runnable onCancelled) {
        return Mono.defer(() -> {
            var detected = new AtomicBoolean();
            var hints = notifier.watch(owner, id).filter(hint -> hint != 0)
                    .publishOn(Schedulers.parallel(), 1);
            return Flux.merge(1, hints, Flux.interval(interval).onBackpressureLatest())
                    .concatMap(ignored -> detected.get() ? Mono.empty() : cancelled.get().doOnNext(requested -> {
                        if (requested) {
                            detected.set(true);
                            onCancelled.run();
                        }
                    }), 1).then();
        });
    }
}
