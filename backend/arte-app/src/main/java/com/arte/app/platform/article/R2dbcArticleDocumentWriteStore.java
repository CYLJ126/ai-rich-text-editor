package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.ArticleDocumentCodec.MetadataSnapshot;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.CommandMeta;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.changedOne;
import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.written;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 在文章业务事务内锁定正式正文，保存修订、检查点和回收状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:23 ✾
 */
final class R2dbcArticleDocumentWriteStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcArticleDocumentWriteStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<Void> insertArticle(Target target, String title, String folderId, String subject, Instant now, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec insert = scoped(target, """
                INSERT INTO arte_article_document (id, tenant_id, workspace_id, state, title, author_display, current_revision, version,
                    created_by, updated_by, created_at, updated_at)
                VALUES (:article, :tenant, :space, 'ACTIVE', :title, :subject, 1, 1, :subject, :subject, :now, :now)
                """).bind("title", title).bind("subject", subject).bind("now", now);
        DatabaseClient.GenericExecuteSpec createLocation = scoped(target, """
                INSERT INTO arte_article_location (tenant_id, workspace_id, article_id, folder_id, sort_rank, version, updated_at)
                VALUES (:tenant, :space, :article, :folder, 0, 0, :now)
                """).bind("now", now);
        createLocation = folderId == null ? createLocation.bindNull("folder", String.class) : createLocation.bind("folder", folderId);
        return written(insert, meta).then(written(createLocation, meta));
    }

    Mono<Head> head(Target target) {
        return head(target, true);
    }

    Mono<Head> head(Target target, boolean lock) {
        return scoped(target, """
                SELECT current_revision, title, version, updated_at FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """ + (lock ? " FOR UPDATE" : "")).map((row, metadata) -> new Head(row.get("current_revision", Long.class), row.get("title", String.class),
                row.get("version", Long.class), row.get("updated_at", Instant.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Revision> revision(Target target, long revision) {
        return revision(target, revision, true);
    }

    Mono<Revision> revision(Target target, long revision, boolean lock) {
        return scoped(target, """
                SELECT document_schema, canonical_json, content_digest, plain_text, metadata_snapshot
                FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                """ + (lock ? " FOR UPDATE" : "")).bind("revision", revision).map((row, metadata) -> {
            DocumentInput document = new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class));
            return new Revision(ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class)), new Document(document.canonicalJson(),
                    row.get("content_digest", String.class), row.get("plain_text", String.class), document.schemaVersion()));
        }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Void> insertRevision(Target target, RevisionChange candidate, long revision, String author, Instant now, CommandMeta meta) {
        Document content = candidate.content();
        DatabaseClient.GenericExecuteSpec insert = scoped(target, """
                INSERT INTO arte_article_revision (tenant_id, workspace_id, article_id, revision_no, document_schema, digest_version,
                    converter_version, canonical_json, plain_text, content_digest, metadata_snapshot, origin_kind, origin_ref, created_by, created_at)
                VALUES (:tenant, :space, :article, :revision, :schema, :digestVersion, :converterVersion,
                    :json, :text, :digest, :metadata, :kind, :source, :subject, :now)
                """).bind("revision", revision).bind("schema", content.schemaVersion()).bind("digestVersion", ArticleDocumentCodec.DIGEST_VERSION)
                .bind("converterVersion", ArticleDocumentCodec.CONVERTER_VERSION).bind("json", content.json())
                .bind("digest", content.digest()).bind("metadata", ArticleDocumentCodec.writeRevisionMetadata(candidate.title(), candidate.metadata()))
                .bind("kind", candidate.origin()).bind("subject", author).bind("now", now);
        insert = content.plainText() == null ? insert.bindNull("text", String.class) : insert.bind("text", content.plainText());
        if (candidate.sourceRevision() == null) {
            insert = insert.bindNull("source", String.class);
        } else {
            Map<String, Object> origin = candidate.sourceArticleId() == null ? Map.of("revisionNo", candidate.sourceRevision())
                    : Map.of("articleId", candidate.sourceArticleId(), "revisionNo", candidate.sourceRevision());
            insert = insert.bind("source", json.write(origin));
        }
        return written(insert, meta);
    }

    Mono<Void> advanceHead(Target target, long revision, String title, String subject, Instant now, long expected) {
        DatabaseClient.GenericExecuteSpec update = scoped(target, """
                UPDATE arte_article_document SET current_revision = :revision, title = :title, updated_by = :subject, updated_at = :now, version = version + 1
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'ACTIVE' AND version = :expected
                """).bind("revision", revision).bind("title", title).bind("subject", subject)
                .bind("now", now).bind("expected", expected);
        return changedOne(update);
    }

    Mono<Void> changeArticleState(Target target, boolean trash, long expected, String subject, Instant now) {
        DatabaseClient.GenericExecuteSpec statement = scoped(target, """
                UPDATE arte_article_document SET state = :state, deleted_at = :deleted, version = :next,
                    updated_by = :subject, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = :previousState AND version = :expected
                """).bind("state", trash ? "TRASHED" : "ACTIVE").bind("previousState", trash ? "ACTIVE" : "TRASHED")
                .bind("now", now).bind("next", expected + 1).bind("subject", subject).bind("expected", expected);
        return changedOne(trash ? statement.bind("deleted", now) : statement.bindNull("deleted", Instant.class));
    }

    Mono<Long> lockRevisionNumber(Target target, long revision) {
        return scoped(target, """
                SELECT revision_no FROM arte_article_revision
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision FOR UPDATE
                """).bind("revision", revision).mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Void> insertCheckpoint(Target target, String checkpointId, long revision, String name, String subject,
                                Instant now, CommandMeta meta) {
        DatabaseClient.GenericExecuteSpec insert = scoped(target, """
                INSERT INTO arte_article_revision_checkpoint
                    (id, tenant_id, workspace_id, article_id, revision_no, name, created_by, version, created_at, updated_at)
                VALUES (:id, :tenant, :space, :article, :revision, :name, :subject, 0, :now, :now)
                """).bind("id", checkpointId).bind("revision", revision).bind("name", name).bind("subject", subject).bind("now", now);
        return written(insert, meta);
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    /**
     * 正式文章当前头部和比较用的乐观锁版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    record Head(long revision, String title, long version, Instant updatedAt) {
    }

    /**
     * 已持久化的正式修订正文和同期元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    record Revision(MetadataSnapshot snapshot, Document content) {
    }

    /**
     * 新修订内容及继承附件和画布时使用的源修订。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    record RevisionChange(String title, Metadata metadata, Document content, String origin, Long sourceRevision, String sourceArticleId) {
        RevisionChange(String title, Metadata metadata, Document content, String origin, Long sourceRevision) {
            this(title, metadata, content, origin, sourceRevision, null);
        }
    }
}
