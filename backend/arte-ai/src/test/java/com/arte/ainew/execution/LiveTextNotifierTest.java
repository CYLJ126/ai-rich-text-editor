package com.arte.ainew.execution;

import com.arte.ainew.application.execution.ExecutionEventBroadcast;
import com.arte.ainew.application.execution.LiveTextNotifier;
import com.arte.ainew.application.execution.LiveTextPublisher;
import com.arte.ainew.common.execution.LiveTextDelta;
import com.arte.ainew.pojo.execution.OutboxMessage;
import com.arte.core.pojo.platform.ExecutionOwner;
import org.junit.jupiter.api.Test;
import org.springframework.core.ResolvableType;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.codec.ServerSentEventHttpMessageWriter;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

public class LiveTextNotifierTest {
    private final ExecutionOwner owner = new ExecutionOwner("tenant", "workspace", "alice");

    private LiveTextDelta delta(int offset) {
        return new LiveTextDelta(owner, "invocation", "attempt", offset, "字");
    }

    @Test
    public void isolatesOwnersAndInvocationsAndDisposesListeners() {
        var bus = new LiveTextNotifier();
        StepVerifier.create(bus.watch(owner, "invocation"))
                .then(() -> {
                    bus.emit(new LiveTextDelta(new ExecutionOwner("tenant", "workspace", "bob"), "invocation", "attempt", 0, "不可见"));
                    bus.emit(new LiveTextDelta(owner, "another", "attempt", 0, "不可见"));
                    bus.emit(delta(0));
                }).expectNext(delta(0)).thenCancel().verify(Duration.ofSeconds(2));
        assertEquals(0, bus.subscriberCount());
    }

    @Test
    public void shortBurstPreservesEveryFragmentWithoutWaitingForDurableOutput() {
        var bus = new LiveTextNotifier();
        StepVerifier.create(bus.watch(owner, "invocation"), 0)
                .then(() -> {
                    for (int i = 0; i < 1000; i++) bus.emit(delta(i));
                })
                .thenRequest(1000).expectNextSequence(java.util.stream.IntStream.range(0, 1000).mapToObj(this::delta).toList())
                .thenCancel().verify(Duration.ofSeconds(2));
    }

    @Test
    public void stalledSubscriberHasBoundedBufferAndCanRecoverDiscardedPrefixFromDurableOutput() {
        var bus = new LiveTextNotifier();
        StepVerifier.create(bus.watch(owner, "invocation"), 0)
                .then(() -> {
                    for (int i = 0; i < LiveTextNotifier.CAPACITY + 10; i++) bus.emit(delta(i));
                })
                .thenRequest(LiveTextNotifier.CAPACITY)
                .expectNextSequence(java.util.stream.IntStream.range(10, LiveTextNotifier.CAPACITY + 10).mapToObj(this::delta).toList())
                .thenCancel().verify(Duration.ofSeconds(2));
        assertEquals(10, bus.bufferStatistics().countEvictions());
        assertEquals(0, bus.bufferStatistics().byteEvictions());
        assertEquals(0, bus.subscriberCount());
    }

    @Test
    public void overflowingUtf8BytesDropsOldestOnlyForTheStalledViewer() {
        var bus = new LiveTextNotifier();
        String text = "\"\\\n\u0001汉🙂".repeat(36);
        var fragments = new ArrayList<LiveTextDelta>();
        for (int offset = 0; offset < 300; offset++) {
            fragments.add(new LiveTextDelta(owner, "invocation", "attempt", offset * text.length(), text));
        }
        int firstRetained = fragments.size();
        int retainedBytes = 0;
        while (firstRetained > 0) {
            int next = fragments.get(firstRetained - 1).sseFrameBytes();
            if (retainedBytes + next > LiveTextNotifier.MAX_BUFFER_BYTES) break;
            retainedBytes += next;
            firstRetained--;
        }
        assertTrue(firstRetained > 0);
        var retained = fragments.subList(firstRetained, fragments.size());
        List<LiveTextDelta> fast = new ArrayList<>();
        var subscription = bus.watch(owner, "invocation").subscribe(fast::add);
        try {
            StepVerifier.create(bus.watch(owner, "invocation"), 0)
                    .then(() -> fragments.forEach(bus::emit))
                    .thenRequest(retained.size())
                    .expectNextSequence(retained)
                    .thenCancel().verify(Duration.ofSeconds(2));
            assertEquals(fragments, fast);
            var bounds = bus.bufferStatistics();
            assertEquals(firstRetained, bounds.byteEvictions());
            assertEquals(0, bounds.countEvictions());
            assertTrue(bounds.peakFrames() < LiveTextNotifier.CAPACITY);
            assertTrue(bounds.peakBytes() >= retainedBytes && bounds.peakBytes() <= LiveTextNotifier.MAX_BUFFER_BYTES);
        } finally {
            subscription.dispose();
        }
        assertEquals(0, bus.subscriberCount());
    }

    @Test
    public void previewWeightMatchesSpringUtf8Frame() {
        var delta = new LiveTextDelta(owner, "invocation", "attempt", 1024, "\"\\\n\u0001汉🙂");
        var response = new MockServerHttpResponse();
        var event = ServerSentEvent.builder(delta.sseData()).event(LiveTextDelta.SSE_EVENT).build();
        new ServerSentEventHttpMessageWriter().write(Mono.just(event),
                ResolvableType.forClassWithGenerics(ServerSentEvent.class, String.class), MediaType.TEXT_EVENT_STREAM,
                response, Map.of()).block(Duration.ofSeconds(2));
        byte[] actual = response.getBodyAsString().block(Duration.ofSeconds(2)).getBytes(StandardCharsets.UTF_8);
        assertEquals(actual.length, delta.sseFrameBytes());
    }

    @Test
    public void stalledBroadcastDoesNotBlockLocalTextOrGrowUnbounded() throws Exception {
        var bus = new LiveTextNotifier();
        var sent = new CopyOnWriteArrayList<LiveTextDelta>();
        var received = new CopyOnWriteArrayList<LiveTextDelta>();
        var gate = Sinks.<Void>one();
        var transport = new ExecutionEventBroadcast() {
            public Mono<Void> publish(OutboxMessage ignored) {
                return Mono.empty();
            }

            public Mono<Void> publishText(LiveTextDelta value) {
                sent.add(value);
                return gate.asMono();
            }
        };
        var publisher = new LiveTextPublisher(bus, transport);
        var watch = bus.watch(owner, "invocation").subscribe(received::add);
        publisher.start();
        try {
            bus.emit(delta(0));
            long end = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (sent.isEmpty() && System.nanoTime() < end) Thread.sleep(5);
            assertEquals(1, sent.size());
            for (int i = 1; i < 1000; i++) bus.emit(delta(i));
            assertEquals(1000, received.size());
            assertEquals(1, sent.size());
            gate.tryEmitEmpty();
            end = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (sent.size() < LiveTextPublisher.CAPACITY && System.nanoTime() < end) Thread.sleep(5);
            // 队列之外最多只有 concatMap 与 publishOn 各自预取的一个片段。
            assertTrue(sent.size() <= LiveTextPublisher.CAPACITY + 3);
            assertTrue(sent.size() >= LiveTextPublisher.CAPACITY);
        } finally {
            publisher.stop();
            watch.dispose();
        }
        assertFalse(publisher.isRunning());
        assertEquals(0, bus.subscriberCount());
    }

    @Test
    public void validatesOffsetAndFragmentSize() {
        assertThrows(IllegalArgumentException.class, () -> new LiveTextDelta(owner, "invocation", "attempt", -1, "字"));
        assertThrows(IllegalArgumentException.class, () -> new LiveTextDelta(owner, "invocation", "attempt", 0, "字".repeat(257)));
        assertThrows(IllegalArgumentException.class, () -> new LiveTextDelta(owner, "invocation", "attempt", 1_000_000, "字"));
    }
}
