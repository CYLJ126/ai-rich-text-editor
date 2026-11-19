package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleGovernance.*;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 保存模板、引用、审阅、维护和站内通知。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 17:50 ✾
 */
public final class ArticleGovernanceStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;

    public ArticleGovernanceStore(ArticlePersistenceContext persistence) {
        jdbc = new JdbcTemplate(persistence.dataSource());
        for (String table : List.of("template", "reference", "copy_decision", "review", "review_note", "maintenance", "inbox", "writing_profile")) {
            jdbc.queryForList("select 1 from arte_article_" + table + " where 1=0");
        }
    }

    public void insertTemplate(Template template, Instant now) {
        Target source = template.source().target();
        jdbc.update("""
                        insert into arte_article_template (id,tenant_id,workspace_id,article_id,revision_no,name,active,version,created_at)
                        values (?,?,?,?,?,?,?,?,?)
                        """, template.id(), source.scope().tenantId(), source.scope().workspaceId(), source.articleId(), template.source().revisionNo(),
                template.name(), template.active(), template.version(), time(now));
    }

    public Optional<Template> template(Scope scope, String id, boolean lock) {
        return jdbc.query("select * from arte_article_template where tenant_id=? and workspace_id=? and id=?" + locking(lock),
                (row, index) -> template(row), scope.tenantId(), scope.workspaceId(), id).stream().findFirst();
    }

    public List<Template> templates(Scope scope, String after) {
        return jdbc.query("select * from arte_article_template where tenant_id=? and workspace_id=? and active=true and id>? order by id limit 50",
                (row, index) -> template(row), scope.tenantId(), scope.workspaceId(), after);
    }

    public boolean disableTemplate(Scope scope, String id, long version) {
        return jdbc.update("update arte_article_template set active=false, version=version+1 where tenant_id=? and workspace_id=? and id=? and version=? and active=true",
                scope.tenantId(), scope.workspaceId(), id, version) == 1;
    }

    private static Template template(ResultSet row) throws SQLException {
        return new Template(row.getString("id"), new Fixed(target(row, "article_id"), row.getLong("revision_no"), null),
                row.getString("name"), row.getBoolean("active"), row.getLong("version"));
    }

    public void copyDecision(String articleId, Template template, String digest, String subject, Instant now) {
        copyDecision(articleId, template.id(), template.source().target().articleId(), template.source().revisionNo(), digest, subject, now);
    }

    public void copyDecision(String articleId, String templateId, String sourceId, long revision, String digest, String subject, Instant now) {
        jdbc.update("""
                insert into arte_article_copy_decision
                (article_id,template_id,source_id,revision_no,source_digest,decision,audience,approved_by,approved_at)
                values (?,?,?,?,?,'COPY_APPROVED','TARGET_ACL',?,?)
                """, articleId, templateId, sourceId, revision, digest, subject, time(now));
    }

    public void insertLink(Link link) {
        Scope scope = link.article().target().scope();
        jdbc.update("""
                        insert into arte_article_reference
                        (id,tenant_id,workspace_id,article_id,article_revision,article_node,source_id,source_revision,source_node,created_at)
                        values (?,?,?,?,?,?,?,?,?,?)
                        """, link.id(), scope.tenantId(), scope.workspaceId(), link.article().target().articleId(),
                link.article().revisionNo(), link.article().nodeId(), link.source().target().articleId(),
                link.source().revisionNo(), link.source().nodeId(), time(link.createdAt()));
    }

    public boolean deleteLink(Target target, String id) {
        return jdbc.update("delete from arte_article_reference where tenant_id=? and workspace_id=? and article_id=? and id=?",
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), id) == 1;
    }

    public List<Link> links(Target target, boolean incoming, String after) {
        String column = incoming ? "source_id" : "article_id";
        return jdbc.query("select * from arte_article_reference where tenant_id=? and workspace_id=? and " + column + "=? and id>? order by id limit 50",
                (row, index) -> new Link(row.getString("id"),
                        new Fixed(target(row, "article_id"), row.getLong("article_revision"), row.getString("article_node")),
                        new Fixed(target(row, "source_id"), row.getLong("source_revision"), row.getString("source_node")), instant(row, "created_at")),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), after);
    }

    public void insertReview(Review review) {
        Scope scope = review.fixed().target().scope();
        jdbc.update("""
                        insert into arte_article_review
                        (id,tenant_id,workspace_id,article_id,revision_no,requester,reviewer,instruction,state,version,updated_at)
                        values (?,?,?,?,?,?,?,?,?,?,?)
                        """, review.id(), scope.tenantId(), scope.workspaceId(), review.fixed().target().articleId(), review.fixed().revisionNo(),
                review.requester(), review.reviewer(), review.instruction(), review.state().name(), review.version(), time(review.updatedAt()));
    }

    public Optional<Review> review(Target target, String id, boolean lock) {
        return jdbc.query("select * from arte_article_review where tenant_id=? and workspace_id=? and article_id=? and id=?" + locking(lock),
                (row, index) -> review(row), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), id).stream().findFirst();
    }

    public List<Review> reviews(Target target) {
        return jdbc.query("select * from arte_article_review where tenant_id=? and workspace_id=? and article_id=? order by updated_at desc,id limit 50",
                (row, index) -> review(row), target.scope().tenantId(), target.scope().workspaceId(), target.articleId());
    }

    public boolean approved(Target target, long revision, boolean current) {
        return !jdbc.queryForList("select id from arte_article_review where tenant_id=? and workspace_id=? and article_id=?"
                        + " and revision_no=? and state='APPROVED' limit 1" + locking(current), String.class,
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), revision).isEmpty();
    }

    public boolean updateReview(Review review, long expected) {
        return jdbc.update("update arte_article_review set reviewer=?,state=?,version=?,updated_at=? where id=? and version=?",
                review.reviewer(), review.state().name(), review.version(), time(review.updatedAt()), review.id(), expected) == 1;
    }

    private static Review review(ResultSet row) throws SQLException {
        return new Review(row.getString("id"), new Fixed(target(row, "article_id"), row.getLong("revision_no"), null),
                row.getString("requester"), row.getString("reviewer"), row.getString("instruction"), ReviewState.valueOf(row.getString("state")),
                row.getLong("version"), instant(row, "updated_at"));
    }

    public void note(String reviewId, ReviewNote note) {
        jdbc.update("insert into arte_article_review_note (id,review_id,author,body,created_at) values (?,?,?,?,?)",
                note.id(), reviewId, note.author(), note.body(), time(note.createdAt()));
    }

    public List<ReviewNote> notes(String reviewId) {
        return jdbc.query("select * from arte_article_review_note where review_id=? order by created_at desc,id limit 50",
                (row, index) -> new ReviewNote(row.getString("id"), row.getString("author"), row.getString("body"), instant(row, "created_at")), reviewId);
    }

    public Optional<Maintenance> maintenance(Target target, boolean lock) {
        return jdbc.query("select * from arte_article_maintenance where tenant_id=? and workspace_id=? and article_id=?" + locking(lock),
                (row, index) -> maintenance(row), target.scope().tenantId(), target.scope().workspaceId(), target.articleId()).stream().findFirst();
    }

    public List<Maintenance> plans(Scope scope, String subject, String after) {
        return jdbc.query("select * from arte_article_maintenance where tenant_id=? and workspace_id=? and owner_id=? and article_id>? order by article_id limit 50",
                (row, index) -> maintenance(row), scope.tenantId(), scope.workspaceId(), subject, after);
    }

    public List<Maintenance> reminderCandidates(String after, Instant now) {
        return jdbc.query("""
                select * from arte_article_maintenance where article_id>? and
                    (verified_at is not null or due_at<=?) order by article_id limit 50
                """, (row, index) -> maintenance(row), after, time(now));
    }

    public boolean saveMaintenance(Maintenance plan, long expected) {
        Scope scope = plan.target().scope();
        if (expected > 0) {
            return jdbc.update("""
                            update arte_article_maintenance set owner_id=?,applicability=?,verified_revision=?,verified_at=?,due_at=?,version=?
                            where tenant_id=? and workspace_id=? and article_id=? and version=?
                            """, plan.owner(), plan.applicability(), plan.verifiedRevision(), time(plan.verifiedAt()), time(plan.dueAt()), plan.version(),
                    scope.tenantId(), scope.workspaceId(), plan.target().articleId(), expected) == 1;
        }
        try {
            jdbc.update("""
                            insert into arte_article_maintenance (article_id,tenant_id,workspace_id,owner_id,applicability,verified_revision,verified_at,due_at,version)
                            values (?,?,?,?,?,?,?,?,?)
                            """, plan.target().articleId(), scope.tenantId(), scope.workspaceId(), plan.owner(), plan.applicability(),
                    plan.verifiedRevision(), time(plan.verifiedAt()), time(plan.dueAt()), plan.version());
            return true;
        } catch (DuplicateKeyException concurrent) {
            return false;
        }
    }

    private static Maintenance maintenance(ResultSet row) throws SQLException {
        return new Maintenance(target(row, "article_id"), row.getString("owner_id"), row.getString("applicability"),
                row.getObject("verified_revision", Long.class), instant(row, "verified_at"), instant(row, "due_at"), row.getLong("version"));
    }

    public void notifyOnce(Notice value) {
        try {
            jdbc.update("""
                            insert into arte_article_inbox (id,tenant_id,workspace_id,recipient,article_id,kind,reference_id,created_at)
                            values (?,?,?,?,?,?,?,?)
                            """, value.id(), value.scope().tenantId(), value.scope().workspaceId(), value.recipient(), value.articleId(), value.kind().name(),
                    value.referenceId(), time(value.createdAt()));
        } catch (DuplicateKeyException replay) {
            // 事实键已交付。
        }
    }

    public List<Notice> inbox(Scope scope, String subject) {
        return jdbc.query("select * from arte_article_inbox where tenant_id=? and workspace_id=? and recipient=? order by created_at desc,id limit 100",
                (row, index) -> new Notice(row.getString("id"), scope, subject, row.getString("article_id"), NoticeKind.valueOf(row.getString("kind")),
                        row.getString("reference_id"), instant(row, "created_at"), instant(row, "read_at")), scope.tenantId(), scope.workspaceId(), subject);
    }

    public void readNotice(Scope scope, String subject, String id, Instant now) {
        jdbc.update("""
                update arte_article_inbox set read_at=? where tenant_id=? and workspace_id=? and recipient=? and id=? and read_at is null
                """, time(now), scope.tenantId(), scope.workspaceId(), subject, id);
    }

    /**
     * 附带并发版本的治理记录。
     *
     * @param version 当前记录的版本
     * @param value   当前版本对应的业务数据
     */
    public record Versioned<T>(long version, T value) {
    }

    public <T> Optional<Versioned<T>> profile(Scope scope, String subject, Class<T> type, boolean lock) {
        return jdbc.query("select version,profile_json from arte_article_writing_profile where id=?" + locking(lock),
                        (row, index) -> new Versioned<>(row.getLong("version"), readProfile(row.getString("profile_json"), type)),
                        profileId(scope, subject))
                .stream().findFirst();
    }

    public boolean saveProfile(Scope scope, String subject, long expected, Object profile) {
        String id = profileId(scope, subject);
        String payload = JSON.writeValueAsString(profile);
        if (expected > 0) {
            return jdbc.update("update arte_article_writing_profile set version=version+1,profile_json=? where id=? and version=?",
                    payload, id, expected) == 1;
        }
        try {
            jdbc.update("insert into arte_article_writing_profile (id,tenant_id,workspace_id,version,profile_json) values (?,?,?,1,?)",
                    id, scope.tenantId(), scope.workspaceId(), payload);
            return true;
        } catch (DuplicateKeyException concurrent) {
            return false;
        }
    }

    public static <T> T readProfile(String stored, Class<T> type) {
        JsonNode value = JSON.readTree(stored);
        return value.isString() ? JSON.readValue(value.asString(), type) : JSON.treeToValue(value, type);
    }

    public static String profileId(Scope scope, String subject) {
        return ContentDigests.key(scope.tenantId(), scope.workspaceId(), subject == null ? "terms" : "personal", subject == null ? "" : subject);
    }

    private static Target target(ResultSet row, String articleColumn) throws SQLException {
        return new Target(new Scope(row.getString("tenant_id"), row.getString("workspace_id")), row.getString(articleColumn));
    }

    private static String locking(boolean lock) {
        return lock ? " for update" : "";
    }

    private static Instant instant(ResultSet row, String name) throws SQLException {
        Timestamp value = row.getTimestamp(name);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp time(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }
}
