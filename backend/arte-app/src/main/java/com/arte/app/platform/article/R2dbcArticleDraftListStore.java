package com.arte.app.platform.article;

import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.DraftSummary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * 在调用方的授权事务中读取本人正在编辑的草稿摘要。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 09:39 ✾
 */
final class R2dbcArticleDraftListStore {
    private final DatabaseClient database;

    R2dbcArticleDraftListStore(DatabaseClient database) {
        this.database = database;
    }

    /**
     * 按最近更新时间读取已获正文读取权限的主体在目标文章内的草稿摘要。
     *
     * @param target 通过当前正文权限校验的文章目标
     * @param subjectId 当前授权事务内已确认的主体 ID
     * @return 最近的至多 50 条本人编辑中草稿摘要
     */
    Mono<List<DraftSummary>> findEditing(Target target, String subjectId) {
        Scope scope = target.scope();
        return database.sql("""
                        SELECT id, draft_revision, base_article_version, base_revision, state, updated_at
                        FROM arte_article_draft
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                            AND subject_id = :subject AND state = 'EDITING'
                        ORDER BY updated_at DESC, id DESC LIMIT 50
                        """)
                .bind("tenant", scope.tenantId())
                .bind("space", scope.workspaceId())
                .bind("article", target.articleId())
                .bind("subject", subjectId)
                .map((row, metadata) -> {
                    DraftReceipt draft = new DraftReceipt(target.articleId(), row.get("id", String.class),
                            row.get("draft_revision", Long.class), row.get("base_article_version", Long.class),
                            row.get("base_revision", Long.class), row.get("state", String.class));
                    return new DraftSummary(draft, row.get("updated_at", Instant.class));
                }).all().collectList();
    }
}
