package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleCollaboration.Anchor;
import com.arte.article.contract.ArticleCollaboration.Comment;
import com.arte.article.contract.ArticleCollaboration.ThreadView;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 保存批注线程、评论和文章生命周期记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleCollaborationStore {

    private static final String ARTICLE = "tenant_id=? AND workspace_id=? AND article_id=?";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RowMapper<Comment> COMMENT = (row, index) -> new Comment(row.getString("id"), row.getString("thread_id"),
            row.getString("author_id"), row.getString("body"), row.getString("state"), row.getLong("version"),
            time(row, "created_at"), time(row, "updated_at"));
    private final JdbcTemplate jdbc;
    private final ArticleSearchStore search;

    public ArticleCollaborationStore(ArticlePersistenceContext context) {
        this(context, null);
    }

    public ArticleCollaborationStore(ArticlePersistenceContext context, ArticleSearchStore search) {
        jdbc = new JdbcTemplate(context.dataSource());
        this.search = search;
    }

    public void verifySchema() {
        for (String table : List.of("comment_thread", "comment", "attachment", "attachment_link", "delivery_policy",
                "delivery", "delivery_item", "delivery_asset", "link_session", "delivery_candidate", "export", "public_copy_source")) {
            jdbc.queryForList("SELECT * FROM arte_article_" + table + " WHERE 1=0");
        }
        jdbc.queryForList("SELECT allow_copy FROM arte_article_delivery WHERE 1=0");
    }

    public Optional<ThreadView> thread(Target target, String id, boolean current) {
        return jdbc.query("SELECT * FROM arte_article_comment_thread WHERE " + ARTICLE + " AND id=?" + lock(current),
                (row, index) -> thread(target, row), target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), id).stream().findFirst();
    }

    public List<ThreadView> threads(Target target, int limit, long offset) {
        return jdbc.query("SELECT * FROM arte_article_comment_thread WHERE " + ARTICLE
                        + " AND state<>'DELETED' ORDER BY created_at,id LIMIT ? OFFSET ?", (row, index) -> thread(target, row),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), limit, offset);
    }

    public void insertThread(ThreadView thread) {
        Target target = thread.target();
        jdbc.update("""
                        INSERT INTO arte_article_comment_thread(id,tenant_id,workspace_id,article_id,anchor_json,creator,state,version,created_at)
                        VALUES(?,?,?,?,?,?,'OPEN',0,?)
                        """, thread.id(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                JSON.writeValueAsString(thread.anchor()), thread.creator(), timestamp(thread.createdAt()));
    }

    public boolean updateThread(ThreadView thread, long expected) {
        Target target = thread.target();
        return jdbc.update("UPDATE arte_article_comment_thread SET state=?,anchor_json=?,version=? WHERE " + ARTICLE
                        + " AND id=? AND version=?", thread.state(), JSON.writeValueAsString(thread.anchor()), thread.version(),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), thread.id(), expected) == 1;
    }

    public List<Comment> comments(Target target, String thread, int limit, long offset) {
        return jdbc.query("SELECT * FROM arte_article_comment WHERE " + ARTICLE
                        + " AND thread_id=? AND state='ACTIVE' ORDER BY created_at,id LIMIT ? OFFSET ?", COMMENT,
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), thread, limit, offset);
    }

    public Optional<Comment> comment(Target target, String thread, String id) {
        return jdbc.query("SELECT * FROM arte_article_comment WHERE " + ARTICLE + " AND thread_id=? AND id=? FOR UPDATE",
                        COMMENT, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), thread, id)
                .stream().findFirst();
    }

    public void insertComment(Target target, Comment comment) {
        jdbc.update("""
                        INSERT INTO arte_article_comment(id,tenant_id,workspace_id,article_id,thread_id,author_id,body,state,
                        version,created_at,updated_at) VALUES(?,?,?,?,?,?,?,'ACTIVE',0,?,?)
                        """, comment.id(), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                comment.threadId(), comment.author(), comment.body(), timestamp(comment.createdAt()), timestamp(comment.updatedAt()));
    }

    public boolean updateComment(Target target, Comment next, long expected) {
        return jdbc.update("UPDATE arte_article_comment SET body=?,state=?,version=?,updated_at=? WHERE " + ARTICLE
                        + " AND thread_id=? AND id=? AND state='ACTIVE' AND version=?", next.body(), next.state(),
                next.version(), timestamp(next.updatedAt()), target.scope().tenantId(), target.scope().workspaceId(),
                target.articleId(), next.threadId(), next.id(), expected) == 1;
    }

    public boolean lifecycle(Target target, String current, String next, long version, String actor, Instant now) {
        boolean changed = jdbc.update("""
                        UPDATE arte_article_document SET state=?,deleted_at=?,version=version+1,updated_by=?,updated_at=?
                        WHERE tenant_id=? AND workspace_id=? AND id=? AND state=? AND version=?
                        """, next, next.equals("TRASHED") ? timestamp(now) : null, actor, timestamp(now), target.scope().tenantId(),
                target.scope().workspaceId(), target.articleId(), current, version) == 1;
        if (changed && search != null) {
            search.dirty(Kind.PRIVATE, target.scope(), target.articleId(), version + 1, now);
            search.notice(target, "LIFECYCLE", now);
        }
        return changed;
    }

    public void notice(Target target, Instant now) {
        if (search != null) {
            search.notice(target, "COMMENT", now);
        }
    }

    public List<ArticleJdbcStore.Head> trashed(Scope scope, String after, int limit, ArticleJdbcStore articles) {
        List<String> ids = jdbc.queryForList("""
                SELECT id FROM arte_article_document WHERE tenant_id=? AND workspace_id=? AND state='TRASHED'
                  AND id>? ORDER BY id LIMIT ?
                """, String.class, scope.tenantId(), scope.workspaceId(), after, limit);
        return ids.stream().map(id -> articles.head(scope.tenantId(), id, false).orElseThrow()).toList();
    }

    private static ThreadView thread(Target target, ResultSet row) throws SQLException {
        return new ThreadView(row.getString("id"), target, JSON.readValue(row.getString("anchor_json"), Anchor.class),
                row.getString("creator"), row.getString("state"), false, row.getLong("version"), time(row, "created_at"));
    }

    static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    static Instant time(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    static String lock(boolean current) {
        return current ? " FOR UPDATE" : "";
    }
}
