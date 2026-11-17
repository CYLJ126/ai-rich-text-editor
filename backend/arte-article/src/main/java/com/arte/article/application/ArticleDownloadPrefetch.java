package com.arte.article.application;

import com.arte.article.spi.ArticlePrivateObjectStore.ReadRequest;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.*;
import java.util.function.UnaryOperator;

/**
 * 限制正在预取和等待发送的七牛分块总数。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/17 13:13 ✾
 */
final class ArticleDownloadPrefetch implements AutoCloseable {

    private static final int MAX_PREFETCH = 8;
    private final Semaphore slots = new Semaphore(MAX_PREFETCH);
    private final ExecutorService workers = new ThreadPoolExecutor(0, MAX_PREFETCH, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("article-download-", 0).factory());

    Pending start(ReadRequest request, UnaryOperator<byte[]> verify) {
        if (!slots.tryAcquire()) return null;
        try {
            return new Pending(request, workers.submit(() -> verify.apply(request.read())));
        } catch (RejectedExecutionException rejected) {
            slots.release();
            return null;
        }
    }

    @Override
    public void close() {
        workers.shutdownNow();
    }

    final class Pending implements AutoCloseable {
        private final ReadRequest request;
        private final Future<byte[]> future;

        private Pending(ReadRequest request, Future<byte[]> future) {
            this.request = request;
            this.future = future;
        }

        byte[] await() throws IOException {
            try {
                return future.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Article download interrupted");
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                if (failure.getCause() instanceof Error cause) throw cause;
                throw new IOException("Article attachment prefetch failed", failure.getCause());
            }
        }

        @Override
        public void close() {
            try {
                if (!future.isDone()) {
                    request.cancel();
                    future.cancel(true);
                }
            } finally {
                slots.release();
            }
        }
    }
}
