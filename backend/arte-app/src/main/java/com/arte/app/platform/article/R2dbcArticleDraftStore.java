package com.arte.app.platform.article;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.Target;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 读取当前主体的私有草稿正文，支持调用方事务的锁定读取。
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

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }
}
