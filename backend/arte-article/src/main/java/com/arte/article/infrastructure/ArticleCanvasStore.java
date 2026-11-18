package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleCanvas.*;
import com.arte.article.contract.ArticleWriting.Target;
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
 * 文章画布存储
 * <p>
 * 与文章修订使用同一事务的数据访问。正式画布源文件不可变。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 09:42 ✾
 */
public final class ArticleCanvasStore {

    private static final String SCOPE = "tenant_id=? AND workspace_id=? AND article_id=?";
    private static final String DRAFTS = " FROM arte_article_canvas_draft WHERE " + SCOPE;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;

    public ArticleCanvasStore(ArticlePersistenceContext context) {
        jdbc = new JdbcTemplate(context.dataSource());
    }

    public void verifySchema() {
        for (String table : List.of("canvas", "canvas_version", "canvas_draft", "canvas_link", "canvas_preview")) {
            jdbc.queryForList("SELECT 1 FROM arte_article_" + table + " WHERE 1=0");
        }
    }

    public record Draft(DraftSummary summary, String instance, String targetPathDigest, Source source,
                        List<String> pages) {
    }

    public record Version(VersionView view, long number, String source) {
    }

    public record Preview(String state, byte[] png) {
    }

    public List<DraftSummary> drafts(Target target, String branch, String subject) {
        return jdbc.query("SELECT id,target_node,base_revision,draft_version,source_digest,updated_at,canvas_type,title"
                        + DRAFTS + " AND branch_id=? AND subject_id=? ORDER BY updated_at DESC,id DESC LIMIT 50",
                (rs, unused) -> summary(rs), target.scope().tenantId(), target.scope().workspaceId(), target.articleId(),
                branch, subject);
    }

    public Optional<Draft> draft(Target target, String branch, String subject, String id, boolean lock) {
        return jdbc.query("SELECT *" + DRAFTS + " AND branch_id=? AND subject_id=? AND id=?" + (lock ? " FOR UPDATE" : ""),
                        (rs, unused) -> new Draft(summary(rs), rs.getString("editor_instance"), rs.getString("target_path_digest"),
                                source(rs), pages(rs)),
                        target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), branch, subject, id)
                .stream().findFirst();
    }

    public void insertDraft(Target target, SaveDraft input, String subject, String id, String targetPathDigest,
                            List<String> pages, Instant now) {
        Source source = input.data();
        jdbc.update("""
                        INSERT INTO arte_article_canvas_draft
                        (id,tenant_id,workspace_id,article_id,subject_id,branch_id,editor_instance,target_node,target_path_digest,base_revision,
                         draft_version,canvas_type,title,source_data,source_digest,pages,cover_page,updated_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,1,?,?,?,?,?,?,?)
                        """, id, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), subject,
                input.branch().key(), input.editorInstance(), JSON.writeValueAsString(input.targetNode()), targetPathDigest,
                input.branch().revisionNo(),
                source.canvasType(), source.title(), source.source(), source.sourceDigest(), JSON.writeValueAsString(pages),
                source.coverPage(), Timestamp.from(now));
    }

    public boolean updateDraft(String id, long version, Source value, List<String> pages, Instant now) {
        return jdbc.update("""
                        UPDATE arte_article_canvas_draft SET title=?, source_data=?, source_digest=?, pages=?, cover_page=?,
                            draft_version=draft_version+1, updated_at=? WHERE id=? AND draft_version=?
                        """, value.title(), value.source(), value.sourceDigest(), JSON.writeValueAsString(pages),
                value.coverPage(), Timestamp.from(now), id, version) == 1;
    }

    public void deleteDraft(String id) {
        jdbc.update("DELETE FROM arte_article_canvas_draft WHERE id=?", id);
    }

    private static DraftSummary summary(ResultSet row) throws SQLException {
        return new DraftSummary(new DraftReceipt(row.getString("id"), row.getLong("draft_version"),
                row.getString("source_digest"), row.getTimestamp("updated_at").toInstant()),
                JSON.readValue(row.getString("target_node"), Position.class), row.getLong("base_revision"),
                row.getString("canvas_type"), row.getString("title"));
    }

    private static Source source(ResultSet row) throws SQLException {
        return new Source(row.getString("canvas_type"), row.getString("title"), row.getString("source_data"),
                row.getString("source_digest"), row.getInt("cover_page"));
    }

    private static List<String> pages(ResultSet row) throws SQLException {
        return JSON.readValue(row.getString("pages"), new tools.jackson.core.type.TypeReference<List<String>>() {
        });
    }

    public void createCanvas(Target target, String id, String type, String author, Instant now) {
        jdbc.update("""
                INSERT INTO arte_article_canvas(id,tenant_id,workspace_id,article_id,canvas_type,created_by,created_at)
                VALUES(?,?,?,?,?,?,?)
                """, id, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), type, author, Timestamp.from(now));
    }

    public long latestNumber(String canvasId) {
        jdbc.queryForObject("SELECT id FROM arte_article_canvas WHERE id=? FOR UPDATE", String.class, canvasId);
        return jdbc.queryForObject("SELECT COALESCE(MAX(version_no),0) FROM arte_article_canvas_version WHERE canvas_id=?",
                Long.class, canvasId);
    }

    public void createVersion(String canvasId, String id, long number, String parent, Source source,
                              List<String> pages, Instant now) {
        jdbc.update("""
                        INSERT INTO arte_article_canvas_version
                        (id,canvas_id,version_no,parent_version_id,title,source_data,source_digest,pages,cover_page,created_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?)
                        """, id, canvasId, number, parent, source.title(), source.source(), source.sourceDigest(),
                JSON.writeValueAsString(pages), source.coverPage(), Timestamp.from(now));
    }

    public Optional<Version> version(Target target, String id, boolean bytes) {
        return jdbc.query("""
                        SELECT v.canvas_id,v.version_no,v.title,v.source_digest,v.pages,v.cover_page,c.canvas_type,%s AS source_data
                        FROM arte_article_canvas_version v JOIN arte_article_canvas c ON c.id=v.canvas_id
                        WHERE c.tenant_id=? AND c.workspace_id=? AND c.article_id=? AND v.id=?
                        """.formatted(bytes ? "v.source_data" : "NULL"), (RowMapper<Version>) (rs, unused) -> new Version(new VersionView(rs.getString("canvas_id"), id,
                        rs.getString("canvas_type"), rs.getString("title"), rs.getString("source_digest"), pages(rs),
                        rs.getInt("cover_page")), rs.getLong("version_no"), rs.getString("source_data")),
                target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), id).stream().findFirst();
    }

    public boolean linked(Target target, String branch, long revision, String node, String version) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM arte_article_canvas_link WHERE "
                        + SCOPE + " AND branch_id=? AND branch_revision=? AND node_id=? AND canvas_version_id=?)",
                Boolean.class, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), branch,
                revision, node, version));
    }

    public void link(Target target, String branch, long revision, String node, String version) {
        jdbc.update("""
                INSERT INTO arte_article_canvas_link
                (tenant_id,workspace_id,article_id,branch_id,branch_revision,node_id,canvas_version_id)
                VALUES(?,?,?,?,?,?,?)
                """, target.scope().tenantId(), target.scope().workspaceId(), target.articleId(), branch, revision, node, version);
    }

    public static final int RENDERER_VERSION = 1;

    public void lockPreviewVersion(String version) {
        jdbc.queryForObject("SELECT id FROM arte_article_canvas_version WHERE id=? FOR UPDATE", String.class, version);
    }

    public Optional<Preview> preview(String version, int page, String size) {
        return preview(version, page, size, false);
    }

    public Optional<Preview> preview(String version, int page, String size, boolean lock) {
        return jdbc.query("""
                        SELECT state,png FROM arte_article_canvas_preview
                        WHERE canvas_version_id=? AND page_no=? AND size_kind=? AND renderer_version=?
                        """ + (lock ? " FOR UPDATE" : ""), (rs, unused) -> new Preview(rs.getString("state"), rs.getBytes("png")),
                version, page, size, RENDERER_VERSION).stream().findFirst();
    }

    public void savePreview(String version, int page, String size, String state, byte[] bytes, Instant now) {
        int changed = jdbc.update("""
                UPDATE arte_article_canvas_preview SET png=?, state=?, updated_at=?
                WHERE canvas_version_id=? AND page_no=? AND size_kind=? AND renderer_version=?
                """, bytes, state, Timestamp.from(now), version, page, size, RENDERER_VERSION);
        if (changed == 0) {
            jdbc.update("""
                    INSERT INTO arte_article_canvas_preview(canvas_version_id,page_no,size_kind,renderer_version,png,state,updated_at)
                    VALUES(?,?,?,?,?,?,?)
                    """, version, page, size, RENDERER_VERSION, bytes, state, Timestamp.from(now));
        }
    }
}
