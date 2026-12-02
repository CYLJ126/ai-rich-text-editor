package com.arte.app.platform.article;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.infrastructure.ArticleAttachmentStore.Part;
import com.arte.article.infrastructure.ArticleAttachmentStore.StorageTask;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;

/**
 * 以附件行锁串行领取、续租和确认对象存储任务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 19:00 ✾
 */
final class R2dbcArticleAttachmentStorageStore {
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final Duration RETRY = Duration.ofMinutes(1);

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final Clock clock;

    R2dbcArticleAttachmentStorageStore(DatabaseClient database, PublicTransactionRunner transactions, Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.clock = clock;
    }

    Mono<List<StorageTask>> pending() {
        return database.sql("""
                        SELECT a.id, a.storage_state FROM arte_article_attachment a
                        LEFT JOIN arte_article_attachment_storage_lease l ON l.attachment_id = a.id
                        WHERE a.storage_state IN ('PENDING', 'PENDING_PARTS', 'DELETE_PENDING', 'DELETE_PARTS')
                          AND (a.storage_retry_at IS NULL OR a.storage_retry_at <= :now)
                          AND (l.lease_until IS NULL OR l.lease_until <= :now)
                        ORDER BY a.storage_retry_at, a.id LIMIT 4
                        """).bind("now", PlatformTimes.businessNow(clock))
                .map((row, metadata) -> new StorageTask(row.get("id", String.class), row.get("storage_state", String.class)))
                .all().collectList();
    }

    Mono<Claim> claim(StorageTask task) {
        return transactions.required(() -> database.sql("""
                        SELECT version, byte_size, digest, payload FROM arte_article_attachment
                        WHERE id = :id AND storage_state = :state
                          AND (storage_retry_at IS NULL OR storage_retry_at <= :now)
                          AND ((state = 'READY' AND storage_state IN ('PENDING', 'PENDING_PARTS'))
                            OR (state = 'RETIRED' AND storage_state IN ('DELETE_PENDING', 'DELETE_PARTS')))
                        FOR UPDATE
                        """).bind("id", task.id()).bind("state", task.state()).bind("now", PlatformTimes.businessNow(clock))
                .map((row, metadata) -> new Claim(task, UUID.randomUUID().toString(), row.get("version", Long.class),
                        row.get("byte_size", Long.class), row.get("digest", String.class), row.get("payload", byte[].class)))
                .one().flatMap(claim -> database.sql("""
                        SELECT 1 FROM arte_article_attachment_storage_lease
                        WHERE attachment_id = :id AND lease_until > :now FOR UPDATE
                        """).bind("id", task.id()).bind("now", PlatformTimes.businessNow(clock))
                        .mapValue(Integer.class).one().hasElement()
                        .flatMap(busy -> {
                            if (busy) {
                                return Mono.empty();
                            }
                            return database.sql("""
                                            INSERT INTO arte_article_attachment_storage_lease (attachment_id, token, lease_until)
                                            VALUES (:id, :token, :until)
                                            ON DUPLICATE KEY UPDATE token = :token, lease_until = :until
                                            """).bind("id", task.id()).bind("token", claim.token())
                                    .bind("until", PlatformTimes.businessNow(clock).plus(LEASE)).then().thenReturn(claim);
                        })));
    }

    Mono<Part> readPart(Claim claim, int part) {
        return transactions.required(() -> lockCurrent(claim).flatMap(ignored -> renew(claim)
                .then(database.sql("""
                                SELECT digest, payload FROM arte_article_attachment_part
                                WHERE attachment_id = :id AND part_no = :part
                                """).bind("id", claim.task().id()).bind("part", part)
                        .map((row, metadata) -> new Part(row.get("digest", String.class), row.get("payload", byte[].class)))
                        .one().switchIfEmpty(Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE))))));
    }

    Mono<Boolean> confirmPart(Claim claim, int part) {
        return transactions.required(() -> lockCurrent(claim)
                .flatMap(ignored -> database.sql("""
                                UPDATE arte_article_attachment_part SET payload = NULL
                                WHERE attachment_id = :id AND part_no = :part AND payload IS NOT NULL
                                """).bind("id", claim.task().id()).bind("part", part).fetch().rowsUpdated()
                        .flatMap(this::requireOne).thenReturn(true)).defaultIfEmpty(false));
    }

    Mono<Boolean> renewBeforeDelete(Claim claim) {
        return transactions.required(() -> lockCurrent(claim)
                .flatMap(ignored -> renew(claim).thenReturn(true)).defaultIfEmpty(false));
    }

    Mono<Boolean> finish(Claim claim) {
        String next = switch (claim.task().state()) {
            case "PENDING" -> "EXTERNAL";
            case "PENDING_PARTS" -> "EXTERNAL_PARTS";
            default -> "LOCAL";
        };
        return transactions.required(() -> lockCurrent(claim)
                .flatMap(ignored -> database.sql("""
                                UPDATE arte_article_attachment SET storage_state = :next, payload = NULL, storage_retry_at = NULL
                                WHERE id = :id AND storage_state = :state AND version = :version
                                """).bind("next", next).bind("id", claim.task().id()).bind("state", claim.task().state())
                        .bind("version", claim.version()).fetch().rowsUpdated().flatMap(this::requireOne)
                        .then(releaseLease(claim)).thenReturn(true)).defaultIfEmpty(false));
    }

    Mono<Void> abandon(Claim claim, boolean attemptedUpload, boolean retry) {
        return transactions.required(() -> database.sql("SELECT state FROM arte_article_attachment WHERE id = :id FOR UPDATE")
                .bind("id", claim.task().id()).mapValue(String.class).one().flatMap(state -> {
                    if (attemptedUpload && "RETIRED".equals(state)) {
                        // 删除可能已执行或正在等待确认。迟到写入使原删除领取失效。
                        String deletion = "PENDING_PARTS".equals(claim.task().state()) ? "DELETE_PARTS" : "DELETE_PENDING";
                        return database.sql("""
                                        UPDATE arte_article_attachment
                                        SET storage_retry_at = CASE WHEN storage_state = 'LOCAL' THEN :now ELSE storage_retry_at END,
                                            storage_state = :deletion
                                        WHERE id = :id AND state = 'RETIRED' AND storage_state IN ('LOCAL', :deletion)
                                        """).bind("id", claim.task().id()).bind("deletion", deletion)
                                .bind("now", PlatformTimes.businessNow(clock)).then()
                                .then(database.sql("""
                                                DELETE FROM arte_article_attachment_storage_lease WHERE attachment_id = :id
                                                  AND (token = :token OR EXISTS (
                                                      SELECT 1 FROM arte_article_attachment
                                                      WHERE id = :id AND state = 'RETIRED' AND storage_state = :deletion
                                                  ))
                                                """).bind("id", claim.task().id()).bind("token", claim.token())
                                        .bind("deletion", deletion).then());
                    }
                    if (retry) {
                        return lockCurrent(claim).flatMap(ignored -> database.sql("""
                                        UPDATE arte_article_attachment SET storage_retry_at = :retryAt
                                        WHERE id = :id AND storage_state = :state AND version = :version
                                        """).bind("id", claim.task().id()).bind("state", claim.task().state())
                                .bind("version", claim.version()).bind("retryAt", PlatformTimes.businessNow(clock).plus(RETRY))
                                .then()).then(releaseLease(claim));
                    }
                    return releaseLease(claim);
                }));
    }

    private Mono<Integer> lockCurrent(Claim claim) {
        return database.sql("""
                        SELECT 1 FROM arte_article_attachment WHERE id = :id AND storage_state = :state AND version = :version
                        FOR UPDATE
                        """).bind("id", claim.task().id()).bind("state", claim.task().state()).bind("version", claim.version())
                .mapValue(Integer.class).one().flatMap(ignored -> database.sql("""
                        SELECT 1 FROM arte_article_attachment_storage_lease
                        WHERE attachment_id = :id AND token = :token AND lease_until > :now FOR UPDATE
                        """).bind("id", claim.task().id()).bind("token", claim.token()).bind("now", PlatformTimes.businessNow(clock))
                        .mapValue(Integer.class).one());
    }

    private Mono<Void> renew(Claim claim) {
        Instant until = PlatformTimes.businessNow(clock).plus(LEASE);
        return database.sql("""
                        UPDATE arte_article_attachment_storage_lease SET lease_until = :until
                        WHERE attachment_id = :id AND token = :token
                        """).bind("until", until).bind("id", claim.task().id()).bind("token", claim.token()).then();
    }

    private Mono<Void> releaseLease(Claim claim) {
        return database.sql("DELETE FROM arte_article_attachment_storage_lease WHERE attachment_id = :id AND token = :token")
                .bind("id", claim.task().id()).bind("token", claim.token()).then();
    }

    private Mono<Void> requireOne(long rows) {
        if (rows != 1) {
            return Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
        }
        return Mono.empty();
    }

    /**
     * 记录已提交的任务领取及其业务版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/02 19:00 ✾
     */
    record Claim(StorageTask task, String token, long version, long size, String digest, byte[] payload) {
    }
}
