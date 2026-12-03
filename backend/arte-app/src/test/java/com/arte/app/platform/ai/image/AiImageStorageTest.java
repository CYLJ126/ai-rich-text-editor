package com.arte.app.platform.ai.image;

import com.qiniu.common.QiniuException;
import com.qiniu.storage.BucketManager;
import com.qiniu.storage.model.BucketInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;
import org.springframework.mock.env.MockEnvironment;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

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
        MockEnvironment settings = articleQiniuSettings();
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

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void readsThroughTheBoundHttpsDomainUsingTheBucketAccessMode(int privateFlag) throws Exception {
        BucketInfo info = mock(BucketInfo.class);
        when(info.getPrivate()).thenReturn(privateFlag);
        try (MockedConstruction<BucketManager> managers = mockConstruction(BucketManager.class, (manager, context) -> {
            when(manager.getBucketInfo("test-bucket")).thenReturn(info);
            when(manager.domainList("test-bucket")).thenReturn(new String[] {"images.example.test"});
        })) {
            AiQiniuImages qiniu = new AiQiniuImages("qiniu", articleQiniuSettings());
            String key = R2dbcAiImages.objectKey(UUID.randomUUID().toString(), UUID.randomUUID().toString(), false);
            URI url = URI.create(qiniu.downloadUrl(key));
            assertEquals("https", url.getScheme());
            assertEquals("images.example.test", url.getHost());
            assertEquals("/" + key, url.getPath());
            if (privateFlag == 1) {
                assertTrue(url.getRawQuery().contains("token="));
            } else {
                assertNull(url.getRawQuery());
            }
            BucketManager manager = managers.constructed().getFirst();
            assertEquals(503, assertThrows(AiUploadFailure.class, () -> qiniu.delete(key)).status);
            QiniuException missing = mock(QiniuException.class);
            when(missing.code()).thenReturn(612);
            when(manager.stat("test-bucket", key)).thenThrow(missing);
            qiniu.delete(key);
            verify(manager).domainList("test-bucket");
            verify(manager, times(2)).delete("test-bucket", key);
            verify(manager, times(2)).stat("test-bucket", key);
        }
    }

    @Test
    void rejectsADomainThatIsNotBoundToThePublicBucket() {
        BucketInfo info = mock(BucketInfo.class);
        try (MockedConstruction<BucketManager> ignored = mockConstruction(BucketManager.class, (manager, context) -> {
            when(manager.getBucketInfo("test-bucket")).thenReturn(info);
            when(manager.domainList("test-bucket")).thenReturn(new String[] {"other.example.test"});
        })) {
            AiQiniuImages qiniu = new AiQiniuImages("qiniu", articleQiniuSettings());
            String key = R2dbcAiImages.objectKey(UUID.randomUUID().toString(), UUID.randomUUID().toString(), false);
            assertEquals(503, assertThrows(AiUploadFailure.class, () -> qiniu.downloadUrl(key)).status);
        }
    }

    private static MockEnvironment articleQiniuSettings() {
        return new MockEnvironment()
                .withProperty("arte.article.writing.enabled", "false")
                .withProperty("arte.article.attachments.storage", "local")
                .withProperty("arte.article.attachments.qiniu.access-key", "test-access")
                .withProperty("arte.article.attachments.qiniu.secret-key", "test-secret")
                .withProperty("arte.article.attachments.qiniu.bucket", "test-bucket")
                .withProperty("arte.article.attachments.qiniu.domain", "https://images.example.test");
    }
}
