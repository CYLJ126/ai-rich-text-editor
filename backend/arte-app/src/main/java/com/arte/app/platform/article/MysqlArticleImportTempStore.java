package com.arte.app.platform.article;

import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.spi.ArticleImportTempStore;
import org.springframework.r2dbc.core.DatabaseClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * 沿用文章附件的数据库存储模式，按分片暂存可跨实例读取的导入对象。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 ✾
 */
final class MysqlArticleImportTempStore implements ArticleImportTempStore {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int PART_BYTES = ArticleAttachmentService.PART_BYTES;

    private final DatabaseClient database;

    MysqlArticleImportTempStore(DatabaseClient database) {
        this.database = database;
    }

    @Override
    public String objectPrefix() {
        return DATABASE_PREFIX;
    }

    @Override
    public String begin(String key, Instant deadline) {
        requireKey(key);
        return UUID.randomUUID().toString();
    }

    @Override
    public void upload(String key, String uploadId, Instant deadline, Path file) throws IOException {
        requireKey(key);
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[PART_BYTES];
            for (int part = 1, count; (count = input.readNBytes(buffer, 0, buffer.length)) > 0; part++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("Temporary object upload interrupted");
                }
                insert(key, uploadId, part, ByteBuffer.wrap(buffer, 0, count));
            }
        }
        // 标记只在全部分片持久化后出现，对接管实例代表完整对象。
        insert(key, uploadId, 0, ByteBuffer.wrap(new byte[0]));
    }

    private void insert(String key, String uploadId, int part, ByteBuffer bytes) throws IOException {
        Long inserted = database.sql("""
                        INSERT INTO arte_article_import_blob_part (artifact_id, part_no, payload)
                        SELECT id, :part, :bytes FROM arte_article_import_artifact
                        WHERE object_key=:key AND upload_id=:upload AND state='WRITING' AND write_until > UTC_TIMESTAMP(6)
                        """).bind("key", key).bind("upload", uploadId).bind("part", part).bind("bytes", bytes)
                .fetch().rowsUpdated().block(TIMEOUT);
        if (inserted == null || inserted != 1) {
            throw new IOException("Temporary object upload no longer has a write lease");
        }
    }

    @Override
    public boolean exists(String key) {
        requireKey(key);
        return Boolean.TRUE.equals(database.sql("""
                        SELECT b.part_no FROM arte_article_import_blob_part b
                        JOIN arte_article_import_artifact a ON a.id=b.artifact_id
                        WHERE a.object_key=:key AND b.part_no=0
                        """).bind("key", key).mapValue(Integer.class).one().hasElement().block(TIMEOUT));
    }

    @Override
    public void download(String key, Path target, long expectedSize) throws IOException {
        if (!exists(key)) {
            throw new IOException("Temporary object is incomplete");
        }
        try (OutputStream output = Files.newOutputStream(target)) {
            long remaining = expectedSize;
            for (int part = 1; remaining > 0; part++) {
                int expected = (int) Math.min(remaining, PART_BYTES);
                byte[] bytes = database.sql("""
                                SELECT b.payload FROM arte_article_import_blob_part b
                                JOIN arte_article_import_artifact a ON a.id=b.artifact_id
                                WHERE a.object_key=:key AND b.part_no=:part
                                """).bind("key", key).bind("part", part).mapValue(byte[].class).one().block(TIMEOUT);
                if (bytes == null || bytes.length != expected) {
                    throw new IOException("Temporary object part is missing or changed");
                }
                output.write(bytes);
                remaining -= expected;
            }
        }
    }

    @Override
    public void abort(String key, String uploadId) {
        requireKey(key);
        // 清理流程随后删除已落库的分片，无外部分片会话需要终止。
    }

    @Override
    public void delete(String key) {
        requireKey(key);
        database.sql("""
                        DELETE b FROM arte_article_import_blob_part b
                        JOIN arte_article_import_artifact a ON a.id=b.artifact_id
                        WHERE a.object_key=:key
                        """).bind("key", key).then().block(TIMEOUT);
    }

    private static void requireKey(String key) {
        if (!ArticleImportTempStore.isObjectKey(DATABASE_PREFIX, key)) {
            throw new IllegalArgumentException("Invalid article import object key");
        }
    }
}
