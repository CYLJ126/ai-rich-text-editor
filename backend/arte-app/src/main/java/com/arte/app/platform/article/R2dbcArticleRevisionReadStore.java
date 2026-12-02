package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleDocumentCodec.MetadataSnapshot;
import com.arte.article.application.ArticleReadData;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Revision;
import com.arte.article.contract.ArticleWriting.Detail;
import com.arte.article.contract.ArticleWriting.RevisionSummary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

import static com.arte.core.constant.platform.PlatformActions.ARTICLE_COMMENT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_DELETE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EXPORT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_SHARE;
import static com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE;

/**
 * 在现有文章授权事务中读取当前正文、固定修订、历史列表与检查点。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 09:48 ✾
 */
final class R2dbcArticleRevisionReadStore {
    private final DatabaseClient database;

    R2dbcArticleRevisionReadStore(DatabaseClient database) {
        this.database = database;
    }

    /**
     * 查询调用方已校验正文读取权限的文章修订。
     *
     * @param target 实际文章及其工作空间范围
     * @param revisionNo 请求的固定修订号
     * @return 修订、元数据和正文，记录不存在时为空
     */
    Mono<Revision> findRevision(Target target, long revisionNo) {
        Scope scope = target.scope();
        return database.sql("""
                        SELECT revision_no, metadata_snapshot, origin_kind, created_by, created_at, document_schema, canonical_json
                        FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                            AND revision_no = :revision
                        """)
                .bind("tenant", scope.tenantId())
                .bind("space", scope.workspaceId())
                .bind("article", target.articleId())
                .bind("revision", revisionNo)
                .map((row, metadata) -> {
                    MetadataSnapshot saved = ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class));
                    DocumentInput document = new DocumentInput(row.get("document_schema", String.class),
                            row.get("canonical_json", String.class));
                    return new Revision(revisionSummary(row, saved.title(), List.of()), saved.metadata(), document);
                }).one();
    }

    Mono<DocumentInput> findDocument(Target target, long revisionNo) {
        return scoped(target, """
                        SELECT document_schema, canonical_json FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                        """).bind("revision", revisionNo).map((row, metadata) ->
                        new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class)))
                    .one();
    }

    Mono<Detail> findCurrent(Target target, Set<Action> actions) {
        return scoped(target, """
                        SELECT d.title, d.author_display, d.updated_by, d.version, d.current_revision,
                            d.updated_at AS article_updated, d.created_at AS article_created, r.revision_no,
                            r.origin_kind, r.created_by, r.created_at, r.metadata_snapshot, r.document_schema, r.canonical_json,
                            r.content_digest, r.plain_text
                        FROM arte_article_document d JOIN arte_article_revision r ON r.tenant_id = d.tenant_id
                            AND r.workspace_id = d.workspace_id AND r.article_id = d.id AND r.revision_no = d.current_revision
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article FOR SHARE
                        """).map((row, metadata) -> detailRow(target, row, actions)).one();
    }

    private static Detail detailRow(Target target, Row row, Set<Action> actions) {
        MetadataSnapshot saved = ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class));
        Revision revision = new Revision(revisionSummary(row, saved.title(), List.of()), saved.metadata(),
                new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class)));
        ArticleReadData.RevisionData data = new ArticleReadData.RevisionData(revision, row.get("content_digest", String.class), row.get("plain_text", String.class));
        Summary article = new Summary(target.scope(), target.articleId(), row.get("title", String.class), row.get("author_display", String.class),
                row.get("updated_by", String.class), row.get("version", Long.class), row.get("current_revision", Long.class),
                row.get("article_updated", Instant.class), null).withMetadata(saved.metadata());
        boolean editable = actions.contains(ARTICLE_EDIT), commentable = actions.contains(ARTICLE_COMMENT);
        boolean share = actions.contains(ARTICLE_SHARE), manage = actions.contains(RESOURCE_ACCESS_MANAGE);
        boolean fullControl = editable && commentable && share && manage && actions.contains(ARTICLE_DELETE);
        return new Detail(article, saved.metadata(), revision.document(), data.characterCount(), editable, commentable, share || manage,
                actions.contains(ARTICLE_EXPORT), row.get("article_created", Instant.class), fullControl, null, null);
    }

    Mono<List<RevisionSummary>> history(Target target, Long before) {
        return scoped(target, """
                        SELECT revision_no, metadata_snapshot, origin_kind, created_by, created_at FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no < :before
                        ORDER BY revision_no DESC LIMIT 50
                        """).bind("before", before == null ? Long.MAX_VALUE : before).map((row, metadata) ->
                        revisionSummary(row, ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class)).title(), List.of()))
                .all().collectList();
    }

    Mono<Map<Long, Collection<String>>> checkpoints(Target target, long from, long until) {
        return scoped(target, """
                        SELECT revision_no, name FROM arte_article_revision_checkpoint
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no BETWEEN :from AND :until
                        ORDER BY created_at, id
                        """).bind("from", from).bind("until", until)
                .map((row, metadata) -> Map.entry(row.get("revision_no", Long.class), row.get("name", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue);
    }

    Mono<List<Summary>> withRevisionMetadata(List<Summary> selected) {
        if (selected.isEmpty()) {
            return Mono.just(List.of());
        }
        return database.sql("""
                        SELECT article_id, metadata_snapshot FROM arte_article_revision
                        WHERE (tenant_id, workspace_id, article_id, revision_no) IN (:revisions)
                        """).bind("revisions", selected.stream().map(item -> new Object[]{item.scope().tenantId(),
                        item.scope().workspaceId(), item.articleId(), item.revisionNo()}).toList())
                .map((row, metadata) -> Map.entry(row.get("article_id", String.class),
                        ArticleDocumentCodec.readRevisionMetadata(row.get("metadata_snapshot", String.class))))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .map(metadata -> selected.stream().map(item -> {
                    MetadataSnapshot revision = metadata.get(item.articleId());
                    return revision == null || revision.metadata() == null ? item : item.withMetadata(revision.metadata());
                }).toList());
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    /**
     * 映射固定修订、正文详情和历史列表共用的摘要列。
     */
    static RevisionSummary revisionSummary(Row row, String title, List<String> checkpoints) {
        return new RevisionSummary(row.get("revision_no", Long.class), title, row.get("origin_kind", String.class),
                row.get("created_by", String.class), row.get("created_at", Instant.class), checkpoints);
    }
}
