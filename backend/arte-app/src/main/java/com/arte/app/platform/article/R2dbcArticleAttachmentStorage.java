package com.arte.app.platform.article;

import com.arte.app.platform.article.R2dbcArticleAttachmentStorageStore.Claim;
import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask;
import com.arte.article.spi.ArticlePrivateObjectStore;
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
import java.util.concurrent.atomic.AtomicBoolean;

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
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
public final class R2dbcArticleAttachmentStorage {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcArticleAttachmentStorage.class);

    private final R2dbcArticleAttachmentStorageStore store;
    private final PublicTransactionRunner transactions;
    private final ObjectProvider<ArticlePrivateObjectStore> stores;

    public R2dbcArticleAttachmentStorage(DatabaseClient database, PublicTransactionRunner transactions,
                                         ObjectProvider<ArticlePrivateObjectStore> stores,
                                         @Qualifier("platformWorkspaceClock") Clock clock) {
        this.store = new R2dbcArticleAttachmentStorageStore(database, transactions, clock);
        this.transactions = transactions;
        this.stores = stores;
    }

    @Scheduled(fixedDelay = 15000)
    public Mono<Void> processStorage() {
        return Mono.defer(() -> {
            ArticlePrivateObjectStore objects = stores.getIfAvailable();
            if (objects == null) {
                return Mono.empty();
            }
            return transactions.isTransactionActive().flatMap(active -> {
                if (active) {
                    return Mono.error(new IllegalStateException("Attachment storage worker requires an independent subscription"));
                }
                return store.pending().flatMapMany(Flux::fromIterable)
                        .concatMap(task -> process(task, objects), 1).then();
            });
        });
    }

    private Mono<Void> process(StorageTask task, ArticlePrivateObjectStore objects) {
        return store.claim(task).flatMap(claim -> {
            AtomicBoolean attemptedUpload = new AtomicBoolean();
            return execute(claim, objects, attemptedUpload)
                    .filter(Boolean::booleanValue).flatMap(ignored -> store.finish(claim))
                    .filter(Boolean::booleanValue)
                    .switchIfEmpty(Mono.defer(() -> store.abandon(claim, attemptedUpload.get(), false).thenReturn(false)))
                    .onErrorResume(failure -> {
                        LOG.warn("文章附件外部存储处理延期, attachmentId={}, errorType={}", task.id(), failure.getClass().getSimpleName());
                        return store.abandon(claim, attemptedUpload.get(), true).thenReturn(false);
                    });
        }).then();
    }

    private Mono<Boolean> execute(Claim claim, ArticlePrivateObjectStore objects, AtomicBoolean attemptedUpload) {
        String id = claim.task().id();
        return switch (claim.task().state()) {
            case "PENDING" -> uploadAndVerify(objects, objectKey(id), claim.payload(), claim.size(), claim.digest(), attemptedUpload)
                    .thenReturn(true);
            case "PENDING_PARTS" -> Flux.range(0, ArticleAttachmentService.partCount(claim.size()))
                    .concatMap(part -> migratePart(claim, part, objects, attemptedUpload), 1).all(Boolean::booleanValue);
            case "DELETE_PENDING" -> delete(objects, objectKey(id)).thenReturn(true);
            case "DELETE_PARTS" -> Flux.range(0, ArticleAttachmentService.partCount(claim.size()))
                    .concatMap(part -> store.renewBeforeDelete(claim).flatMap(current -> {
                        if (!current) {
                            return Mono.just(false);
                        }
                        return delete(objects, partKey(id, part)).thenReturn(true);
                    }), 1).all(Boolean::booleanValue);
            default -> Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
        };
    }

    private Mono<Boolean> migratePart(Claim claim, int part, ArticlePrivateObjectStore objects, AtomicBoolean attemptedUpload) {
        return store.readPart(claim, part).flatMap(stored -> {
            byte[] payload = stored.payload();
            if (payload == null) {
                return Mono.just(true);
            }
            return uploadAndVerify(objects, partKey(claim.task().id(), part), payload, payload.length, stored.digest(), attemptedUpload)
                    .then(Mono.defer(() -> store.confirmPart(claim, part)));
        }).defaultIfEmpty(false);
    }

    private static Mono<Void> uploadAndVerify(ArticlePrivateObjectStore objects, String key, byte[] payload, long size,
                                               String digest, AtomicBoolean attemptedUpload) {
        return Mono.fromRunnable(() -> {
                    attemptedUpload.set(true);
                    objects.write(key, payload);
                }).subscribeOn(Schedulers.boundedElastic())
                .then(Mono.defer(() -> objects.readAsync(key, size)))
                .publishOn(Schedulers.boundedElastic())
                .filter(confirmed -> confirmed.length == size && sha256(confirmed).equals(digest))
                .switchIfEmpty(Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE))).then();
    }

    private static Mono<Void> delete(ArticlePrivateObjectStore objects, String key) {
        return Mono.<Void>fromRunnable(() -> objects.delete(key)).subscribeOn(Schedulers.boundedElastic());
    }
}
