package com.arte.app.platform.article;

import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleAttachmentStore.Content;
import com.arte.article.infrastructure.ArticleAttachmentStore.Part;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.article.spi.ArticleWritingQueries.AttachmentDownload;
import com.arte.core.security.RequestSessionAuthority;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Arrays;
import java.util.function.Supplier;

import static com.arte.article.application.ArticleAttachmentService.PART_BYTES;
import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.core.utils.ContentDigests.sha256;

/**
 * 按范围读取私有附件字节，并在交付各段前检查当前访问资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 16:24 ✾
 */
final class R2dbcArticleAttachmentDownload {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ObjectProvider<ArticlePrivateObjectStore> objects;

    R2dbcArticleAttachmentDownload(DatabaseClient database, PublicTransactionRunner transactions,
                                    ObjectProvider<ArticlePrivateObjectStore> objects) {
        this.database = database;
        this.transactions = transactions;
        this.objects = objects;
    }

    Mono<AttachmentDownload> read(Target target, Supplier<Mono<Void>> requireRead) {
        return contents(target).map(file -> new AttachmentDownload(file.name(), file.mediaType(), file.size(),
                (offset, length) -> currentContent(target, file, requireRead)
                        .flatMapMany(current -> range(target, current, offset, length))
                        .concatMap(bytes -> currentContent(target, file, requireRead).thenReturn(bytes), 1)));
    }

    private Mono<Content> currentContent(Target target, Content expected, Supplier<Mono<Void>> requireRead) {
        return RequestSessionAuthority.recheck()
                .then(transactions.required(() -> requireRead.get().then(contents(target))
                        .filter(current -> current.size() == expected.size() && current.digest().equals(expected.digest()))
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))));
    }

    Mono<Content> contents(Target target) {
        return scoped(target, """
                        SELECT file_name, media_type, byte_size, digest, storage_state FROM arte_article_attachment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND state = 'READY'
                        """)
                .map((row, metadata) -> new Content(row.get("file_name", String.class), row.get("media_type", String.class),
                        row.get("byte_size", Long.class), row.get("digest", String.class), row.get("storage_state", String.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Flux<byte[]> range(Target target, Content file, long offset, long length) {
        if (offset < 0 || length < 0 || length > file.size() - offset) {
            return Flux.error(new IllegalArgumentException("invalid attachment range"));
        }
        if (length == 0) return Flux.empty();
        long end = offset + length;
        if (!file.storage().endsWith("_PARTS")) {
            Mono<byte[]> content = "EXTERNAL".equals(file.storage())
                    ? object(ArticleAttachmentService.objectKey(target.articleId()), file.size(), file.digest())
                    : scoped(target, """
                                    SELECT payload FROM arte_article_attachment
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND state = 'READY'
                                    """).map((row, metadata) -> new Part(file.digest(), row.get("payload", byte[].class)))
                            .one().flatMap(part -> checked(part.payload(), file.size(), null))
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)));
            return content.map(bytes -> slice(bytes, (int) offset, (int) end)).flux();
        }
        int first = Math.toIntExact(offset / PART_BYTES);
        int last = Math.toIntExact((end - 1) / PART_BYTES);
        return Flux.range(first, last - first + 1).concatMap(part -> database.sql("""
                        SELECT digest, payload FROM arte_article_attachment_part WHERE attachment_id = :id AND part_no = :part
                        """).bind("id", target.articleId()).bind("part", part)
                .map((row, metadata) -> new Part(row.get("digest", String.class), row.get("payload", byte[].class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)))
                .map(stored -> java.util.Map.entry(part, stored)), 1).flatMapSequential(entry -> {
            int part = entry.getKey();
            var stored = entry.getValue();
            int size = ArticleAttachmentService.partSize(file.size(), part);
            long base = (long) part * PART_BYTES;
            Mono<byte[]> bytes = stored.payload() == null
                    ? object(ArticleAttachmentService.partKey(target.articleId(), part), size, stored.digest())
                    : checked(stored.payload(), size, null);
            return bytes.map(chunk -> slice(chunk, (int) Math.max(0, offset - base), (int) Math.min(size, end - base)));
        }, 2, 1);
    }

    private Mono<byte[]> object(String key, long size, String digest) {
        return Mono.defer(() -> {
            var store = objects.getIfAvailable();
            if (store == null) return Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
            return store.readAsync(key, size).publishOn(Schedulers.boundedElastic())
                    .flatMap(bytes -> checked(bytes, size, digest))
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(AUTHORITY_UNAVAILABLE)));
        });
    }

    private static Mono<byte[]> checked(byte[] bytes, long size, String digest) {
        return bytes == null || bytes.length != size || digest != null && !sha256(bytes).equals(digest)
                ? Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE)) : Mono.just(bytes);
    }

    private static byte[] slice(byte[] bytes, int start, int end) {
        return start == 0 && end == bytes.length ? bytes : Arrays.copyOfRange(bytes, start, end);
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("id", target.articleId());
    }
}
