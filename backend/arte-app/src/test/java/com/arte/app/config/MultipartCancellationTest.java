package com.arte.app.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.server.adapter.DefaultServerWebExchange;
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver;
import org.springframework.web.server.session.DefaultWebSessionManager;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
    @TempDir
    Path storage;

    @Test
    void cancellationDeletesParsedFileWhileApplicationHandlerIsPending() throws Exception {
        var reader = new DefaultPartHttpMessageReader();
        reader.setMaxInMemorySize(16);
        reader.setFileStorageDirectory(storage);
        var codecs = ServerCodecConfigurer.create();
        codecs.defaultCodecs().multipartReader(new MultipartHttpMessageReader(reader));
        var request = MockServerHttpRequest.post("/tools/pdf/to-pic")
                .contentType(MediaType.parseMediaType("multipart/form-data; boundary=r6test"))
                .body("--r6test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"probe.pdf\"\r\n"
                        + "Content-Type: application/pdf\r\n\r\n" + "x".repeat(1024) + "\r\n--r6test--\r\n");
        var exchange = new DefaultServerWebExchange(request, new MockServerHttpResponse(),
                new DefaultWebSessionManager(), codecs, new AcceptHeaderLocaleContextResolver());
        var parsed = new CompletableFuture<FilePart>();
        var subscription = new WebConfig().cleanupCancelledMultipart().filter(exchange, current ->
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

    private long spillCount() throws IOException {
        try (var files = Files.list(storage)) {
            return files.filter(Files::isRegularFile).count();
        }
    }
}
