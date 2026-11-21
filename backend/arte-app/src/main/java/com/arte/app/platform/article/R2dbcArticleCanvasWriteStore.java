package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleCanvasStore.Version;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.DRAFT_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.infrastructure.ArticleCanvasStore.RENDERER_VERSION;

/**
 * 在文章事务内读取画布、锁定草稿、写入版本并绑定分支。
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
        return draft(target, subject, branch, id, missing, true);
    }

    Mono<CanvasDraft> readDraft(Target target, String subject, ArticleCanvas.Branch branch, String id) {
        return draft(target, subject, branch, id, NOT_FOUND, false);
    }

    private Mono<CanvasDraft> draft(Target target, String subject, ArticleCanvas.Branch branch, String id,
                                    ArticleErrorCode missing, boolean lock) {
        return scoped(target, """
                        SELECT draft_version, base_revision, editor_instance, target_node, target_path_digest, canvas_type,
                               title, source_data, source_digest, cover_page, pages, updated_at FROM arte_article_canvas_draft
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                          AND branch_id = :branch
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id).bind("subject", subject).bind("branch", branch.key())
                .map((row, metadata) -> new CanvasDraft(row.get("draft_version", Long.class), row.get("base_revision", Long.class),
                        row.get("editor_instance", String.class), json.read(row.get("target_node", String.class), ArticleCanvas.Position.class),
                        row.get("target_path_digest", String.class), new ArticleCanvas.Source(row.get("canvas_type", String.class),
                        row.get("title", String.class), row.get("source_data", String.class), row.get("source_digest", String.class), row.get("cover_page", Integer.class)),
                        List.of(json.read(row.get("pages", String.class), String[].class)), row.get("updated_at", Instant.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(missing)));
    }

    Mono<List<ArticleCanvas.DraftSummary>> drafts(Target target, String subject, ArticleCanvas.Branch branch) {
        return scoped(target, """
                        SELECT id, target_node, base_revision, draft_version, source_digest, updated_at, canvas_type, title
                        FROM arte_article_canvas_draft WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND branch_id = :branch AND subject_id = :subject ORDER BY updated_at DESC, id DESC LIMIT 50
                        """).bind("subject", subject).bind("branch", branch.key()).map((row, metadata) -> draftSummary(row)).all().collectList();
    }

    Mono<Void> replaceDraft(Target target, String subject, String id, long expected, ArticleCanvas.Source source, List<String> pages, Instant now) {
        return scoped(target, """
                UPDATE arte_article_canvas_draft SET title = :title, source_data = :source, source_digest = :digest, pages = :pages,
                    cover_page = :cover, draft_version = draft_version + 1, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND subject_id = :subject
                  AND id = :id AND draft_version = :expected
                """).bind("id", id).bind("subject", subject).bind("expected", expected).bind("title", source.title())
                .bind("source", source.source()).bind("digest", source.sourceDigest()).bind("pages", json.write(pages))
                .bind("cover", source.coverPage()).bind("now", now).fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(DRAFT_CONFLICT))).then();
    }

    private ArticleCanvas.DraftSummary draftSummary(Row row) {
        return new ArticleCanvas.DraftSummary(new ArticleCanvas.DraftReceipt(row.get("id", String.class),
                row.get("draft_version", Long.class), row.get("source_digest", String.class), row.get("updated_at", Instant.class)),
                json.read(row.get("target_node", String.class), ArticleCanvas.Position.class), row.get("base_revision", Long.class),
                row.get("canvas_type", String.class), row.get("title", String.class));
    }

    Mono<Version> version(Target target, String id) {
        return version(target, id, true);
    }

    Mono<Version> version(Target target, String id, boolean includeSource) {
        return scoped(target, """
                        SELECT v.version_no, v.canvas_id, v.title, %s AS source_data, v.source_digest, v.pages, v.cover_page, c.canvas_type
                        FROM arte_article_canvas_version v JOIN arte_article_canvas c ON c.id = v.canvas_id
                        WHERE c.tenant_id = :tenant AND c.workspace_id = :space AND c.article_id = :article AND v.id = :id
                        """.formatted(includeSource ? "v.source_data" : "NULL")).bind("id", id).map((row, metadata) -> new Version(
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

    Mono<ArticleCanvas.Preview> preview(String version, int page, String size) {
        return previewKey("""
                        SELECT state, png FROM arte_article_canvas_preview WHERE canvas_version_id = :version
                          AND page_no = :page AND size_kind = :size AND renderer_version = :renderer
                        """, version, page, size)
                .map((row, metadata) -> new ArticleCanvas.Preview(row.get("state", String.class), row.get("png", byte[].class))).one();
    }

    Mono<Void> savePreview(String version, int page, String size, byte[] png, Instant time) {
        return database.sql("SELECT id FROM arte_article_canvas_version WHERE id = :id FOR UPDATE").bind("id", version)
                .mapValue(String.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .then(previewKey("""
                        SELECT state FROM arte_article_canvas_preview WHERE canvas_version_id = :version
                          AND page_no = :page AND size_kind = :size AND renderer_version = :renderer FOR UPDATE
                        """, version, page, size).mapValue(String.class).one().singleOptional())
                .flatMap(current -> {
                    if (current.filter("READY"::equals).isPresent()) return Mono.empty();
                    String sql = current.isPresent() ? """
                            UPDATE arte_article_canvas_preview SET png = :png, state = :state, updated_at = :now
                            WHERE canvas_version_id = :version AND page_no = :page AND size_kind = :size AND renderer_version = :renderer
                            """ : """
                            INSERT INTO arte_article_canvas_preview (canvas_version_id, page_no, size_kind, renderer_version, png, state, updated_at)
                            VALUES (:version, :page, :size, :renderer, :png, :state, :now)
                            """;
                    boolean ready = png.length != 0;
                    var statement = previewKey(sql, version, page, size).bind("state", ready ? "READY" : "FAILED").bind("now", time);
                    return (ready ? statement.bind("png", png) : statement.bindNull("png", byte[].class)).then();
                });
    }

    private DatabaseClient.GenericExecuteSpec previewKey(String sql, String version, int page, String size) {
        return database.sql(sql).bind("version", version).bind("page", page).bind("size", size).bind("renderer", RENDERER_VERSION);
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
                       ArticleCanvas.Source source, List<String> pages, Instant updatedAt) {
        ArticleCanvas.DraftSummary summary(String id) {
            return new ArticleCanvas.DraftSummary(new ArticleCanvas.DraftReceipt(id, version, source.sourceDigest(), updatedAt),
                    position, baseRevision, source.canvasType(), source.title());
        }
    }
}
