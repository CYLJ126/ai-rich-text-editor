package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleOrganization.*;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;

/**
 * 保存自动共享规则、授权来源和处理任务。
 */
public final class ArticleSharingStore {

    private static final String SCOPE = "tenant_id=? AND workspace_id=? AND ";
    private static final RowMapper<ShareRule> RULE = (row, index) -> {
        Scope scope = scope(row);
        return new ShareRule(row.getString("id"), new Container(scope, new ResourceRef(scope.tenantId(),
                new ResourceType(row.getString("container_kind")), row.getString("container_id"))),
                new Recipient(RecipientKind.valueOf(row.getString("recipient_kind")), row.getString("recipient_value")),
                ShareMode.valueOf(row.getString("mode")), instant(row, "expires_at"), row.getLong("version"), List.of());
    };
    private static final RowMapper<Job> JOB = (row, index) -> new Job(row.getString("id"), scope(row),
            row.getString("rule_id"), row.getString("article_id"), row.getLong("relation_generation"),
            row.getLong("rule_version"), row.getString("actor_id"), instant(row, "accepted_at"),
            row.getInt("attempts"), row.getString("state"), row.getString("reason"));
    private final JdbcTemplate jdbc;

    public ArticleSharingStore(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
        jdbc.queryForList("SELECT id FROM arte_article_share_job WHERE 1=0");
    }

    /**
     * 共享授权对应的规则和成员来源。
     *
     * @param grantId    授权记录标识
     * @param articleId  文章标识
     * @param generation 当前处理或使用的代次
     * @param enabled    当前是否启用
     */
    public record Source(String grantId, String articleId, long generation, boolean enabled) {
    }

    /**
     * 自动共享后台任务的处理进度。
     *
     * @param id          当前记录的标识
     * @param scope       所属租户和工作空间
     * @param ruleId      共享规则标识
     * @param articleId   文章标识
     * @param generation  当前处理或使用的代次
     * @param ruleVersion 共享规则版本
     * @param actor       执行操作的可信身份
     * @param acceptedAt  操作受理时间
     * @param attempts    后台任务已尝试次数
     * @param state       当前处理状态
     * @param reason      保存、状态变更或未处理的原因
     */
    public record Job(String id, Scope scope, String ruleId, String articleId, long generation, long ruleVersion,
                      String actor, Instant acceptedAt, int attempts, String state, String reason) {
    }

    public Optional<ShareRule> rule(Scope scope, String id, boolean current) {
        return jdbc.query("SELECT * FROM arte_article_share_rule WHERE " + SCOPE + "id=?" + lock(current),
                        RULE, scope.tenantId(), scope.workspaceId(), id).stream().findFirst()
                .map(rule -> new ShareRule(rule.id(), rule.container(), rule.recipient(), rule.mode(), rule.expiresAt(),
                        rule.version(), exclusions(rule.id(), current)));
    }

    public List<String> rules(Container container, boolean automaticOnly) {
        Scope scope = container.scope();
        return jdbc.queryForList("SELECT id FROM arte_article_share_rule WHERE " + SCOPE
                        + "container_kind=? AND container_id=? AND " + (automaticOnly ? "mode='AUTOMATIC'" : "mode<>'REVOKED'")
                        + " ORDER BY id", String.class, scope.tenantId(), scope.workspaceId(), container.resource().type().value(),
                container.resource().resourceId());
    }

    public void insert(ShareRule rule, String actor) {
        Scope scope = rule.container().scope();
        jdbc.update("""
                        INSERT INTO arte_article_share_rule(id,tenant_id,workspace_id,container_kind,container_id,
                        recipient_kind,recipient_value,mode,expires_at,version,created_by) VALUES(?,?,?,?,?,?,?,?,?,0,?)
                        """, rule.id(), scope.tenantId(), scope.workspaceId(), rule.container().resource().type().value(),
                rule.container().resource().resourceId(), rule.recipient().kind().name(), rule.recipient().value(),
                rule.mode().name(), time(rule.expiresAt()), actor);
        setExclusions(rule.id(), rule.exclusions());
    }

    public boolean update(ShareRule rule, long expected) {
        Scope scope = rule.container().scope();
        if (jdbc.update("UPDATE arte_article_share_rule SET mode=?,version=? WHERE " + SCOPE + "id=? AND version=?",
                rule.mode().name(), rule.version(), scope.tenantId(), scope.workspaceId(), rule.id(), expected) != 1) {
            return false;
        }
        setExclusions(rule.id(), rule.exclusions());
        return true;
    }

    private List<Exclusion> exclusions(String ruleId, boolean current) {
        return jdbc.query("SELECT article_id,subject_id FROM arte_article_share_rule_exclusion WHERE rule_id=?"
                + " ORDER BY article_id,subject_id" + lock(current), (row, index) ->
                new Exclusion(unslot(row.getString(1)), unslot(row.getString(2))), ruleId);
    }

    private void setExclusions(String id, List<Exclusion> exclusions) {
        jdbc.update("DELETE FROM arte_article_share_rule_exclusion WHERE rule_id=?", id);
        for (Exclusion exclusion : exclusions) {
            jdbc.update("INSERT INTO arte_article_share_rule_exclusion(rule_id,article_id,subject_id) VALUES(?,?,?)",
                    id, slot(exclusion.articleId()), slot(exclusion.subjectId()));
        }
    }

    public Optional<Source> source(Scope scope, String rule, String grant, boolean current) {
        return jdbc.query("SELECT grant_id,article_id,relation_generation,enabled FROM arte_article_share_rule_grant WHERE "
                        + SCOPE + "rule_id=? AND grant_id=?" + lock(current), ArticleSharingStore::source,
                scope.tenantId(), scope.workspaceId(), rule, grant).stream().findFirst();
    }

    public List<Source> sources(String rule, boolean current) {
        return jdbc.query("SELECT grant_id,article_id,relation_generation,enabled FROM arte_article_share_rule_grant "
                + "WHERE rule_id=? ORDER BY article_id,relation_generation" + lock(current), ArticleSharingStore::source, rule);
    }

    public boolean hasSource(ShareRule rule, String article, long generation) {
        return !jdbc.queryForList("SELECT grant_id FROM arte_article_share_rule_grant WHERE "
                        + SCOPE + "rule_id=? AND article_id=? AND relation_generation=? FOR UPDATE", String.class,
                rule.container().scope().tenantId(), rule.container().scope().workspaceId(), rule.id(), article, generation).isEmpty();
    }

    public void insertSource(ShareRule rule, String grant, String article, long generation) {
        Scope scope = rule.container().scope();
        jdbc.update("""
                INSERT INTO arte_article_share_rule_grant(grant_id,tenant_id,workspace_id,rule_id,article_id,
                relation_generation,enabled) VALUES(?,?,?,?,?,?,TRUE)
                """, grant, scope.tenantId(), scope.workspaceId(), rule.id(), article, generation);
    }

    public void disableSource(String grant) {
        jdbc.update("UPDATE arte_article_share_rule_grant SET enabled=FALSE WHERE grant_id=?", grant);
    }

    public static Optional<Long> relation(ArticleOrganizationStore organization, Container container,
                                          String articleId, boolean current) {
        Scope scope = container.scope();
        String id = container.resource().resourceId();
        if (container.resource().type().equals(ARTICLE_FOLDER)) {
            Target target = new Target(scope, articleId);
            return organization.folder(scope, id, current).filter(row -> row.state().equals("ACTIVE"))
                    .flatMap(row -> organization.position(target, current))
                    .filter(position -> id.equals(position.folderId()))
                    .map(position -> organization.folderGeneration(target, current));
        }
        return organization.collection(scope.tenantId(), id, current)
                .filter(row -> row.view().scope().equals(scope) && row.state().equals("ACTIVE"))
                .flatMap(row -> organization.members(scope, id, List.of(articleId), current, 1, 0).stream().findFirst())
                .map(ArticleOrganizationStore.Relation::generation);
    }

    public static boolean excluded(ShareRule rule, String articleId, String subject) {
        return rule.exclusions().stream().anyMatch(item -> (item.articleId() == null || item.articleId().equals(articleId))
                && (item.subjectId() == null || item.subjectId().equals(subject)));
    }

    public void enqueue(Job job) {
        jdbc.update("""
                        INSERT INTO arte_article_share_job(id,tenant_id,workspace_id,rule_id,article_id,relation_generation,
                        rule_version,actor_id,accepted_at,next_attempt,attempts,state) VALUES(?,?,?,?,?,?,?,?,?,?,0,'PENDING')
                        """, job.id(), job.scope().tenantId(), job.scope().workspaceId(), job.ruleId(), job.articleId(),
                job.generation(), job.ruleVersion(), job.actor(), time(job.acceptedAt()), time(job.acceptedAt()));
    }

    public List<Job> ready(Instant now) {
        return jdbc.query("SELECT * FROM arte_article_share_job WHERE state='PENDING' AND next_attempt<=? ORDER BY next_attempt,id LIMIT 20",
                JOB, time(now));
    }

    public Optional<Job> currentJob(String id) {
        return jdbc.query("SELECT * FROM arte_article_share_job WHERE id=? FOR UPDATE", JOB, id).stream().findFirst();
    }

    public List<Job> jobs(Scope scope, String rule) {
        return jdbc.query("SELECT * FROM arte_article_share_job WHERE " + SCOPE
                        + "rule_id=? ORDER BY accepted_at DESC,id DESC LIMIT 100",
                JOB, scope.tenantId(), scope.workspaceId(), rule);
    }

    public void finish(Job job, String state, String reason, Instant retryAt) {
        jdbc.update("UPDATE arte_article_share_job SET state=?,reason=?,next_attempt=?,attempts=attempts+1"
                        + " WHERE id=? AND state='PENDING' AND attempts=?",
                state, reason, time(retryAt), job.id(), job.attempts());
    }

    private static Source source(ResultSet row, int index) throws SQLException {
        return new Source(row.getString(1), row.getString(2), row.getLong(3), row.getBoolean(4));
    }

    private static Scope scope(ResultSet row) throws SQLException {
        return new Scope(row.getString("tenant_id"), row.getString("workspace_id"));
    }

    private static Timestamp time(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static String slot(String value) {
        return value == null ? "" : value;
    }

    private static String unslot(String value) {
        return value.isEmpty() ? null : value;
    }

    private static String lock(boolean current) {
        return current ? " FOR UPDATE" : "";
    }
}
