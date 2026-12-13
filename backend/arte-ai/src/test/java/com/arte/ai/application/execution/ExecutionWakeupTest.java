package com.arte.ai.application.execution;

import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.pojo.execution.ExecutionPayload;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExecutionWakeupTest {
    private static final ExecutionOwner OWNER = new ExecutionOwner("tenant", "space", "user");
    private static final String INVOCATION = "invocation";
    private static final Duration RECONCILE = Duration.ofSeconds(10);

    @Test
    void liveSubscriptionRecoversLostTerminalAndSkipsCaughtUpReplay() {
        var notifier = new LocalExecutionEventNotifier();
        var after = new AtomicLong();
        var durable = new AtomicLong();
        var reads = new AtomicInteger();
        var terminal = new ExecutionEvent<>(1, INVOCATION, null, 1, ExecutionEvent.Kind.TERMINAL, Instant.EPOCH,
                "terminal", 1, new ExecutionPayload.Terminal(Invocation.State.CANCELLED, null, null));
        StepVerifier.withVirtualTime(() -> new ExecutionEventSubscription(notifier).watch(OWNER, INVOCATION,
                        after::get, RECONCILE, RECONCILE, Mono::empty, sequence -> Mono.just(durable.get() > sequence),
                        () -> {
                            reads.incrementAndGet();
                            return durable.get() > after.get()
                                    ? Flux.<ExecutionEvent<?>>just(terminal).doOnNext(event -> after.set(event.sequence()))
                                    : Flux.empty();
                        }))
                .thenAwait(Duration.ofSeconds(1))
                .then(() -> durable.set(1))
                .thenAwait(RECONCILE).expectNext(terminal)
                .then(() -> notifier.publish(OWNER, INVOCATION, 1))
                .thenAwait(RECONCILE).then(() -> assertEquals(2, reads.get()))
                .thenCancel().verify(Duration.ofSeconds(3));
    }

    @Test
    void reconciliationChecksAuthorizationBeforeReadingSequence() {
        var reads = new AtomicInteger();
        StepVerifier.withVirtualTime(() -> new ExecutionEventSubscription(new LocalExecutionEventNotifier())
                        .watch(OWNER, INVOCATION, () -> 0, RECONCILE, RECONCILE,
                                () -> Mono.error(new IllegalStateException("revoked")),
                                ignored -> Mono.fromSupplier(() -> reads.incrementAndGet() > 0), Flux::empty))
                .thenAwait(RECONCILE).expectErrorMessage("revoked").verify(Duration.ofSeconds(3));
        assertEquals(0, reads.get());
    }

    @Test
    void cancellationWakeupChecksFactAndStopsWithoutWaitingForNextTick() {
        var monitor = new ExecutionCancellationMonitor();
        var committed = new AtomicBoolean();
        var reads = new AtomicInteger();
        var cancelled = new AtomicInteger();
        StepVerifier.withVirtualTime(() -> monitor.watch(OWNER, INVOCATION, Duration.ofSeconds(1),
                        () -> Mono.fromSupplier(() -> {
                            reads.incrementAndGet();
                            return committed.get();
                        }), cancelled::incrementAndGet))
                .then(() -> monitor.wake(OWNER, INVOCATION)).thenAwait(Duration.ofMillis(1))
                .then(() -> {
                    assertEquals(1, reads.get());
                    assertEquals(0, cancelled.get());
                    committed.set(true);
                    monitor.wake(OWNER, INVOCATION);
                }).thenAwait(Duration.ofMillis(1)).then(() -> assertEquals(1, cancelled.get()))
                .thenCancel().verify(Duration.ofSeconds(3));
    }

    @Test
    void cancellationStillChecksOnScheduleWithoutAnyNotification() {
        var cancelled = new AtomicInteger();
        StepVerifier.withVirtualTime(() -> new ExecutionCancellationMonitor().watch(OWNER, INVOCATION,
                        Duration.ofSeconds(1), () -> Mono.just(true), cancelled::incrementAndGet))
                .thenAwait(Duration.ofMillis(999)).then(() -> assertEquals(0, cancelled.get()))
                .thenAwait(Duration.ofMillis(1)).then(() -> assertEquals(1, cancelled.get()))
                .thenCancel().verify(Duration.ofSeconds(3));
    }
}
