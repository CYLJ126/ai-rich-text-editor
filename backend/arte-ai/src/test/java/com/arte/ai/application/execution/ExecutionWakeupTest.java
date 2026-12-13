package com.arte.ai.application.execution;

import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.pojo.execution.Attempt;
import com.arte.ai.pojo.execution.ExecutionPayload;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore.CancellationTarget;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        var committed = new AtomicBoolean();
        var reads = new AtomicInteger();
        var cancelled = new AtomicInteger();
        var monitor = new ExecutionCancellationMonitor(new CancellationLookup(target -> {
            reads.incrementAndGet();
            return Mono.just(committed.get());
        }, ignored -> Mono.error(new AssertionError("Only one registration"))), Duration.ofSeconds(1));
        StepVerifier.withVirtualTime(() -> monitor.watch(OWNER, INVOCATION, () -> true, cancelled::incrementAndGet))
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
        var monitor = new ExecutionCancellationMonitor(new CancellationLookup(target -> Mono.just(true),
                ignored -> Mono.error(new AssertionError("Only one registration"))), Duration.ofSeconds(10));
        StepVerifier.withVirtualTime(() -> monitor.watch(OWNER, INVOCATION, () -> true, cancelled::incrementAndGet))
                .thenAwait(Duration.ofMillis(999)).then(() -> assertEquals(0, cancelled.get()))
                .thenAwait(Duration.ofMillis(1)).then(() -> assertEquals(1, cancelled.get()))
                .thenCancel().verify(Duration.ofSeconds(3));
    }

    @Test
    void staggeredSubscriptionsShareTheNextTickAndOnlyTheMatchingOwnerStops() {
        var other = new ExecutionOwner("tenant", "space", "other");
        var cancelled = new AtomicInteger();
        var otherCancelled = new AtomicInteger();
        var batchReads = new AtomicInteger();
        var singleReads = new AtomicInteger();
        var lookups = new CancellationLookup(target -> {
            singleReads.incrementAndGet();
            return Mono.just(false);
        }, targets -> {
            batchReads.incrementAndGet();
            assertEquals(Set.of(new CancellationTarget(OWNER, INVOCATION), new CancellationTarget(other, INVOCATION)), targets);
            return Mono.just(Set.of(new CancellationTarget(other, INVOCATION)));
        });
        var monitor = new ExecutionCancellationMonitor(lookups, Duration.ofMillis(500));
        StepVerifier.withVirtualTime(() -> Mono.when(
                        monitor.watch(OWNER, INVOCATION, () -> true, cancelled::incrementAndGet),
                        Mono.delay(Duration.ofMillis(180)).then(monitor.watch(other, INVOCATION, () -> true, otherCancelled::incrementAndGet))))
                .thenAwait(Duration.ofMillis(499)).then(() -> assertEquals(0, batchReads.get()))
                .thenAwait(Duration.ofMillis(1)).then(() -> {
                    assertEquals(1, batchReads.get());
                    assertEquals(0, cancelled.get());
                    assertEquals(1, otherCancelled.get());
                }).thenAwait(Duration.ofMillis(500)).then(() -> assertEquals(1, singleReads.get()))
                .thenCancel().verify(Duration.ofSeconds(3));
    }

    @Test
    void batchFailureIsCheckedIndividuallyAndDoesNotFailAnUnrelatedWatcher() {
        var targetFailure = new IllegalStateException("one corrupted record");
        var firstError = new AtomicInteger();
        var secondCancellation = new AtomicInteger();
        var reads = new AtomicInteger();
        var lookups = new CancellationLookup(target -> {
            reads.incrementAndGet();
            return target.invocationId().equals(INVOCATION) ? Mono.error(targetFailure) : Mono.just(true);
        }, targets -> Mono.error(new IllegalStateException("batch failed")));
        var monitor = new ExecutionCancellationMonitor(lookups, Duration.ofSeconds(1));
        StepVerifier.withVirtualTime(() -> Mono.when(
                        monitor.watch(OWNER, INVOCATION, () -> true, () -> { throw new AssertionError("No cancel fact"); })
                                .onErrorResume(error -> {
                                    assertEquals(targetFailure, error);
                                    firstError.incrementAndGet();
                                    return Mono.empty();
                                }),
                        monitor.watch(OWNER, "other-invocation", () -> true, secondCancellation::incrementAndGet)))
                .thenAwait(Duration.ofSeconds(1)).then(() -> {
                    assertEquals(2, reads.get());
                    assertEquals(1, firstError.get());
                    assertEquals(1, secondCancellation.get());
                }).thenCancel().verify(Duration.ofSeconds(3));
    }

    @Test
    void timedOutBatchLetsOtherCallsContinueEvenWhileOneFallbackIsStuck() {
        var committed = new AtomicBoolean();
        var batchAborted = new AtomicBoolean();
        var slowAborted = new AtomicInteger();
        var slowReads = new AtomicInteger();
        var fastCancelled = new AtomicInteger();
        var lateCancelled = new AtomicInteger();
        var lookups = new CancellationLookup(target -> {
            if (target.invocationId().equals(INVOCATION)) {
                slowReads.incrementAndGet();
                return Mono.<Boolean>never().doOnCancel(slowAborted::incrementAndGet);
            }
            return Mono.just(committed.get());
        }, targets -> {
            assertEquals(Set.of(new CancellationTarget(OWNER, INVOCATION), new CancellationTarget(OWNER, "fast")), targets);
            return Mono.<Set<CancellationTarget>>never().doOnCancel(() -> batchAborted.set(true));
        });
        var monitor = new ExecutionCancellationMonitor(lookups, Duration.ofSeconds(1));
        StepVerifier.withVirtualTime(() -> Mono.when(
                        monitor.watch(OWNER, INVOCATION, () -> true, () -> { throw new AssertionError("No cancel fact"); }),
                        monitor.watch(OWNER, "fast", () -> true, fastCancelled::incrementAndGet),
                        Mono.delay(Duration.ofMillis(1700)).then(monitor.watch(OWNER, "late", () -> true, lateCancelled::incrementAndGet))))
                .thenAwait(Duration.ofMillis(1100)).then(() -> committed.set(true))
                .thenAwait(Duration.ofMillis(399)).then(() -> assertEquals(0, fastCancelled.get()))
                .thenAwait(Duration.ofMillis(1)).then(() -> {
                    assertTrue(batchAborted.get());
                    assertEquals(1, fastCancelled.get());
                    assertEquals(1, slowReads.get());
                })
                .thenAwait(Duration.ofMillis(375)).then(() -> {
                    assertEquals(1, slowAborted.get());
                    assertEquals(1, slowReads.get());
                })
                .thenAwait(Duration.ofMillis(125)).then(() -> {
                    assertEquals(1, lateCancelled.get());
                    assertEquals(2, slowReads.get());
                }).thenCancel().verify(Duration.ofSeconds(3));
        assertEquals(2, slowAborted.get());
    }

    @Test
    void storageTimeoutIsRetriedOnNextTickWithoutNotification() {
        var reads = new AtomicInteger();
        var cancelled = new AtomicInteger();
        var monitor = new ExecutionCancellationMonitor(new CancellationLookup(
                target -> reads.incrementAndGet() == 1 ? Mono.error(new TimeoutException()) : Mono.just(true),
                targets -> Mono.error(new AssertionError("Only one registration"))), Duration.ofSeconds(1));
        StepVerifier.withVirtualTime(() -> monitor.watch(OWNER, INVOCATION, () -> true, cancelled::incrementAndGet))
                .thenAwait(Duration.ofMillis(1999)).then(() -> {
                    assertEquals(1, reads.get());
                    assertEquals(0, cancelled.get());
                })
                .thenAwait(Duration.ofMillis(1)).then(() -> assertEquals(1, cancelled.get()))
                .thenAwait(Duration.ofSeconds(2)).then(() -> assertEquals(2, reads.get()))
                .thenCancel().verify(Duration.ofSeconds(3));
    }

    @Test
    void losingOwnershipDuringPoolWaitDisposesPendingLookupWithoutRetry() {
        var reads = new AtomicInteger();
        var aborted = new AtomicInteger();
        var monitor = new ExecutionCancellationMonitor(new CancellationLookup(target -> {
            reads.incrementAndGet();
            return Mono.<Boolean>never().doOnCancel(aborted::incrementAndGet);
        }, targets -> Mono.error(new AssertionError("Only one registration"))), Duration.ofSeconds(1));
        StepVerifier.withVirtualTime(() -> monitor
                        .watch(OWNER, INVOCATION, () -> true, () -> { throw new AssertionError("No cancel fact"); })
                        .takeUntilOther(Mono.delay(Duration.ofMillis(1100)))
                        .then(Mono.delay(Duration.ofSeconds(3))))
                .thenAwait(Duration.ofSeconds(5)).expectNext(0L).verifyComplete();
        assertEquals(1, reads.get());
        assertEquals(1, aborted.get());
    }

    @Test
    void timedOutCallsStayOnIndividualChecksUntilTheyFinish() {
        var batches = new AtomicInteger();
        var singles = new AtomicInteger();
        var lookups = new CancellationLookup(target -> {
            singles.incrementAndGet();
            return Mono.just(false);
        }, targets -> {
            batches.incrementAndGet();
            return Mono.never();
        });
        var monitor = new ExecutionCancellationMonitor(lookups, Duration.ofSeconds(1));
        StepVerifier.withVirtualTime(() -> Mono.when(
                        monitor.watch(OWNER, INVOCATION, () -> true, () -> {}),
                        monitor.watch(OWNER, "other", () -> true, () -> {})))
                .thenAwait(Duration.ofSeconds(3)).then(() -> {
                    assertEquals(1, batches.get());
                    assertEquals(6, singles.get());
                }).thenCancel().verify(Duration.ofSeconds(3));
    }

    private record CancellationLookup(Function<CancellationTarget, Mono<Boolean>> single,
                                      Function<Set<CancellationTarget>, Mono<Set<CancellationTarget>>> batch)
            implements ExecutionLookupStore {
        @Override
        public Mono<Invocation> find(ExecutionOwner owner, String invocationId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Mono<Attempt> findAttempt(ExecutionOwner owner, String invocationId, String attemptId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId) {
            return single.apply(new CancellationTarget(owner, invocationId));
        }

        @Override
        public Mono<Set<CancellationTarget>> cancelledInvocations(Set<CancellationTarget> targets) {
            return batch.apply(targets);
        }
    }
}
