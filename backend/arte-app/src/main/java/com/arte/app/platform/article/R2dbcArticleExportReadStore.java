package com.arte.app.platform.article;

import com.arte.article.contract.ArticleCollaboration.Export;
import com.arte.article.contract.ArticleCollaboration.ExportFormat;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

/**
 * 按工作空间和请求主体读取文章导出作业的状态及文件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 09:57 ✾
 */
final class R2dbcArticleExportReadStore {
    private final DatabaseClient database;

    R2dbcArticleExportReadStore(DatabaseClient database) {
        this.database = database;
    }

    /**
     * 读取作业的固定修订、格式和状态，供调用方复核当前导出权限。
     */
    Mono<Export> findStatus(Scope scope, String id, String subjectId) {
        return scopedJob(scope, id, subjectId, """
                        SELECT article_id, revision_no, format, state FROM arte_article_export
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND subject_id = :subject
                        """)
                .map((row, metadata) -> new Export(id, new Target(scope, row.get("article_id", String.class)),
                        row.get("revision_no", Long.class), ExportFormat.valueOf(row.get("format", String.class)),
                        row.get("state", String.class)))
                .one();
    }

    /**
     * 读取调用方已复核导出权限且已生成的作业文件。
     */
    Mono<byte[]> findReadyPayload(Scope scope, String id, String subjectId) {
        return scopedJob(scope, id, subjectId, """
                        SELECT payload FROM arte_article_export
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id AND subject_id = :subject
                          AND state = 'READY' AND payload IS NOT NULL
                        """)
                .mapValue(byte[].class)
                .one();
    }

    private DatabaseClient.GenericExecuteSpec scopedJob(Scope scope, String id, String subjectId, String sql) {
        return database.sql(sql)
                .bind("tenant", scope.tenantId())
                .bind("space", scope.workspaceId())
                .bind("id", id)
                .bind("subject", subjectId);
    }
}
