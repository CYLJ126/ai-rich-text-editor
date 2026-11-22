package com.arte.ainew.application.execution;

import com.arte.ainew.common.execution.LiveTextDelta;
import com.arte.core.pojo.platform.ExecutionOwner;
import lombok.Setter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.AbstractQueue;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * 只负责实时文字预览。模型回调不等待 JDBC、Redis 或浏览器；每个观看者有界缓存短暂突发，
 * 缺口由耐久事件补齐。授权及连接期限由事件服务检查；按完整 owner/id 隔离，不缓存整段正文。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/8 05:00 ✾
 */
public final class LiveTextNotifier {

    public static final int CAPACITY = 1024;
    public static final int MAX_BUFFER_BYTES = 128 * 1024;

    private record Listener(ExecutionOwner owner, String id, Sinks.Many<Preview> sink) {
    }

    private final Set<Listener> listeners = new HashSet<>();
    private final LongAccumulator peakFrames = new LongAccumulator(Long::max, 0);
    private final LongAccumulator peakBytes = new LongAccumulator(Long::max, 0);
    private final LongAdder byteEvictions = new LongAdder();
    private final LongAdder countEvictions = new LongAdder();

    @Setter
    private volatile Consumer<LiveTextDelta> broadcaster = ignored -> {
    };

    public int subscriberCount() {
        synchronized (listeners) {
            return listeners.size();
        }
    }

    public Flux<LiveTextDelta> watch(ExecutionOwner owner, String id) {
        return Flux.defer(() -> {
            var queue = new PreviewQueue();
            var sink = Sinks.many().unicast().onBackpressureBuffer(queue);
            var listener = new Listener(owner, id, sink);
            synchronized (listeners) {
                listeners.add(listener);
            }
            return sink.asFlux().map(Preview::delta).doFinally(signal -> {
                queue.close();
                synchronized (listeners) {
                    listeners.remove(listener);
                }
            });
        });
    }

    public BufferStatistics bufferStatistics() {
        return new BufferStatistics(peakFrames.get(), peakBytes.get(), byteEvictions.sum(), countEvictions.sum());
    }

    public void emit(LiveTextDelta delta) {
        receive(delta);
        broadcaster.accept(delta);
    }

    /**
     * Redis 回送也可能重复；不再次广播，浏览器通过 offset 去重。
     */
    public void receive(LiveTextDelta delta) {
        List<Listener> snapshot;
        synchronized (listeners) {
            snapshot = List.copyOf(listeners);
        }
        Preview preview = null;
        for (var listener : snapshot) {
            if (listener.owner().equals(delta.owner()) && listener.id().equals(delta.executionId())) {
                if (preview == null) preview = new Preview(delta, delta.sseFrameBytes());
                // Redis 回送与本地发送竞争时预览尽力交付，耐久流保留原序列。
                listener.sink().tryEmitNext(preview);
            }
        }
    }

    /**
     * 进程内各观看队列的单连接峰值及溢出丢弃计数，不含文本、身份和调用标识。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/22 10:30 ✾
     */
    public record BufferStatistics(long peakFrames, long peakBytes, long byteEvictions, long countEvictions) {
    }

    /**
     * 预览片段和对应完整 UTF-8 SSE 帧的字节数。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/22 10:30 ✾
     */
    private record Preview(LiveTextDelta delta, int bytes) {
    }

    /**
     * 单个观看者的有界队列，满时淘汰最早的预览。取消后拒绝迟到的发布。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/22 10:30 ✾
     */
    private final class PreviewQueue extends AbstractQueue<Preview> {
        private final ArrayDeque<Preview> entries = new ArrayDeque<>();
        private int queuedBytes;
        private boolean closed;

        @Override
        public synchronized boolean offer(Preview preview) {
            if (closed) return false;
            if (preview.bytes() > MAX_BUFFER_BYTES) {
                byteEvictions.increment();
                return false;
            }
            while (queuedBytes + preview.bytes() > MAX_BUFFER_BYTES || entries.size() >= CAPACITY) {
                if (queuedBytes + preview.bytes() > MAX_BUFFER_BYTES) byteEvictions.increment();
                else countEvictions.increment();
                queuedBytes -= entries.removeFirst().bytes();
            }
            entries.addLast(preview);
            queuedBytes += preview.bytes();
            peakFrames.accumulate(entries.size());
            peakBytes.accumulate(queuedBytes);
            return true;
        }

        @Override
        public synchronized Preview poll() {
            var preview = entries.pollFirst();
            if (preview != null) queuedBytes -= preview.bytes();
            return preview;
        }

        @Override
        public synchronized Preview peek() {
            return entries.peekFirst();
        }

        @Override
        public synchronized int size() {
            return entries.size();
        }

        @Override
        public synchronized Iterator<Preview> iterator() {
            return List.copyOf(entries).iterator();
        }

        @Override
        public synchronized void clear() {
            entries.clear();
            queuedBytes = 0;
        }

        private synchronized void close() {
            closed = true;
            clear();
        }
    }
}
