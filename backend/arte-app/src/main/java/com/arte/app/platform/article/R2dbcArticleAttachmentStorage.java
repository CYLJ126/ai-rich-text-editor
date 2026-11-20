package com.arte.app.platform.article;

import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleAttachmentStore.Part;
import com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask;
import com.arte.article.infrastructure.ArticleAttachmentStore.Stored;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.util.Arrays;

import static com.arte.article.application.ArticleAttachmentService.objectKey;
import static com.arte.article.application.ArticleAttachmentService.partKey;
import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.core.utils.ContentDigests.sha256;

/**
 * 使用 R2DBC 处理文章附件外部存储迁移、校验和回收。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 16:02 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.collaboration", name = "enabled", havingValue = "true")
public final class R2dbcArticleAttachmentStorage {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcArticleAttachmentStorage.class);

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ObjectProvider<ArticlePrivateObjectStore> stores;
    private final Clock clock;

    public R2dbcArticleAttachmentStorage(DatabaseClient database, PublicTransactionRunner transactions,
                                         ObjectProvider<ArticlePrivateObjectStore> stores,
                                         @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.stores = stores;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 15000)
    public Mono<Void> processStorage() {
        return Mono.defer(() -> {
            var objects = stores.getIfAvailable();
            if (objects == null) return Mono.empty();
            return database.sql("""
                            SELECT id, storage_state FROM arte_article_attachment
                            WHERE storage_state IN ('PENDING', 'DELETE_PENDING', 'PENDING_PARTS', 'DELETE_PARTS')
                              AND (storage_retry_at IS NULL OR storage_retry_at <= :now)
                            ORDER BY storage_retry_at, id LIMIT 4
                            """).bind("now", PlatformTimes.businessNow(clock))
                    .map((row, metadata) -> new StorageTask(row.get("id", String.class), row.get("storage_state", String.class)))
                    .all().collectList().flatMapMany(Flux::fromIterable)
                    .concatMap(task -> process(task, objects), 1).then();
        });
    }

    private Mono<Void> process(StorageTask task, ArticlePrivateObjectStore objects) {
        var work = "PENDING_PARTS".equals(task.state()) ? migrateParts(task, objects)
                : transactions.required(() -> lock(task).flatMap(file -> syncStorage(task, file, objects).then(finish(task))));
        return work.onErrorResume(failure -> {
            LOG.warn("文章附件外部存储处理延期, attachmentId={}, errorType={}", task.id(), failure.getClass().getSimpleName());
            return transactions.required(() -> database.sql("""
                            UPDATE arte_article_attachment SET storage_retry_at = :retryAt
                            WHERE id = :id AND storage_state = :state
                            """).bind("retryAt", PlatformTimes.businessNow(clock).plusSeconds(60))
                    .bind("id", task.id()).bind("state", task.state()).then());
        });
    }

    private Mono<Stored> lock(StorageTask task) {
        return database.sql("""
                        SELECT file_name, media_type, byte_size, digest, payload, storage_state
                        FROM arte_article_attachment WHERE id = :id AND storage_state = :state
                          AND (storage_retry_at IS NULL OR storage_retry_at <= :now) FOR UPDATE
                        """).bind("id", task.id()).bind("state", task.state()).bind("now", PlatformTimes.businessNow(clock))
                .map((row, metadata) -> new Stored(row.get("file_name", String.class), row.get("media_type", String.class),
                        row.get("byte_size", Long.class), row.get("digest", String.class), row.get("payload", byte[].class),
                        row.get("storage_state", String.class))).one();
    }

    private Mono<Void> migrateParts(StorageTask task, ArticlePrivateObjectStore objects) {
        return transactions.required(() -> lock(task).map(Stored::size))
                .flatMap(size -> Flux.range(0, ArticleAttachmentService.partCount(size))
                        .concatMap(part -> migratePart(task, part, objects), 1).all(Boolean::booleanValue)
                        .flatMap(complete -> complete
                                ? transactions.required(() -> lock(task).flatMap(file -> finish(task)))
                                : Mono.empty()));
    }

    private Mono<Boolean> migratePart(StorageTask task, int part, ArticlePrivateObjectStore objects) {
        // 附件行锁与停用事务互斥。单个分片确认后即可释放本次数据库连接。
        return transactions.required(() -> lock(task).flatMap(file -> database.sql("""
                                SELECT digest, payload FROM arte_article_attachment_part WHERE attachment_id = :id AND part_no = :part
                                """).bind("id", task.id()).bind("part", part)
                        .map((row, metadata) -> new Part(row.get("digest", String.class), row.get("payload", byte[].class)))
                        .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)))
                        .flatMap(stored -> {
                            byte[] payload = stored.payload();
                            if (payload == null) return Mono.just(true);
                            String key = partKey(task.id(), part);
                            return uploadAndRead(objects, key, payload, payload.length)
                                    .filter(confirmed -> Arrays.equals(payload, confirmed))
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)))
                                    .then(database.sql("""
                                            UPDATE arte_article_attachment_part SET payload = NULL
                                            WHERE attachment_id = :id AND part_no = :part
                                            """).bind("id", task.id()).bind("part", part).then()).thenReturn(true);
                        })).defaultIfEmpty(false));
    }

    private static Mono<Void> syncStorage(StorageTask task, Stored file, ArticlePrivateObjectStore objects) {
        if ("PENDING".equals(task.state())) {
            return uploadAndRead(objects, objectKey(task.id()), file.payload(), file.size())
                    .filter(confirmed -> confirmed.length == file.size() && sha256(confirmed).equals(file.digest()))
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE))).then();
        }
        return Mono.<Void>fromRunnable(() -> {
            String id = task.id();
            if ("DELETE_PARTS".equals(task.state())) {
                for (int part = 0; part < ArticleAttachmentService.partCount(file.size()); part++) {
                    objects.delete(partKey(id, part));
                }
            } else {
                objects.delete(objectKey(id));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private static Mono<byte[]> uploadAndRead(ArticlePrivateObjectStore objects, String key, byte[] payload, long size) {
        return Mono.fromRunnable(() -> objects.write(key, payload)).subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(() -> objects.readAsync(key, size)))
                .publishOn(Schedulers.boundedElastic());
    }

    private Mono<Void> finish(StorageTask task) {
        String next = switch (task.state()) {
            case "PENDING" -> "EXTERNAL";
            case "PENDING_PARTS" -> "EXTERNAL_PARTS";
            default -> "LOCAL";
        };
        return database.sql("""
                        UPDATE arte_article_attachment SET storage_state = :next, payload = NULL, storage_retry_at = NULL
                        WHERE id = :id AND storage_state = :state
                        """).bind("next", next).bind("id", task.id()).bind("state", task.state()).then();
    }
}
