package com.arte.app.platform.ai.image;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * AI 图片本地持久化。使用服务端对象键和尝试目录，在同一文件系统内原子建立不可覆盖的文件入口。
 * 所有文件操作由调用端交给有界 I/O 调度器，启动时初始化持久目录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:45 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
final class AiLocalImages {

    private final Path root;

    AiLocalImages(@Value("${arte.ai.images.storage:local}") String storage,
                  @Value("${arte.ai.images.local-root:./data/ai-images}") String directory) {
        if (directory.isBlank()) {
            throw new IllegalArgumentException("AI image storage directory is required");
        }
        root = Path.of(directory).toAbsolutePath().normalize();
        if (storage.equals("local")) {
            try {
                Files.createDirectories(root);
                if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isWritable(root)) {
                    throw new IOException("AI image directory is not a writable directory");
                }
            } catch (IOException error) {
                throw new IllegalStateException("Unable to initialize AI image storage directory", error);
            }
        }
    }

    void write(String key, Path source, long size) {
        try {
            Path target = objectPath(key, true);
            Path directory = target.getParent();
            Path temporary = Files.createTempFile(directory, target.getFileName() + "-", ".part");
            try {
                writeTemporary(source, size, temporary);
                try {
                    // 同目录硬链接原子创建目标名，已存在时保留原字节，由调用端读回核对摘要。
                    Files.createLink(target, temporary);
                } catch (FileAlreadyExistsException ignored) {
                    requireSize(target, size);
                }
                syncDirectory(directory);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | UnsupportedOperationException error) {
            throw AiUploadFailure.storage();
        }
    }

    InputStream open(String key, long size) {
        try {
            Path target = objectPath(key, false);
            requireSize(target, size);
            return Files.newInputStream(target, READ, NOFOLLOW_LINKS);
        } catch (NoSuchFileException error) {
            throw AiUploadFailure.notFound();
        } catch (IOException error) {
            throw AiUploadFailure.storage();
        }
    }

    void delete(String key) {
        try {
            Path target = objectPath(key, false);
            Path attempt = target.getParent();
            try (DirectoryStream<Path> staged = Files.newDirectoryStream(attempt, target.getFileName() + "-*.part")) {
                for (Path temporary : staged) {
                    Files.deleteIfExists(temporary);
                }
            }
            Files.deleteIfExists(target);
            syncDirectory(attempt);
            if (prune(attempt)) {
                prune(attempt.getParent());
            }
        } catch (NoSuchFileException ignored) {
            // 对象已由同一回收流程清理。
        } catch (IOException error) {
            throw AiUploadFailure.storage();
        }
    }

    private Path objectPath(String key, boolean create) throws IOException {
        AiImageFiles.requireObjectKey(key);
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) {
            throw AiUploadFailure.storage();
        }
        Path relative = Path.of(key);
        Path current = root;
        for (Path segment : relative.getParent()) {
            Path child = current.resolve(segment);
            if (create) {
                try {
                    Files.createDirectory(child);
                } catch (FileAlreadyExistsException ignored) {
                    // 其他请求可能已建立公共前缀，仍须检查实际目录类型。
                }
                syncDirectory(current);
            }
            if (!Files.readAttributes(child, BasicFileAttributes.class, NOFOLLOW_LINKS).isDirectory()) {
                throw AiUploadFailure.storage();
            }
            current = child;
        }
        return current.resolve(relative.getFileName());
    }

    private static void writeTemporary(Path source, long size, Path destination) throws IOException {
        try (InputStream input = Files.newInputStream(source);
             FileChannel output = FileChannel.open(destination, WRITE, NOFOLLOW_LINKS)) {
            byte[] bytes = new byte[AiImageFiles.CHUNK];
            long written = 0;
            for (int count; (count = input.read(bytes)) != -1;) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException();
                }
                written += count;
                if (written > size) {
                    throw new IOException("AI image is larger than reserved");
                }
                ByteBuffer block = ByteBuffer.wrap(bytes, 0, count);
                while (block.hasRemaining()) {
                    output.write(block);
                }
            }
            if (written != size) {
                throw new IOException("AI image length differs from reservation");
            }
            output.force(true);
        }
    }

    private static void requireSize(Path path, long size) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() != size) {
            throw AiUploadFailure.storage();
        }
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static boolean prune(Path directory) throws IOException {
        try {
            Files.deleteIfExists(directory);
        } catch (DirectoryNotEmptyException ignored) {
            return false;
        }
        syncDirectory(directory.getParent());
        return true;
    }
}
