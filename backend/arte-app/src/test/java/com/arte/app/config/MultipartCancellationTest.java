package com.arte.app.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.server.adapter.DefaultServerWebExchange;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver;
import org.springframework.web.server.session.DefaultWebSessionManager;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * 验证连接取消后回收已解析的 WebFlux multipart 磁盘文件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/24 10:32 ✾
 */
class MultipartCancellationTest {
    private static final MediaType MULTIPART = MediaType.parseMediaType("multipart/form-data; boundary=r6test");

    @TempDir
    Path storage;

    private final WebConfig config = new WebConfig();

    @AfterEach
    void releaseScheduler() {
        config.disposeMultipartIo();
    }

    @Test
    void cancellationDeletesParsedFileWhileApplicationHandlerIsPending() throws Exception {
        var reader = new DefaultPartHttpMessageReader();
        reader.setMaxInMemorySize(16);
        reader.setFileStorageDirectory(storage);
        var codecs = ServerCodecConfigurer.create();
        codecs.defaultCodecs().multipartReader(new MultipartHttpMessageReader(reader));
        var request = MockServerHttpRequest.post("/tools/pdf/to-pic")
                .contentType(MULTIPART)
                .body("--r6test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"probe.pdf\"\r\n"
                        + "Content-Type: application/pdf\r\n\r\n" + "x".repeat(1024) + "\r\n--r6test--\r\n");
        var exchange = new DefaultServerWebExchange(request, new MockServerHttpResponse(),
                new DefaultWebSessionManager(), codecs, new AcceptHeaderLocaleContextResolver());
        var parsed = new CompletableFuture<FilePart>();
        var subscription = config.cleanupCancelledMultipart().filter(exchange, current ->
                current.getMultipartData().flatMap(parts -> {
                    parsed.complete(assertInstanceOf(FilePart.class, parts.getFirst("file")));
                    return Mono.never();
                })).subscribe(ignored -> {}, parsed::completeExceptionally);
        try {
            parsed.get(3, TimeUnit.SECONDS);
            assertEquals(1, spillCount());
        } finally {
            subscription.dispose();
        }
        await().atMost(Duration.ofSeconds(3)).until(() -> spillCount() == 0);
    }

    @Test
    void rejectsBeforeReadingBodyAndReadmitsAfterCancellation() {
        AtomicInteger bodySubscriptions = new AtomicInteger();
        WebHttpHandlerBuilder builder = WebHttpHandlerBuilder.webHandler(exchange -> exchange.getRequest().getBody().then());
        config.multipartAdmission().customize(builder);
        var handler = builder.build();
        List<Disposable> admitted = new ArrayList<>();
        try {
            for (int i = 0; i < 6; i++) {
                admitted.add(handler.handle(pendingUpload(bodySubscriptions), new MockServerHttpResponse()).subscribe());
            }
            assertEquals(6, bodySubscriptions.get());

            MockServerHttpResponse rejected = new MockServerHttpResponse();
            handler.handle(pendingUpload(bodySubscriptions), rejected).block(Duration.ofSeconds(1));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, rejected.getStatusCode());
            assertEquals(6, bodySubscriptions.get());

            admitted.getFirst().dispose();
            Disposable replacement = handler.handle(pendingUpload(bodySubscriptions), new MockServerHttpResponse()).subscribe();
            admitted.add(replacement);
            assertEquals(7, bodySubscriptions.get());
        } finally {
            admitted.forEach(Disposable::dispose);
        }
        MockServerHttpResponse response = new MockServerHttpResponse();
        handler.handle(MockServerHttpRequest.post("/tools/pdf/metadata").contentType(MULTIPART)
                        .body(Flux.defer(() -> {
                            bodySubscriptions.incrementAndGet();
                            return Flux.empty();
                        })), response)
                .block(Duration.ofSeconds(1));
        assertEquals(8, bodySubscriptions.get());
    }

    private MockServerHttpRequest pendingUpload(AtomicInteger subscriptions) {
        return MockServerHttpRequest.post("/tools/pdf/metadata").contentType(MULTIPART)
                .body(Flux.defer(() -> {
                    subscriptions.incrementAndGet();
                    return Flux.never();
                }));
    }

    private long spillCount() throws IOException {
        try (var files = Files.list(storage)) {
            return files.filter(Files::isRegularFile).count();
        }
    }
}
