package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleCollaboration.Export;
import com.arte.article.contract.ArticleCollaboration.ExportFormat;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.arte.article.infrastructure.ArticleCollaborationStore.lock;
import static com.arte.article.infrastructure.ArticleCollaborationStore.timestamp;

/**
 * 保存文章导出任务及其生成状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleExportStore {

    private static final RowMapper<Row> ROW = (row, index) -> new Row(new Export(row.getString("id"),
            new Target(new Scope(row.getString("tenant_id"), row.getString("workspace_id")), row.getString("article_id")),
            row.getLong("revision_no"), ExportFormat.valueOf(row.getString("format")), row.getString("state")), row.getString("subject_id"));
    private final JdbcTemplate jdbc;

    public ArticleExportStore(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
    }

    /**
     * 已登记的导出任务和产物位置。
     *
     * @param view    当前记录对调用方可见的业务信息
     * @param subject 执行操作或被授予权限的主体
     */
    public record Row(Export view, String subject) {
    }

    public void create(Export job, String actor, Instant now) {
        Target target = job.target();
        jdbc.update("""
                        INSERT INTO arte_article_export(id,tenant_id,workspace_id,article_id,revision_no,subject_id,format,state,created_at)
                        VALUES(?,?,?,?,?,?,?,'PENDING',?)
                        """, job.id(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                job.revisionNo(), actor, job.format().name(), timestamp(now));
    }

    public Optional<Row> get(String id, boolean current) {
        return jdbc.query("SELECT id,tenant_id,workspace_id,article_id,revision_no,subject_id,format,state FROM arte_article_export "
                + "WHERE id=?" + lock(current), ROW, id).stream().findFirst();
    }

    public List<Row> pending() {
        return jdbc.query("SELECT id,tenant_id,workspace_id,article_id,revision_no,subject_id,format,state FROM arte_article_export "
                + "WHERE state='PENDING' ORDER BY created_at,id LIMIT 4", ROW);
    }

    public Optional<byte[]> bytes(String id) {
        return jdbc.query("SELECT payload FROM arte_article_export WHERE id=? AND state='READY'",
                (row, index) -> row.getBytes(1), id).stream().findFirst();
    }

    public boolean finish(String id, String state, byte[] payload) {
        return jdbc.update("UPDATE arte_article_export SET state=?,payload=? WHERE id=? AND state='PENDING'", state, payload, id) == 1;
    }
}
