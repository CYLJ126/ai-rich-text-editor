package com.arte.app.platform.ai.image;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证本地对象不可覆盖、失败文件隔离，以及七牛连接按完整配置组选择。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:50 ✾
 */
class AiImageStorageTest {

    @TempDir Path temporary;

    @Test
    void publishesOnlyCompleteLocalFilesAndKeepsTheFirstVersion() throws Exception {
        Path root = temporary.resolve("images");
        AiLocalImages files = new AiLocalImages("local", root.toString());
        Path source = Files.write(temporary.resolve("image"), new byte[] {1, 2, 3});
        String id = UUID.randomUUID().toString();
        String attempt = UUID.randomUUID().toString();
        String original = R2dbcAiImages.objectKey(id, attempt, false);
        String derivative = R2dbcAiImages.objectKey(id, attempt, true);

        assertThrows(AiUploadFailure.class, () -> files.write(original, source, 5));
        assertEquals(404, assertThrows(AiUploadFailure.class, () -> files.open(original, 3)).status);
        files.write(original, source, 3);
        Files.write(source, new byte[] {3, 2, 1});
        files.write(original, source, 3);

        AiLocalImages reopened = new AiLocalImages("qiniu", root.toString());
        try (InputStream stream = reopened.open(original, 3)) {
            assertArrayEquals(new byte[] {1, 2, 3}, stream.readAllBytes());
        }
        assertThrows(AiUploadFailure.class, () -> reopened.open(original, 2));
        reopened.write(derivative, source, 3);
        Path interrupted = Files.createTempFile(root.resolve(original).getParent(), "original-", ".part");
        reopened.delete(original);
        assertFalse(Files.exists(interrupted));
        assertTrue(Files.isRegularFile(root.resolve(derivative)));
        reopened.delete(derivative);
        reopened.delete(original);
        assertFalse(Files.exists(root.resolve(original).getParent()));
    }

    @Test
    void rejectsUncontrolledObjectPathsAndUnavailableRoots() {
        Path root = temporary.resolve("images");
        AiLocalImages files = new AiLocalImages("local", root.toString());
        assertThrows(IllegalArgumentException.class, () -> files.open("../image", 1));
        AiLocalImages inaccessible = new AiLocalImages("qiniu", temporary.resolve("missing").toString());
        String object = R2dbcAiImages.objectKey(UUID.randomUUID().toString(), UUID.randomUUID().toString(), false);
        assertEquals(503, assertThrows(AiUploadFailure.class, () -> inaccessible.delete(object)).status);
    }

    @Test
    void usesArticleQiniuConfigurationEvenWhenArticleUploadsAreLocal() {
        MockEnvironment settings = new MockEnvironment()
                .withProperty("arte.article.writing.enabled", "false")
                .withProperty("arte.article.attachments.storage", "local")
                .withProperty("arte.article.attachments.qiniu.access-key", "test-access")
                .withProperty("arte.article.attachments.qiniu.secret-key", "test-secret")
                .withProperty("arte.article.attachments.qiniu.bucket", "test-private-bucket")
                .withProperty("arte.article.attachments.qiniu.domain", "https://private.example.test");
        assertDoesNotThrow(() -> new AiQiniuImages("qiniu", settings));
        settings.setProperty("arte.ai.images.qiniu.bucket", "other-bucket");
        assertThrows(IllegalStateException.class, () -> new AiQiniuImages("qiniu", settings));

        settings.setProperty("arte.ai.images.qiniu.access-key", "ai-access");
        settings.setProperty("arte.ai.images.qiniu.secret-key", "ai-secret");
        settings.setProperty("arte.ai.images.qiniu.origin", "https://ai.example.test");
        settings.setProperty("arte.article.attachments.qiniu.domain", "http://invalid.example.test");
        assertDoesNotThrow(() -> new AiQiniuImages("qiniu", settings));
        assertThrows(IllegalStateException.class, () -> new AiQiniuImages("qiniu", new MockEnvironment()));
        assertDoesNotThrow(() -> new AiQiniuImages("local", new MockEnvironment()));
    }
}
