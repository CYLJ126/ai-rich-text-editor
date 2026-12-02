package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.CommandMeta;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.written;
import static com.arte.article.contract.ArticleErrorCode.DRAFT_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 在文章业务事务内锁定和写入当前主体的私有草稿。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:15 ✾
 */
final class R2dbcArticleDraftStore {
    private final DatabaseClient database;

    R2dbcArticleDraftStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<Draft> findOwn(Target target, String draftId, String subject, boolean lock) {
        ArticleContracts.resourceId(draftId);
        return scoped(target, """
                        SELECT draft_revision, base_article_version, base_revision, state, editor_instance, document_schema, canonical_json
                        FROM arte_article_draft
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", draftId).bind("subject", subject)
                .map((row, metadata) -> new Draft(new DraftReceipt(target.articleId(), draftId, row.get("draft_revision", Long.class),
                        row.get("base_article_version", Long.class), row.get("base_revision", Long.class), row.get("state", String.class)),
                        row.get("editor_instance", String.class), new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class))))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Void> insert(Target target, String id, String subject, String editorInstance, long baseVersion, long baseRevision,
                      Document content, Instant now, CommandMeta meta) {
        return written(scoped(target, """
                        INSERT INTO arte_article_draft
                        (id, tenant_id, workspace_id, article_id, subject_id, editor_instance, base_revision, base_article_version,
                         draft_revision, document_schema, digest_version, canonical_json, digest, state, created_at, updated_at)
                        VALUES (:id, :tenant, :space, :article, :subject, :editor, :revision, :version,
                                 0, :schema, :digestVersion, :json, :digest, 'EDITING', :now, :now)
                        """).bind("id", id).bind("subject", subject).bind("editor", editorInstance)
                .bind("revision", baseRevision).bind("version", baseVersion).bind("schema", content.schemaVersion())
                .bind("digestVersion", ArticleDocumentCodec.DIGEST_VERSION).bind("json", content.json())
                .bind("digest", content.digest()).bind("now", now), meta);
    }

    Mono<Void> save(Target target, String subject, String draft, String editor, long expected, Document content, Instant now) {
        return changeDraft(scoped(target, """
                        UPDATE arte_article_draft SET canonical_json = :json, digest = :digest, document_schema = :schema,
                            draft_revision = draft_revision + 1, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                          AND editor_instance = :editor AND draft_revision = :expected AND state = 'EDITING'
                        """).bind("id", draft).bind("subject", subject).bind("editor", editor).bind("expected", expected)
                .bind("json", content.json()).bind("digest", content.digest()).bind("schema", content.schemaVersion())
                .bind("now", now));
    }

    Mono<Void> finish(Target target, String subject, String draft, long expected, String state, Instant now) {
        return changeDraft(scoped(target, """
                        UPDATE arte_article_draft SET state = :state, draft_revision = draft_revision + 1, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                          AND draft_revision = :expected AND state = 'EDITING'
                        """).bind("id", draft).bind("subject", subject).bind("expected", expected).bind("state", state)
                .bind("now", now));
    }

    private static Mono<Void> changeDraft(DatabaseClient.GenericExecuteSpec update) {
        return update.fetch().rowsUpdated().filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> new ArticleFailure(DRAFT_CONFLICT))).then();
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }
}
