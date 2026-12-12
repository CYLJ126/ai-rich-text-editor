package com.arte.app.platform.article;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.media.pic.StaticSvg;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.written;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;

/**
 * 保存附件票据、分片和存储状态，并提供事务内的清理条件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:47 ✾
 */
final class R2dbcArticleAttachmentWriteStore {
    private final DatabaseClient database;

    R2dbcArticleAttachmentWriteStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<Void> insertTicket(Target target, Attachment ticket, String subject, Instant accepted, CommandMeta meta) {
        return written(scoped(target, """
                        INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type, byte_size,
                            digest, state, version, expires_at, created_at)
                        VALUES (:article, :tenant, :space, :owner, :name, :media, :size, :digest, 'UPLOADING', 0, :expires, :accepted)
                        """).bind("owner", subject).bind("name", ticket.name()).bind("media", ticket.mediaType()).bind("size", ticket.size())
                        .bind("digest", ticket.digest()).bind("expires", ticket.expiresAt()).bind("accepted", accepted), meta);
    }

    Mono<Void> insertPart(Target target, int part, byte[] bytes, CommandMeta meta) {
        return written(database.sql("""
                        INSERT INTO arte_article_attachment_part (attachment_id, part_no, digest, payload)
                        VALUES (:id, :part, :digest, :payload)
                        """).bind("id", target.articleId()).bind("part", part).bind("digest", ContentDigests.sha256(bytes))
                .bind("payload", ByteBuffer.wrap(bytes)), meta);
    }

    Mono<Void> markReady(Target target, Attachment ticket, byte[] payload, Instant now, boolean external) {
        String storage = external ? "PENDING" : "LOCAL";
        long size = payload == null ? ticket.size() : payload.length;
        String digest = payload != null && StaticSvg.MEDIA_TYPE.equals(ticket.mediaType()) ? ContentDigests.sha256(payload) : ticket.digest();
        DatabaseClient.GenericExecuteSpec update = scoped(target, """
                        UPDATE arte_article_attachment SET state = 'READY', version = version + 1, payload = :payload,
                            byte_size = :size, digest = :digest, expires_at = :expires, storage_state = :storage
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'UPLOADING' AND version = 0
                        """).bind("size", size).bind("digest", digest)
                .bind("expires", now.plus(1, ChronoUnit.DAYS)).bind("storage", payload == null ? storage + "_PARTS" : storage);
        update = payload == null ? update.bindNull("payload", ByteBuffer.class) : update.bind("payload", ByteBuffer.wrap(payload));
        return update.fetch().rowsUpdated().filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    Flux<Target> expiredTargets(Instant now) {
        return database.sql("""
                        SELECT a.tenant_id, a.workspace_id, a.id FROM arte_article_attachment a
                        WHERE a.state IN ('UPLOADING', 'READY') AND a.expires_at <= :now
                          AND NOT EXISTS (SELECT 1 FROM arte_article_attachment_link l WHERE l.attachment_id = a.id)
                        ORDER BY a.expires_at, a.id LIMIT 30
                        """).bind("now", now).map((row, metadata) ->
                        new Target(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)), row.get("id", String.class))).all();
    }

    Mono<Long> lockExpired(Target target, Instant now) {
        return scoped(target, """
                        SELECT version FROM arte_article_attachment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                          AND state IN ('UPLOADING', 'READY') AND expires_at <= :now FOR UPDATE
                        """).bind("now", now).mapValue(Long.class).one();
    }

    Mono<Boolean> referenced(Target target) {
        return database.sql("SELECT attachment_id FROM arte_article_attachment_link WHERE attachment_id = :id LIMIT 1 FOR UPDATE")
                .bind("id", target.articleId()).mapValue(String.class).one().hasElement();
    }

    Mono<Void> retire(Target target, String subject, long expectedVersion, Instant now) {
        return scoped(target, """
                        SELECT storage_state FROM arte_article_attachment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'READY' FOR UPDATE
                        """).mapValue(String.class).one().map(state -> state.endsWith("_PARTS")).defaultIfEmpty(false)
                .flatMap(parts -> retireAttachmentRow(target, subject, expectedVersion, now)
                        .then(Mono.defer(() -> parts ? database.sql("""
                                        DELETE FROM arte_article_attachment_part WHERE attachment_id = :id
                                        """).bind("id", target.articleId()).then() : Mono.empty())));
    }

    private Mono<Void> retireAttachmentRow(Target target, String subject, long expectedVersion, Instant now) {
        return scoped(target, """
                        UPDATE arte_article_attachment SET state = 'RETIRED', version = version + 1, payload = NULL,
                            retired_at = :now, retired_by = :actor,
                            storage_retry_at = CASE WHEN storage_state IN ('PENDING', 'EXTERNAL', 'PENDING_PARTS', 'EXTERNAL_PARTS')
                                THEN :retryAt ELSE NULL END,
                            storage_state = CASE WHEN storage_state IN ('PENDING', 'EXTERNAL') THEN 'DELETE_PENDING'
                                WHEN storage_state IN ('PENDING_PARTS', 'EXTERNAL_PARTS') THEN 'DELETE_PARTS' ELSE 'LOCAL' END
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :version
                          AND state IN ('READY', 'UPLOADING')
                        """).bind("now", now).bind("actor", subject).bind("retryAt", now.plusSeconds(120))
                .bind("version", expectedVersion).fetch().rowsUpdated().filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId())
                .bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }
}
