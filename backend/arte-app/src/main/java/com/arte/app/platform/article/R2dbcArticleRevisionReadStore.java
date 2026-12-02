package com.arte.app.platform.article;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleDocumentCodec.MetadataSnapshot;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleWriting.Revision;
import com.arte.article.contract.ArticleWriting.RevisionSummary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * 在现有文章授权事务中读取指定的正式修订及其固定正文。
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

    /**
     * 映射固定修订、正文详情和历史列表共用的摘要列。
     */
    static RevisionSummary revisionSummary(Row row, String title, List<String> checkpoints) {
        return new RevisionSummary(row.get("revision_no", Long.class), title, row.get("origin_kind", String.class),
                row.get("created_by", String.class), row.get("created_at", Instant.class), checkpoints);
    }
}
