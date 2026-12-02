package com.arte.app.platform.article;

import com.arte.article.contract.ArticleCollaboration.Export;
import com.arte.article.contract.ArticleCollaboration.ExportFormat;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.time.Instant;

import static com.arte.app.platform.article.R2dbcArticleRevisionCommands.written;

/**
 * 登记固定修订导出及请求主体，并推进作业文件的持久状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 12:47 ✾
 */
final class R2dbcArticleExportJobStore {
    private final DatabaseClient database;

    R2dbcArticleExportJobStore(DatabaseClient database) {
        this.database = database;
    }

    Mono<Void> enqueue(Export job, String subject, Instant accepted, CommandMeta meta) {
        return written(scoped(job.target(), """
                        INSERT INTO arte_article_export (id, tenant_id, workspace_id, article_id, revision_no, subject_id,
                            format, state, created_at)
                        VALUES (:id, :tenant, :space, :article, :revision, :subject, :format, 'PENDING', :now)
                        """).bind("id", job.id()).bind("revision", job.revisionNo()).bind("subject", subject)
                .bind("format", job.format().name()).bind("now", accepted), meta);
    }

    Flux<PendingExport> pending() {
        return database.sql("""
                        SELECT id, tenant_id, workspace_id, article_id, revision_no, format, state, subject_id
                        FROM arte_article_export WHERE state = 'PENDING' ORDER BY created_at, id LIMIT 4
                        """).map((row, metadata) -> new PendingExport(
                        new Export(row.get("id", String.class),
                                new Target(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                                        row.get("article_id", String.class)), row.get("revision_no", Long.class),
                                ExportFormat.valueOf(row.get("format", String.class)), row.get("state", String.class)),
                        row.get("subject_id", String.class))).all();
    }

    Mono<Void> finish(Export job, String subject, String state, byte[] payload) {
        DatabaseClient.GenericExecuteSpec query = scoped(job.target(), """
                        UPDATE arte_article_export SET state = :state, payload = :payload
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id
                          AND revision_no = :revision AND format = :format AND subject_id = :subject AND state = 'PENDING'
                        """).bind("id", job.id()).bind("revision", job.revisionNo()).bind("format", job.format().name())
                .bind("subject", subject).bind("state", state);
        return (payload == null ? query.bindNull("payload", ByteBuffer.class) : query.bind("payload", ByteBuffer.wrap(payload))).then();
    }

    /**
     * 待生成的导出及其请求主体。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/02 12:47 ✾
     */
    record PendingExport(Export job, String subject) {
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId())
                .bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }
}
