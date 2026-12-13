package com.arte.ai.application.execution;

import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore.CancellationTarget;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

/** 取消提示与定时检查共用同一个持久事实查询。 */
@Slf4j
public final class ExecutionCancellationMonitor {
    private final LocalExecutionEventNotifier notifier = new LocalExecutionEventNotifier();
    private final Semaphore pendingBroadcasts = new Semaphore(32);
    private final ExecutionLookupStore lookups;
    private final ExecutionCancellationPoller poller;

    public ExecutionCancellationMonitor(ExecutionLookupStore lookups, Duration pollInterval) {
        this.lookups = lookups;
        var interval = pollInterval.compareTo(Duration.ofSeconds(1)) > 0 ? Duration.ofSeconds(1) : pollInterval;
        this.poller = new ExecutionCancellationPoller(lookups, interval);
    }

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

    Mono<Void> watch(ExecutionOwner owner, String id, BooleanSupplier running, Runnable onCancelled) {
        return Mono.defer(() -> {
            var hints = notifier.watch(owner, id).filter(hint -> hint != 0)
                    .publishOn(Schedulers.parallel(), 1)
                    .concatMap(ignored -> running.getAsBoolean() ? lookups.cancellationRequested(owner, id) : Mono.empty(), 1)
                    .filter(Boolean::booleanValue).next();
            return Mono.firstWithSignal(hints, poller.watch(new CancellationTarget(owner, id), running))
                    .doOnNext(ignored -> onCancelled.run())
                    // 发现取消只发信号，仍由派发流程完成收尾及状态转换。
                    .then(Mono.never());
        });
    }
}
