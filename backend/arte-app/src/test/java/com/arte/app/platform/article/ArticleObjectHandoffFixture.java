package com.arte.app.platform.article;

import com.arte.app.AIRichTextEditorApplication;
import com.arte.article.spi.ArticlePrivateObjectStore;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 为双实例演练提供共享私有对象存储，在对象写入后和首轮删除时注入故障。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 17:22 ✾
 */
public final class ArticleObjectHandoffFixture implements ApplicationContextInitializer<GenericApplicationContext> {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(AIRichTextEditorApplication.class);
        application.addInitializers(new ArticleObjectHandoffFixture());
        application.run(args);
    }

    @Override
    public void initialize(GenericApplicationContext context) {
        Environment environment = context.getEnvironment();
        Path directory = Path.of(environment.getRequiredProperty("arte.article-object-drill.directory"));
        String role = environment.getRequiredProperty("arte.article-object-drill.role");
        if (!Files.isDirectory(directory.resolve("objects")) || !List.of("a", "b").contains(role)) {
            throw new IllegalArgumentException("Object handoff needs a shared objects directory and role a or b");
        }
        context.registerBean(ArticlePrivateObjectStore.class, () -> new FileStore(directory, role));
    }

    /**
     * 使用对象键保存字节，让两个实例共享写入结果并记录外部调用次数。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/02 17:22 ✾
     */
    private record FileStore(Path directory, String role) implements ArticlePrivateObjectStore {
        private static final Pattern KEY = Pattern.compile("arte-article/v1/[0-9a-f]{64}");

        @Override
        public void write(String key, byte[] payload) {
            Path object = object(key);
            try {
                Path temporary = Files.createTempFile(directory.resolve("objects"), "upload-", ".tmp");
                try {
                    Files.write(temporary, payload);
                    Files.move(temporary, object, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temporary);
                }
                record("write", key);
                if ("a".equals(role)) {
                    // 演练控制器在对象写入后终止 A，留下已提交的领取记录。
                    new CountDownLatch(1).await(60, TimeUnit.SECONDS);
                    throw new IOException("Object handoff controller did not terminate A");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Object handoff write interrupted", interrupted);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override
        public byte[] read(String key, long expectedSize) {
            try {
                Path failureGate = directory.resolve("b.fail-read-once");
                if ("b".equals(role) && Files.isRegularFile(failureGate)
                        && key.equals(Files.readString(failureGate).strip()) && Files.deleteIfExists(failureGate)) {
                    record("read-failed", key);
                    throw new IOException("Injected failure during object readback");
                }
                byte[] bytes = Files.readAllBytes(object(key));
                if (bytes.length != expectedSize) {
                    throw new IOException("Unexpected object size");
                }
                return bytes;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override
        public void delete(String key) {
            Path object = object(key);
            try {
                if ("b".equals(role) && Files.notExists(directory.resolve("b.delete-failed"))) {
                    record("delete-failed", key);
                    throw new IOException("Injected failure before deleting the object");
                }
                Files.deleteIfExists(object);
                record("delete", key);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        private Path object(String key) {
            if (!KEY.matcher(key).matches()) {
                throw new IllegalArgumentException("Unexpected private article object key");
            }
            return directory.resolve("objects").resolve(key.substring(key.lastIndexOf('/') + 1));
        }

        private void record(String action, String key) throws IOException {
            Files.writeString(directory.resolve(role + "." + action), key + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
}
