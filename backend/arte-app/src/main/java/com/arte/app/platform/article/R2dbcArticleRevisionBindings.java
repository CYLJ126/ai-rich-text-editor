package com.arte.app.platform.article;

import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.application.ArticleAttachmentService.LocatedReference;
import com.arte.article.application.ArticleCanvasDocument;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Principal;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.arte.article.contract.ArticleErrorCode.CANVAS_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;

/**
 * 在正式修订事务内验证附件和画布来源并固定其版本引用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:53 ✾
 */
final class R2dbcArticleRevisionBindings {
    private static final int BATCH_SIZE = 256;
    private final DatabaseClient database;
    private final R2dbcArticleWriteAccess access;
    private final boolean attachmentsEnabled;

    R2dbcArticleRevisionBindings(DatabaseClient database, R2dbcArticleWriteAccess access, boolean attachmentsEnabled) {
        this.database = database;
        this.access = access;
        this.attachmentsEnabled = attachmentsEnabled;
    }

    Mono<Void> bind(Principal principal, WorkspaceSnapshot snapshot, Target target, Document content,
                    Metadata metadata, long revision, long inheritedRevision, DraftReceipt sourceDraft) {
        return bindContent(principal, snapshot, target, content, null, revision, inheritedRevision,
                        sourceDraft == null ? null : sourceDraft.draftId(), sourceDraft == null ? null : sourceDraft.draftRevision())
                .then(Mono.defer(() -> bindCover(principal, snapshot, target, metadata.coverAttachmentId(), revision, target, inheritedRevision)));
    }

    Mono<Void> bindCopy(Principal principal, WorkspaceSnapshot snapshot, Target target, Document content, Metadata metadata,
                        Target source, long sourceRevision) {
        return bindAttachments(principal, snapshot, target, content, null, 1, 0, null, null)
                .then(Mono.defer(() -> bindCover(principal, snapshot, target, metadata.coverAttachmentId(), 1, source, sourceRevision)));
    }

    Mono<Void> bindDraft(Principal principal, WorkspaceSnapshot snapshot, Target target, Document content,
                         String draft, long version, long inheritedRevision, Long previousDraftVersion) {
        return bindContent(principal, snapshot, target, content, draft, version, inheritedRevision, draft, previousDraftVersion);
    }

    private Mono<Void> bindContent(Principal principal, WorkspaceSnapshot snapshot, Target target, Document content,
                                   String draft, long version, long inheritedRevision, String inheritedDraft, Long previousDraftVersion) {
        return bindAttachments(principal, snapshot, target, content, draft, version, inheritedRevision, inheritedDraft, previousDraftVersion)
                .thenMany(Flux.defer(() -> Flux.fromIterable(ArticleCanvasDocument.bindings(content)))
                        .concatMap(ref -> bindCanvas(target, ref, draft == null ? "" : draft, version,
                                inheritedRevision, inheritedDraft, previousDraftVersion))).then();
    }

    private Mono<Void> bindAttachments(Principal principal, WorkspaceSnapshot snapshot, Target target, Document content,
                                       String draft, long version, long inheritedRevision, String inheritedDraft, Long previousDraftVersion) {
        if (!attachmentsEnabled) return Mono.empty();
        return Mono.defer(() -> {
            var references = ArticleAttachmentService.locatedReferences(content.json()).stream()
                    .sorted(Comparator.comparing(item -> item.reference().attachmentId())).toList();
            if (references.isEmpty()) return Mono.empty();
            // 只对元数据和授权去重，同一个附件可能在正文中出现多次。
            var ids = references.stream().map(item -> item.reference().attachmentId()).distinct().toList();
            return lockedAttachments(target, ids).flatMap(attachments ->
                    inheritedIds(target, inheritedRevision, inheritedDraft, previousDraftVersion, ids)
                            .flatMap(inherited -> validateReferences(principal, snapshot, target, references, attachments, inherited))
                            .thenMany(Flux.fromIterable(references)
                                    .map(item -> new Link(item.reference().attachmentId(), item.reference().nodeId()))
                                    .buffer(BATCH_SIZE)
                                    .concatMap(batch -> insertLinks(target, draft == null ? "REVISION" : "DRAFT",
                                            draft == null ? target.articleId() : draft, version, batch)))
                            .then());
        });
    }

    private Mono<Void> validateReferences(Principal principal, WorkspaceSnapshot snapshot, Target target,
                                          List<LocatedReference> references, Map<String, Attachment> attachments, Set<String> inherited) {
        var checked = new HashSet<>(inherited);
        return Flux.fromIterable(references).concatMap(item -> {
            var id = item.reference().attachmentId();
            var stored = attachments.get(id);
            if (stored == null) return Mono.error(new ArticleFailure(NOT_FOUND));
            if (!"READY".equals(stored.descriptor().domainState())) {
                return Mono.error(ArticleFailure.invalidDocument(item.path(), "此处引用的附件不可用，请重新上传或插入附件。"));
            }
            if (!ArticleAttachmentService.compatible(item.reference().nodeType(), stored.mediaType())) {
                return Mono.error(ArticleFailure.invalidDocument(item.path(), "此处引用的附件类型与内容块不匹配，请重新插入附件。"));
            }
            return checked.add(id) ? access.requireAttachment(principal, target, snapshot, stored.descriptor()) : Mono.empty();
        }).then();
    }

    private Mono<Void> bindCover(Principal principal, WorkspaceSnapshot snapshot, Target target, String id, long revision,
                                 Target inheritedTarget, long inheritedRevision) {
        if (id == null) return Mono.empty();
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        return lockedAttachments(target, List.of(id)).flatMap(attachments -> {
            var stored = attachments.get(id);
            if (stored == null) return Mono.error(new ArticleFailure(NOT_FOUND));
            if (!"READY".equals(stored.descriptor().domainState()) || !ArticleAttachmentService.compatible("image", stored.mediaType())) {
                return Mono.error(new ArticleFailure(INVALID_DOCUMENT));
            }
            var inherited = inheritedRevision <= 0 ? Mono.just(false)
                    : linkedIds(inheritedTarget, "COVER", inheritedTarget.articleId(), inheritedRevision).hasElement(id);
            return inherited.flatMap(allowed -> allowed ? Mono.empty() : access.requireAttachment(principal, target, snapshot, stored.descriptor()))
                    .then(insertLinks(target, "COVER", target.articleId(), revision, List.of(new Link(id, "cover"))));
        });
    }

    private Mono<Map<String, Attachment>> lockedAttachments(Target target, List<String> ids) {
        var scope = target.scope();
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        return Flux.fromIterable(ids).buffer(BATCH_SIZE).concatMap(batch -> database.sql("""
                SELECT id, media_type, state, version, owner_id FROM arte_article_attachment
                WHERE tenant_id = :tenant AND workspace_id = :space AND id IN (:ids)
                ORDER BY id FOR UPDATE
                """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("ids", batch)
                .map((row, metadata) -> new Attachment(new ResourceDescriptor(
                        new ResourceRef(scope.tenantId(), ARTICLE_ATTACHMENT, row.get("id", String.class)), ownership,
                        row.get("state", String.class), row.get("version", Long.class), row.get("owner_id", String.class)),
                        row.get("media_type", String.class))).all())
                .collectMap(item -> item.descriptor().resource().resourceId());
    }

    private Mono<Set<String>> inheritedIds(Target target, long revision, String draft, Long draftVersion, List<String> ids) {
        var formal = revision <= 0 ? Flux.<String>empty() : linkedIds(target, "REVISION", target.articleId(), revision);
        return formal.collect(Collectors.toSet()).flatMap(inherited -> {
            // 草稿的第 0 版也可继承。仅在正式版本未覆盖全部引用时查询指定草稿版本。
            if (draftVersion == null || inherited.containsAll(ids)) return Mono.just(inherited);
            return linkedIds(target, "DRAFT", draft, draftVersion).doOnNext(inherited::add).then(Mono.just(inherited));
        });
    }

    private Flux<String> linkedIds(Target target, String kind, String reference, long version) {
        return scoped(target, """
                SELECT attachment_id FROM arte_article_attachment_link
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND reference_kind = :kind
                  AND reference_id = :reference AND reference_version = :revision ORDER BY node_id FOR UPDATE
                """).bind("kind", kind).bind("reference", reference).bind("revision", version)
                .mapValue(String.class).all();
    }

    private record Link(String attachmentId, String nodeId) {
    }

    private Mono<Void> insertLinks(Target target, String kind, String reference, long version, List<Link> links) {
        String values = IntStream.range(0, links.size())
                .mapToObj(i -> "(:tenant, :space, :article, :id" + i + ", :kind, :reference, :revision, :node" + i + ")")
                .collect(Collectors.joining(", "));
        var insert = scoped(target, """
                INSERT INTO arte_article_attachment_link
                    (tenant_id, workspace_id, article_id, attachment_id, reference_kind, reference_id, reference_version, node_id)
                VALUES
                """ + values).bind("kind", kind).bind("reference", reference).bind("revision", version);
        for (int i = 0; i < links.size(); i++) {
            insert = insert.bind("id" + i, links.get(i).attachmentId()).bind("node" + i, links.get(i).nodeId());
        }
        return insert.fetch().rowsUpdated().flatMap(count -> count == links.size()
                ? Mono.empty() : Mono.error(new IllegalStateException("附件关联写入数量异常")));
    }

    private Mono<Void> bindCanvas(Target target, ArticleCanvasDocument.Reference ref, String branch, long revision,
                                  long inheritedRevision, String inheritedDraft, Long previousDraftVersion) {
        return canvasLinked(target, ref, branch, revision).flatMap(reserved -> {
            var inherited = reserved || inheritedRevision <= 0 ? Mono.just(reserved) : canvasLinked(target, ref, "", inheritedRevision);
            var permitted = inherited.flatMap(allowed -> allowed || previousDraftVersion == null ? Mono.just(allowed)
                    : canvasLinked(target, ref, inheritedDraft, previousDraftVersion));
            return permitted.filter(Boolean::booleanValue).switchIfEmpty(Mono.error(() -> new ArticleFailure(CANVAS_CONFLICT)))
                    .then(scoped(target, """
                            SELECT version.canvas_id, canvas.canvas_type FROM arte_article_canvas_version version
                            JOIN arte_article_canvas canvas ON canvas.id = version.canvas_id
                            WHERE canvas.tenant_id = :tenant AND canvas.workspace_id = :space AND canvas.article_id = :article
                              AND version.id = :version
                            """).bind("version", ref.version()).map((row, metadata) ->
                            ref.canvasId().equals(row.get("canvas_id", String.class)) && ref.type().equals(row.get("canvas_type", String.class)))
                            .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))))
                    .flatMap(matches -> {
                        if (!matches) return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
                        if (reserved) return Mono.empty();
                        return scoped(target, """
                                INSERT INTO arte_article_canvas_link (tenant_id, workspace_id, article_id, branch_id, branch_revision, node_id, canvas_version_id)
                                VALUES (:tenant, :space, :article, :branch, :revision, :node, :version)
                                """).bind("branch", branch).bind("revision", revision).bind("node", ref.nodeId()).bind("version", ref.version()).then();
                    });
        });
    }

    private Mono<Boolean> canvasLinked(Target target, ArticleCanvasDocument.Reference ref, String branch, long revision) {
        return scoped(target, """
                SELECT canvas_version_id FROM arte_article_canvas_link
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND branch_id = :branch
                  AND branch_revision = :revision AND node_id = :node AND canvas_version_id = :version
                """).bind("branch", branch).bind("revision", revision).bind("node", ref.nodeId())
                .bind("version", ref.version()).mapValue(String.class).one().hasElement();
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    /**
     * 附件当前状态、版本和媒体类型。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:53 ✾
     */
    private record Attachment(ResourceDescriptor descriptor, String mediaType) {
    }
}
