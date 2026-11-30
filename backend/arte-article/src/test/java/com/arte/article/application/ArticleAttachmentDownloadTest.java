package com.arte.article.application;

import com.arte.article.infrastructure.ArticleAttachmentStore;
import com.arte.article.infrastructure.ArticleAttachmentStore.Content;
import com.arte.article.infrastructure.ArticleAttachmentStore.Part;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.article.spi.ArticlePrivateObjectStore.ReadRequest;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleAttachmentService.PART_BYTES;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_READ;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ArticleAttachmentDownloadTest {

    @Test
    void prefetchesOnlyOnePartWhileTheClientIsSlow() throws Exception {
        try (var fixture = new DownloadFixture(); var writer = Executors.newSingleThreadExecutor()) {
            var firstFlush = new CountDownLatch(1);
            var allowFirstFlush = new CountDownLatch(1);
            var secondFetched = new CountDownLatch(1);
            var second = fixture.prefetch(1);
            when(second.read()).thenAnswer(call -> {
                secondFetched.countDown();
                return fixture.parts[1];
            });
            var written = new ArrayList<Byte>();
            OutputStream slow = new OutputStream() {
                @Override
                public void write(int value) {
                    fail("expected a part write");
                }

                @Override
                public void write(byte[] bytes, int start, int count) {
                    written.add(bytes[start]);
                }

                @Override
                public void flush() throws IOException {
                    if (written.size() == 1) {
                        firstFlush.countDown();
                        await(allowFirstFlush);
                    }
                }
            };
            var download = writer.submit(() -> {
                fixture.download().transfer().write(0, fixture.size, slow);
                return null;
            });
            try {
                await(firstFlush);
                await(secondFetched);
                verify(fixture.objects, never()).prepareRead(fixture.key(2), 1);
                verify(fixture.objects, never()).read(fixture.key(2), 1);
            } finally {
                allowFirstFlush.countDown();
            }
            download.get(5, TimeUnit.SECONDS);
            assertEquals(List.of((byte) 3, (byte) 7, (byte) 11), written);
            verify(second, never()).cancel();
        }
    }

    @Test
    void rangeReadsOnlyTheTwoIntersectingParts() throws Exception {
        try (var fixture = new DownloadFixture()) {
            var output = new ByteArrayOutputStream();
            fixture.download().transfer().write(PART_BYTES - 2L, 4, output);
            assertArrayEquals(new byte[]{3, 3, 7, 7}, output.toByteArray());
            verify(fixture.objects).read(fixture.key(0), PART_BYTES);
            verify(fixture.objects).prepareRead(fixture.key(1), PART_BYTES);
            verify(fixture.objects, never()).prepareRead(fixture.key(2), 1);
            verify(fixture.objects, never()).read(fixture.key(2), 1);
        }
    }

    @Test
    void aFailedClientFlushCancelsTheInFlightObjectRequest() throws Exception {
        try (var fixture = new DownloadFixture()) {
            var started = new CountDownLatch(1);
            var cancelled = new CountDownLatch(1);
            var next = fixture.prefetch(1);
            when(next.read()).thenAnswer(call -> {
                started.countDown();
                await(cancelled);
                return fixture.parts[1];
            });
            doAnswer(call -> {
                cancelled.countDown();
                return null;
            }).when(next).cancel();
            OutputStream disconnected = new OutputStream() {
                @Override
                public void write(int value) {
                    fail("expected a part write");
                }

                @Override
                public void write(byte[] bytes, int offset, int length) {
                }

                @Override
                public void flush() throws IOException {
                    await(started);
                    throw new IOException("client disconnected");
                }
            };
            var failure = assertThrows(IOException.class,
                    () -> fixture.download().transfer().write(0, fixture.size, disconnected));
            assertEquals("client disconnected", failure.getMessage());
            verify(next).cancel();
            verify(fixture.objects, never()).prepareRead(fixture.key(2), 1);
        }
    }

    @Test
    void completedPrefetchesStillOccupySlotsUntilTheWriterConsumesThem() throws Exception {
        try (var prefetch = new ArticleDownloadPrefetch()) {
            var request = mock(ReadRequest.class);
            byte[] part = {1};
            when(request.read()).thenReturn(part);
            var pending = new ArrayList<ArticleDownloadPrefetch.Pending>();
            try {
                for (int i = 0; i < 8; i++) {
                    var next = prefetch.start(request, bytes -> bytes);
                    assertNotNull(next);
                    pending.add(next);
                    assertArrayEquals(part, next.await());
                }
                assertNull(prefetch.start(request, bytes -> bytes));
            } finally {
                pending.forEach(ArticleDownloadPrefetch.Pending::close);
            }
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out waiting for download");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private static final class DownloadFixture implements AutoCloseable {
        private static final String ID = "video";
        private final Scope scope = new Scope("tenant", "space");
        private final TrustedActor actor = mock(TrustedActor.class);
        private final ArticlePrivateObjectStore objects = mock(ArticlePrivateObjectStore.class);
        private final ArticleAttachmentService service;
        private final byte[][] parts = {new byte[PART_BYTES], new byte[PART_BYTES], {11}};
        private final int size = 2 * PART_BYTES + 1;

        private DownloadFixture() {
            var transactions = mock(SynchronousTransactionRunner.class);
            when(transactions.readOnly(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
            var commands = mock(ArticleOrganizationCommands.class);
            when(commands.allows(eq(actor), eq(scope), any(), eq(ARTICLE_ATTACHMENT_READ))).thenReturn(true);
            var store = mock(ArticleAttachmentStore.class);
            when(store.content(scope, ID)).thenReturn(Optional.of(new Content("video.mp4", "video/mp4", size, "", "EXTERNAL_PARTS")));
            Arrays.fill(parts[0], (byte) 3);
            Arrays.fill(parts[1], (byte) 7);
            for (int index = 0; index < parts.length; index++) {
                byte[] bytes = parts[index];
                String digest = ArticleAnchors.digest(bytes);
                when(store.part(ID, index)).thenReturn(Optional.of(new Part(digest, null)));
                when(store.externalPartDigest(ID, index)).thenReturn(Optional.of(digest));
                when(objects.read(key(index), bytes.length)).thenReturn(bytes);
                prefetch(index);
            }
            service = new ArticleAttachmentService(store, null, commands, null, null, transactions, objects);
        }

        private ReadRequest prefetch(int index) {
            byte[] bytes = parts[index];
            var request = mock(ReadRequest.class);
            when(request.read()).thenReturn(bytes);
            when(objects.prepareRead(key(index), bytes.length)).thenReturn(Optional.of(request));
            return request;
        }

        private String key(int index) {
            return "arte-article/v1/" + ArticleAnchors.digest((ID + "/part/" + index).getBytes(StandardCharsets.UTF_8));
        }

        private ArticleAttachmentService.Download download() {
            return service.download(actor, scope, ID, null, null, null);
        }

        @Override
        public void close() {
            service.close();
        }
    }
}
