package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasStore.Version;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 在文章写事务内锁定画布草稿、写入画布版本并绑定分支。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 20:59 ✾
 */
final class R2dbcArticleCanvasWriteStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcArticleCanvasWriteStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<CanvasDraft> draft(Target target, String subject, ArticleCanvas.Branch branch, String id, ArticleErrorCode missing) {
        return scoped(target, """
                        SELECT draft_version, base_revision, editor_instance, target_node, target_path_digest, canvas_type,
                               title, source_data, source_digest, cover_page, pages FROM arte_article_canvas_draft
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                          AND branch_id = :branch FOR UPDATE
                        """).bind("id", id).bind("subject", subject).bind("branch", branch.key())
                .map((row, metadata) -> new CanvasDraft(row.get("draft_version", Long.class), row.get("base_revision", Long.class),
                        row.get("editor_instance", String.class), json.read(row.get("target_node", String.class), ArticleCanvas.Position.class),
                        row.get("target_path_digest", String.class), new ArticleCanvas.Source(row.get("canvas_type", String.class),
                        row.get("title", String.class), row.get("source_data", String.class), row.get("source_digest", String.class), row.get("cover_page", Integer.class)),
                        List.of(json.read(row.get("pages", String.class), String[].class))))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(missing)));
    }

    Mono<Version> version(Target target, String id) {
        return scoped(target, """
                        SELECT v.version_no, v.canvas_id, v.title, v.source_data, v.source_digest, v.pages, v.cover_page, c.canvas_type
                        FROM arte_article_canvas_version v JOIN arte_article_canvas c ON c.id = v.canvas_id
                        WHERE c.tenant_id = :tenant AND c.workspace_id = :space AND c.article_id = :article AND v.id = :id
                        """).bind("id", id).map((row, metadata) -> new Version(
                        new ArticleCanvas.VersionView(row.get("canvas_id", String.class), id, row.get("canvas_type", String.class),
                                row.get("title", String.class), row.get("source_digest", String.class),
                                List.of(json.read(row.get("pages", String.class), String[].class)), row.get("cover_page", Integer.class)),
                        row.get("version_no", Long.class), row.get("source_data", String.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<Boolean> linked(Target target, ArticleCanvas.Branch branch, String node, String canvasVersion) {
        return scoped(target, """
                        SELECT canvas_version_id FROM arte_article_canvas_link
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND branch_id = :branch AND branch_revision = :revision AND node_id = :node AND canvas_version_id = :version
                        """).bind("branch", branch.key()).bind("revision", branch.revisionNo()).bind("node", node)
                .bind("version", canvasVersion).mapValue(String.class).one().hasElement();
    }

    Mono<Long> nextVersion(Target target, String canvasId) {
        return scoped(target, """
                        SELECT id FROM arte_article_canvas
                        WHERE id = :id AND tenant_id = :tenant AND workspace_id = :space AND article_id = :article FOR UPDATE
                        """).bind("id", canvasId).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(CANVAS_CONFLICT)))
                .then(database.sql("SELECT COALESCE(MAX(version_no), 0) FROM arte_article_canvas_version WHERE canvas_id = :id")
                        .bind("id", canvasId).mapValue(Long.class).one())
                .map(Math::incrementExact);
    }

    Mono<Void> insertCanvas(Target target, String id, String type, String actor, Instant time) {
        return written(scoped(target, """
                        INSERT INTO arte_article_canvas (id, tenant_id, workspace_id, article_id, canvas_type, created_by, created_at)
                        VALUES (:id, :tenant, :space, :article, :type, :actor, :now)
                        """).bind("id", id).bind("type", type).bind("actor", actor).bind("now", time));
    }

    Mono<Void> insertVersion(String id, String canvasId, long number, String parent, ArticleCanvas.Source source, List<String> pages, Instant time) {
        var insert = database.sql("""
                        INSERT INTO arte_article_canvas_version (id, canvas_id, version_no, parent_version_id, title,
                            source_data, source_digest, pages, cover_page, created_at)
                        VALUES (:id, :canvas, :number, :parent, :title, :source, :digest, :pages, :cover, :now)
                        """).bind("id", id).bind("canvas", canvasId).bind("number", number).bind("title", source.title())
                .bind("source", source.source()).bind("digest", source.sourceDigest()).bind("pages", json.write(pages))
                .bind("cover", source.coverPage()).bind("now", time);
        return written(parent == null ? insert.bindNull("parent", String.class) : insert.bind("parent", parent));
    }

    Mono<Void> link(Target target, ArticleCanvas.Branch branch, long version, String node, String canvasVersion) {
        return written(scoped(target, """
                        INSERT INTO arte_article_canvas_link (tenant_id, workspace_id, article_id, branch_id, branch_revision, node_id, canvas_version_id)
                        VALUES (:tenant, :space, :article, :branch, :revision, :node, :version)
                        """).bind("branch", branch.key()).bind("revision", version).bind("node", node).bind("version", canvasVersion));
    }

    Mono<Void> deleteDraft(Target target, String draftId, String actor, long version, boolean attachments) {
        var delete = written(scoped(target, """
                        DELETE FROM arte_article_canvas_draft WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND id = :id AND subject_id = :actor AND draft_version = :version
                        """).bind("id", draftId).bind("actor", actor).bind("version", version));
        if (!attachments) return delete;
        return delete.then(scoped(target, """
                        DELETE FROM arte_article_attachment_link WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article AND reference_kind = 'CANVAS_DRAFT' AND reference_id = :id
                        """).bind("id", draftId).then());
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("article", target.articleId());
    }

    private static Mono<Void> written(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(CANVAS_CONFLICT))).then();
    }

    /**
     * 工作区和文章门控后锁定的画布草稿快照。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 20:59 ✾
     */
    record CanvasDraft(long version, long baseRevision, String editor, ArticleCanvas.Position position, String path,
                       ArticleCanvas.Source source, List<String> pages) {
    }
}
