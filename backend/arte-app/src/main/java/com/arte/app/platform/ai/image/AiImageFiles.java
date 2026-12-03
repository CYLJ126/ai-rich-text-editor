package com.arte.app.platform.ai.image;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * 图片处理使用的有界文件 I/O、摘要与临时工作目录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
final class AiImageFiles {
    static final int MIB = 1024 * 1024;
    static final int MAX_UPLOAD = 8 * MIB;
    static final int MAX_DERIVATIVE = 16 * MIB;
    static final int CHUNK = 256 * 1024;
    static final Scheduler IO = Schedulers.newBoundedElastic(6, 24, "ai-image");

    private AiImageFiles() {}

    static <T> Mono<T> blocking(java.util.concurrent.Callable<T> work) {
        return Mono.fromCallable(work).subscribeOn(IO);
    }

    static Mono<Path> temporary() {
        return blocking(() -> Files.createTempFile("arte-ai-image-", ".part"));
    }

    static Mono<Void> delete(Path file) {
        return blocking(() -> Files.deleteIfExists(file)).then();
    }

    static Mono<Void> removeAbandonedTemporaryFiles() {
        return blocking(() -> {
            Path directory = Path.of(System.getProperty("java.io.tmpdir"));
            Instant oldest = Instant.now().minus(Duration.ofHours(1));
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, "arte-ai-image-*.part")) {
                int removed = 0;
                for (Path file : entries) {
                    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(oldest)
                            && Files.deleteIfExists(file) && ++removed == 32) {
                        break;
                    }
                }
            }
            return true;
        }).then();
    }

    static void requireObjectKey(String key) {
        if (!validObjectKey(key)) {
            throw new IllegalArgumentException("Invalid AI image object key");
        }
    }

    static boolean validObjectKey(String key) {
        return key != null && key.matches("arte-ai/images/v1/[0-9a-f-]{36}/[0-9a-f-]{36}/(original|normalized)");
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static String digest(byte[] data) {
        return HexFormat.of().formatHex(sha256().digest(data));
    }

    static String digest(Path source) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream input = Files.newInputStream(source)) {
            byte[] chunk = new byte[CHUNK];
            for (int count; (count = input.read(chunk)) != -1;) {
                digest.update(chunk, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
