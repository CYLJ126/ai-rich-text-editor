package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/**
 * 文章语义处理存储。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public final class ArticleSemanticStore {

    public static final int MAX_ATTEMPTS = 6;
    private static final RowMapper<Work> WORK = (row, index) -> new Work(
            new Target(new Scope(row.getString("tenant_id"), row.getString("workspace_id")), row.getString("article_id")),
            row.getLong("source_version"), row.getLong("fencing"), row.getInt("attempts"));
    private final JdbcTemplate jdbc;

    public ArticleSemanticStore(ArticlePersistenceContext context) {
        this(context, true);
    }

    public ArticleSemanticStore(ArticlePersistenceContext context, boolean verifySchema) {
        jdbc = new JdbcTemplate(context.dataSource());
        if (verifySchema) {
            jdbc.queryForList("SELECT applied_model,applied_version,applied_fence,cleanup_pending FROM arte_article_semantic_work WHERE 1=0");
        }
    }

    public record Work(Target target, long version, long fence, int attempts) {}

    public record Cleanup(Target target, long version, long fence) {}

    public record Applied(long version, long fence) {}

    public Map<String, Applied> applied(String model, List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        List<Object> args = new ArrayList<>();
        args.add(model);
        args.addAll(ids);
        String slots = String.join(",", Collections.nCopies(ids.size(), "?"));
        return jdbc.query("SELECT article_id,applied_version,applied_fence FROM arte_article_semantic_work "
                + "WHERE applied_model=? AND article_id IN (" + slots + ")", rows -> {
            Map<String, Applied> versions = new HashMap<>();
            while (rows.next()) versions.put(rows.getString(1), new Applied(rows.getLong(2), rows.getLong(3)));
            return versions;
        }, args.toArray());
    }

    /** 调用方在文章事务内持有文章头锁。重建可重试失败任务或填充新模型。 */
    public void dirty(Target target, long version, String rebuildModel, Instant now) {
        String id = target.articleId();
        List<Work> old = jdbc.query("SELECT * FROM arte_article_semantic_work WHERE article_id=? FOR UPDATE", WORK, id);
        if (old.isEmpty()) {
            jdbc.update("""
                    INSERT INTO arte_article_semantic_work
                      (article_id,tenant_id,workspace_id,source_version,state,attempts,fencing,run_at)
                    VALUES (?,?,?,?,'PENDING',0,0,?)
                    """, id, target.scope().tenantId(), target.scope().workspaceId(), version, Timestamp.from(now.plusSeconds(5)));
        } else {
            jdbc.update("""
                    UPDATE arte_article_semantic_work SET source_version=?,state='PENDING',attempts=0,lease_until=NULL,run_at=?
                    WHERE article_id=? AND (source_version<? OR (source_version=? AND ? IS NOT NULL
                       AND (state='FAILED' OR (state='DONE' AND (applied_model IS NULL OR applied_model<>?)))))
                    """, version, Timestamp.from(now.plusSeconds(5)), id, version, version, rebuildModel, rebuildModel);
        }
    }

    public List<Work> due(Instant now) {
        Timestamp time = Timestamp.from(now);
        jdbc.update("""
                UPDATE arte_article_semantic_work SET state='FAILED',lease_until=NULL
                WHERE state='RUNNING' AND lease_until<=? AND attempts>=?
                """, time, MAX_ATTEMPTS);
        return jdbc.query("""
                SELECT * FROM arte_article_semantic_work
                WHERE (state='PENDING' AND run_at<=?) OR (state='RUNNING' AND lease_until<=?)
                ORDER BY run_at,article_id LIMIT 4
                """, WORK, time, time);
    }

    public List<Cleanup> pendingCleanup(String model) {
        return jdbc.query("""
                SELECT tenant_id,workspace_id,article_id,applied_version,applied_fence FROM arte_article_semantic_work
                WHERE applied_model=? AND cleanup_pending=1 ORDER BY article_id LIMIT 4
                """, (row, index) -> new Cleanup(new Target(new Scope(row.getString(1), row.getString(2)), row.getString(3)),
                row.getLong(4), row.getLong(5)), model);
    }

    public void cleaned(Cleanup cleanup, String model) {
        jdbc.update("""
                UPDATE arte_article_semantic_work SET cleanup_pending=0
                WHERE article_id=? AND applied_model=? AND applied_version=? AND applied_fence=?
                """, cleanup.target().articleId(), model, cleanup.version(), cleanup.fence());
    }

    public Optional<Work> claim(Work work, Instant now) {
        Timestamp time = Timestamp.from(now);
        int changed = jdbc.update("""
                UPDATE arte_article_semantic_work SET state='RUNNING',lease_until=?,attempts=attempts+1,fencing=fencing+1
                WHERE article_id=? AND source_version=? AND fencing=? AND attempts<?
                  AND ((state='PENDING' AND run_at<=?) OR (state='RUNNING' AND lease_until<=?))
                """, Timestamp.from(now.plusSeconds(120)), work.target().articleId(), work.version(), work.fence(), MAX_ATTEMPTS, time, time);
        return changed == 0 ? Optional.empty()
                : Optional.of(new Work(work.target(), work.version(), work.fence() + 1, work.attempts() + 1));
    }

    public boolean renew(Work work, Instant now) {
        return jdbc.update("""
                UPDATE arte_article_semantic_work SET lease_until=?
                WHERE article_id=? AND source_version=? AND fencing=? AND state='RUNNING' AND lease_until>?
                """, Timestamp.from(now.plusSeconds(120)), work.target().articleId(), work.version(), work.fence(), Timestamp.from(now)) == 1;
    }

    public boolean publish(Work work, String model, Instant now) {
        return jdbc.update("""
                UPDATE arte_article_semantic_work
                SET state='DONE',applied_model=?,applied_version=source_version,applied_fence=fencing,lease_until=NULL,cleanup_pending=1
                WHERE article_id=? AND source_version=? AND fencing=? AND state='RUNNING' AND lease_until>?
                """, model, work.target().articleId(), work.version(), work.fence(), Timestamp.from(now)) == 1;
    }

    /**
     * 全文可查询后推进在线版本，向量任务继续持有租约。
     */
    public boolean publishText(Work work, String model, Instant now) {
        return jdbc.update("""
                UPDATE arte_article_semantic_work
                SET applied_model=?,applied_version=source_version,applied_fence=fencing,cleanup_pending=1
                WHERE article_id=? AND source_version=? AND fencing=? AND state='RUNNING' AND lease_until>?
                """, model, work.target().articleId(), work.version(), work.fence(), Timestamp.from(now)) == 1;
    }

    public void retry(Work work, Instant now) {
        jdbc.update("""
                UPDATE arte_article_semantic_work SET state=?,lease_until=NULL,run_at=?
                WHERE article_id=? AND source_version=? AND fencing=? AND state='RUNNING' AND lease_until>?
                """, work.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING",
                Timestamp.from(now.plusSeconds(1L << work.attempts())), work.target().articleId(), work.version(), work.fence(), Timestamp.from(now));
    }
}
