package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleSearch.Notice;
import com.arte.article.contract.ArticleSearch.Rebuild;
import com.arte.article.contract.ArticleSearch.Status;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.domain.ArticleProjectionRetryPolicy;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 保存文章检索用的正文投影和索引任务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleSearchStore {

    private static final String SCOPE = "tenant_id=? AND workspace_id=?";
    public static final String INITIAL_GENERATION = "initial";
    public static final int MAX_ATTEMPTS = ArticleProjectionRetryPolicy.MAX_ATTEMPTS;
    private static final RowMapper<Work> WORK = (row, index) -> new Work(scope(row), Kind.valueOf(row.getString("kind")),
            row.getString("resource_id"), row.getLong("source_version"), row.getLong("fencing"), row.getInt("attempts"));
    private static final RowMapper<Build> BUILD = (row, index) -> new Build(new Rebuild(scope(row), row.getString("state"),
            row.getString("active_generation"), row.getString("build_generation"), row.getLong("version"),
            row.getString("phase"), row.getLong("indexed_count"), row.getString("error_code")),
            row.getString("after_id"), row.getLong("fencing"), row.getInt("attempts"));
    private final JdbcTemplate jdbc;
    private final ArticleSemanticStore semantic;

    public ArticleSearchStore(ArticlePersistenceContext context) {
        this(context, null);
    }

    public ArticleSearchStore(ArticlePersistenceContext context, ArticleSemanticStore semantic) {
        jdbc = new JdbcTemplate(context.dataSource());
        this.semantic = semantic;
    }

    /**
     * 待处理的文章索引投影任务。
     *
     * @param scope         所属租户和工作空间
     * @param kind          记录、请求或结果的类型
     * @param id            当前记录的标识
     * @param sourceVersion 读取时固定的来源版本
     * @param fence         后台任务当前的领取代次
     * @param attempts      后台任务已尝试次数
     */
    public record Work(Scope scope, Kind kind, String id, long sourceVersion, long fence, int attempts) {
    }

    /**
     * 一次索引构建及其进度。
     *
     * @param view     当前记录对调用方可见的业务信息
     * @param after    续读使用的上一条记录位置
     * @param fence    后台任务当前的领取代次
     * @param attempts 后台任务已尝试次数
     */
    public record Build(Rebuild view, String after, long fence, int attempts) {
    }

    public void verifySchema() {
        jdbc.queryForList("SELECT fencing,applied_version FROM arte_article_search_work WHERE 1=0");
        jdbc.queryForList("SELECT active_generation,build_generation FROM arte_article_search_scope WHERE 1=0");
        jdbc.queryForList("SELECT sequence_no,kind FROM arte_article_notice WHERE 1=0");
    }

    public void notice(Target target, String kind, Instant now) {
        jdbc.update("INSERT INTO arte_article_notice(tenant_id,workspace_id,article_id,kind,created_at) VALUES(?,?,?,?,?)",
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), kind, Timestamp.from(now));
    }

    public List<Notice> notices(Target target, long after, int limit) {
        return jdbc.query("""
                        SELECT sequence_no,kind,created_at FROM arte_article_notice
                        WHERE tenant_id=? AND workspace_id=? AND article_id=? AND sequence_no>?
                        ORDER BY sequence_no LIMIT ?
                        """, (row, index) -> new Notice(row.getLong(1), row.getString(2), row.getTimestamp(3).toInstant()),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), after, limit);
    }

    public long latestNotice(Target target) {
        return jdbc.queryForObject("""
                SELECT coalesce(max(sequence_no),0) FROM arte_article_notice
                WHERE tenant_id=? AND workspace_id=? AND article_id=?
                """, Long.class, target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
    }

    /**
     * 业务写入与最新所需投影版本同事务登记，旧写入不能覆盖较新版本。
     */
    public void dirty(Kind kind, Scope scope, String id, long version, Instant now) {
        if (semantic != null && kind == Kind.PRIVATE) {
            semantic.dirty(new Target(scope, id), version, null, now);
        }
        enqueue(kind, scope, id, version, now);
    }

    public void dirtyMetadata(Target target, long version, Instant now) {
        enqueue(Kind.PRIVATE, target.scope(), target.articleId(), version, now);
    }

    /**
     * 字典改名与投影任务同库提交。相同文章版本也须重新投影，作废正在运行的旧租约。
     */
    public void enqueueForTagRename(Scope scope, String tagId, Instant now) {
        List<Target> targets = jdbc.query("""
                SELECT b.resource_id FROM arte_platform_resource_tag b
                JOIN arte_article_document d ON d.tenant_id=b.tenant_id AND d.workspace_id=b.workspace_id AND d.id=b.resource_id
                WHERE b.tenant_id=? AND b.workspace_id=? AND b.tag_id=? AND b.resource_type='article' AND d.state='ACTIVE'
                ORDER BY b.resource_id
                """, (row, index) -> new Target(scope, row.getString(1)), scope.tenantId(), scope.workspaceId(), tagId);
        for (Target target : targets) {
            long version = jdbc.queryForObject("SELECT version FROM arte_article_document WHERE " + SCOPE + " AND id=? FOR UPDATE",
                    Long.class, scope.tenantId(), scope.workspaceId(), target.articleId());
            int refreshed = jdbc.update("""
                    UPDATE arte_article_search_work SET source_version=?,state='PENDING',attempts=0,
                      fencing=fencing+1,run_at=?,lease_until=NULL,error_code=NULL
                    WHERE kind='PRIVATE' AND resource_id=? AND source_version<=?
                    """, version, Timestamp.from(now), target.articleId(), version);
            if (refreshed == 0) enqueue(Kind.PRIVATE, scope, target.articleId(), version, now);
        }
    }

    private void enqueue(Kind kind, Scope scope, String id, long version, Instant now) {
        List<Work> old = jdbc.query("SELECT * FROM arte_article_search_work WHERE kind=? AND resource_id=? FOR UPDATE", WORK,
                kind.name(), id);
        if (old.isEmpty()) {
            jdbc.update("""
                    INSERT INTO arte_article_search_work(kind,resource_id,tenant_id,workspace_id,source_version,state,attempts,run_at,fencing)
                    VALUES(?,?,?,?,?,'PENDING',0,?,0)
                    """, kind.name(), id, scope.tenantId(), scope.workspaceId(), version, Timestamp.from(now));
        } else if (old.getFirst().sourceVersion() < version) {
            jdbc.update("""
                    UPDATE arte_article_search_work SET source_version=?,state='PENDING',attempts=0,run_at=?,lease_until=NULL,error_code=NULL
                    WHERE kind=? AND resource_id=?
                    """, version, Timestamp.from(now), kind.name(), id);
        }
    }

    public List<Work> due(Instant now) {
        Timestamp time = Timestamp.from(now);
        return jdbc.query("""
                SELECT * FROM arte_article_search_work WHERE
                (state='PENDING' AND run_at<=?) OR (state='RUNNING' AND lease_until<=?)
                ORDER BY run_at,kind,resource_id LIMIT 12
                """, WORK, time, time);
    }

    public Optional<Work> claim(Work work, Instant now) {
        Timestamp time = Timestamp.from(now);
        if (work.attempts() >= MAX_ATTEMPTS) {
            jdbc.update("""
                    UPDATE arte_article_search_work SET state='FAILED',lease_until=NULL,error_code='RETRY_LIMIT'
                    WHERE kind=? AND resource_id=? AND source_version=? AND fencing=? AND state='RUNNING' AND lease_until<=?
                    """, work.kind().name(), work.id(), work.sourceVersion(), work.fence(), time);
            return Optional.empty();
        }
        int changed = jdbc.update("""
                        UPDATE arte_article_search_work SET state='RUNNING',fencing=fencing+1,attempts=attempts+1,lease_until=?
                        WHERE kind=? AND resource_id=? AND source_version=? AND fencing=?
                        AND ((state='PENDING' AND run_at<=?) OR (state='RUNNING' AND lease_until<=?))
                        """, Timestamp.from(now.plusSeconds(45)), work.kind().name(), work.id(), work.sourceVersion(), work.fence(),
                time, time);
        return changed == 1 ? Optional.of(new Work(work.scope(), work.kind(), work.id(), work.sourceVersion(),
                work.fence() + 1, work.attempts() + 1)) : Optional.empty();
    }

    public void finish(Work work, Long version, Instant now) {
        boolean completed = version != null;
        String state = completed ? "DONE" : work.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING";
        jdbc.update("""
                        UPDATE arte_article_search_work SET state=?,applied_version=coalesce(?,applied_version),run_at=?,lease_until=NULL,error_code=?
                        WHERE kind=? AND resource_id=? AND source_version=? AND fencing=? AND state='RUNNING' AND lease_until>?
                        """, state, version, Timestamp.from(completed ? now : retryAt(now, work.attempts())),
                completed ? null : "INDEX_UNAVAILABLE", work.kind().name(), work.id(), work.sourceVersion(), work.fence(), Timestamp.from(now));
    }

    public void retry(Scope scope, Instant now) {
        jdbc.update("UPDATE arte_article_search_work SET state='PENDING',attempts=0,run_at=?,error_code=NULL WHERE "
                + SCOPE + " AND state='FAILED'", Timestamp.from(now), scope.tenantId(), scope.workspaceId());
    }

    public Build generation(Scope scope, boolean lock) {
        return jdbc.query("SELECT * FROM arte_article_search_scope WHERE " + SCOPE + (lock ? " FOR UPDATE" : ""), BUILD,
                scope.tenantId(), scope.workspaceId()).stream().findFirst().orElseGet(() ->
                new Build(new Rebuild(scope, "READY", INITIAL_GENERATION, null, 0, "PRIVATE", 0, null), "", 0, 0));
    }

    public Rebuild start(Scope scope, String generation, long expected, Instant now) {
        Build old = generation(scope, true);
        if (old.view().version() != expected || old.view().buildGeneration() != null) {
            return null;
        }
        if (expected == 0) {
            jdbc.update("""
                    INSERT INTO arte_article_search_scope(tenant_id,workspace_id,active_generation,build_generation,state,
                      version,phase,after_id,indexed_count,attempts,run_at,fencing)
                    VALUES(?,?,?,?,'BUILDING',1,'PRIVATE','',0,0,?,0)
                    """, scope.tenantId(), scope.workspaceId(), old.view().activeGeneration(), generation, Timestamp.from(now));
        } else {
            jdbc.update("""
                    UPDATE arte_article_search_scope SET build_generation=?,state='BUILDING',version=version+1,
                    phase='PRIVATE',after_id='',indexed_count=0,attempts=0,run_at=?,lease_until=NULL,error_code=NULL
                    WHERE tenant_id=? AND workspace_id=? AND version=?
                    """, generation, Timestamp.from(now), scope.tenantId(), scope.workspaceId(), expected);
        }
        retry(scope, now);
        return generation(scope, true).view();
    }

    public Rebuild manage(Scope scope, String state, long expected, Instant now) {
        Build current = generation(scope, true);
        if (current.view().version() != expected || current.view().buildGeneration() == null
                || state.equals("PAUSED") && !current.view().state().equals("BUILDING")
                || state.equals("BUILDING") && !List.of("PAUSED", "FAILED").contains(current.view().state())) {
            return null;
        }
        jdbc.update("""
                UPDATE arte_article_search_scope SET state=?,version=version+1,lease_until=NULL,run_at=?,attempts=0,error_code=NULL,
                    build_generation=CASE WHEN ?='CANCELLED' THEN NULL ELSE build_generation END
                WHERE tenant_id=? AND workspace_id=? AND version=?
                """, state, Timestamp.from(now), state, scope.tenantId(), scope.workspaceId(), expected);
        if (state.equals("BUILDING")) {
            retry(scope, now);
        }
        return generation(scope, true).view();
    }

    public List<Build> dueBuilds(Instant now) {
        Timestamp time = Timestamp.from(now);
        return jdbc.query("""
                SELECT * FROM arte_article_search_scope WHERE state='BUILDING' AND run_at<=?
                AND (lease_until IS NULL OR lease_until<=?) ORDER BY run_at,tenant_id,workspace_id LIMIT 3
                """, BUILD, time, time);
    }

    public Optional<Build> claimBuild(Build build, Instant now) {
        Scope scope = build.view().scope();
        Timestamp time = Timestamp.from(now);
        if (build.attempts() >= MAX_ATTEMPTS) {
            jdbc.update("""
                    UPDATE arte_article_search_scope SET state='FAILED',error_code='RETRY_LIMIT',lease_until=NULL,version=version+1
                    WHERE tenant_id=? AND workspace_id=? AND version=? AND fencing=? AND state='BUILDING' AND lease_until<=?
                    """, scope.tenantId(), scope.workspaceId(), build.view().version(), build.fence(), time);
            return Optional.empty();
        }
        int changed = jdbc.update("""
                UPDATE arte_article_search_scope SET lease_until=?,fencing=fencing+1,attempts=attempts+1
                WHERE tenant_id=? AND workspace_id=? AND version=? AND fencing=? AND state='BUILDING'
                AND (lease_until IS NULL OR lease_until<=?)
                """, Timestamp.from(now.plusSeconds(90)), scope.tenantId(), scope.workspaceId(), build.view().version(), build.fence(), time);
        return changed == 1 ? Optional.of(new Build(build.view(), build.after(), build.fence() + 1, build.attempts() + 1))
                : Optional.empty();
    }

    public boolean checkpoint(Build build, String phase, String after, int count, boolean publish, Instant now) {
        Scope scope = build.view().scope();
        return jdbc.update("""
                        UPDATE arte_article_search_scope SET phase=?,after_id=?,indexed_count=indexed_count+?,attempts=0,
                            lease_until=NULL,run_at=?,error_code=NULL,state=?,version=version+?,
                            active_generation=?,build_generation=?
                        WHERE tenant_id=? AND workspace_id=? AND state='BUILDING' AND version=? AND fencing=? AND lease_until>?
                        """, phase, after, count, Timestamp.from(phase.equals("VERIFY") && !publish ? now.plusSeconds(5) : now),
                publish ? "READY" : "BUILDING", publish ? 1 : 0,
                publish ? build.view().buildGeneration() : build.view().activeGeneration(),
                publish ? null : build.view().buildGeneration(), scope.tenantId(), scope.workspaceId(), build.view().version(),
                build.fence(), Timestamp.from(now)) == 1;
    }

    public void buildFailed(Build build, String code, Instant now) {
        Scope scope = build.view().scope();
        boolean terminal = build.attempts() >= MAX_ATTEMPTS || List.of("WORKSPACE_NOT_ACTIVE", "LIVE_PROJECTION_FAILED").contains(code);
        jdbc.update("""
                        UPDATE arte_article_search_scope SET state=?,version=version+?,error_code=?,run_at=?,lease_until=NULL
                        WHERE tenant_id=? AND workspace_id=? AND version=? AND fencing=? AND state='BUILDING' AND lease_until>?
                        """, terminal ? "FAILED" : "BUILDING", terminal ? 1 : 0, code, Timestamp.from(retryAt(now, build.attempts())),
                scope.tenantId(), scope.workspaceId(), build.view().version(), build.fence(), Timestamp.from(now));
    }

    public Status status(Scope scope, boolean available) {
        Rebuild current = generation(scope, false).view();
        return jdbc.queryForObject("""
                SELECT count(case when state in ('PENDING','RUNNING') then 1 end),
                       count(case when state='FAILED' then 1 end),
                       count(case when applied_version is not null then 1 end),
                       min(case when state in ('PENDING','RUNNING') then run_at end)
                FROM arte_article_search_work WHERE tenant_id=? AND workspace_id=?
                """, (row, index) -> {
            Timestamp oldest = row.getTimestamp(4);
            return new Status(current, row.getLong(1), row.getLong(2), row.getLong(3),
                    oldest == null ? null : oldest.toInstant(), available);
        }, scope.tenantId(), scope.workspaceId());
    }

    public boolean hasUnfinished(Scope scope) {
        return !jdbc.queryForList("SELECT resource_id FROM arte_article_search_work WHERE " + SCOPE
                + " AND state<>'DONE' LIMIT 1 FOR UPDATE", String.class, scope.tenantId(), scope.workspaceId()).isEmpty();
    }

    public boolean hasFailed(Scope scope) {
        return !jdbc.queryForList("SELECT resource_id FROM arte_article_search_work WHERE " + SCOPE
                + " AND state='FAILED' LIMIT 1", String.class, scope.tenantId(), scope.workspaceId()).isEmpty();
    }

    public BigDecimal workWatermark(Scope scope) {
        return jdbc.queryForObject("SELECT coalesce(sum(fencing),0) FROM arte_article_search_work WHERE " + SCOPE,
                BigDecimal.class, scope.tenantId(), scope.workspaceId());
    }

    private static Scope scope(ResultSet row) throws SQLException {
        return new Scope(row.getString("tenant_id"), row.getString("workspace_id"));
    }

    public static Instant retryAt(Instant now, int attempts) {
        return ArticleProjectionRetryPolicy.retryAt(now, attempts);
    }
}
