package com.arte.app.platform.article;

import com.arte.article.application.ArticleAttachmentService;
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
        return Mono.defer(() -> !attachmentsEnabled ? Mono.empty() : Flux.fromIterable(ArticleAttachmentService.locatedReferences(content.json()))
                    .sort(Comparator.comparing(item -> item.reference().attachmentId()))
                    .concatMap(item -> attachment(target, item.reference().attachmentId()).flatMap(stored -> {
                        if (!"READY".equals(stored.descriptor().domainState())) {
                            return Mono.error(ArticleFailure.invalidDocument(item.path(), "此处引用的附件不可用，请重新上传或插入附件。"));
                        }
                        if (!ArticleAttachmentService.compatible(item.reference().nodeType(), stored.mediaType())) {
                            return Mono.error(ArticleFailure.invalidDocument(item.path(), "此处引用的附件类型与内容块不匹配，请重新插入附件。"));
                        }
                        var descriptor = stored.descriptor();
                        return linkAttachment(principal, snapshot, target, descriptor, draft == null ? "REVISION" : "DRAFT",
                                draft == null ? target.articleId() : draft, item.reference().nodeId(), version,
                                target, inheritedRevision, inheritedDraft, previousDraftVersion);
                    })).then());
    }

    private Mono<Void> bindCover(Principal principal, WorkspaceSnapshot snapshot, Target target, String id, long revision,
                                 Target inheritedTarget, long inheritedRevision) {
        if (id == null) return Mono.empty();
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        return attachment(target, id).flatMap(stored -> {
            if (!"READY".equals(stored.descriptor().domainState()) || !ArticleAttachmentService.compatible("image", stored.mediaType())) {
                return Mono.error(new ArticleFailure(INVALID_DOCUMENT));
            }
            return linkAttachment(principal, snapshot, target, stored.descriptor(), "COVER", target.articleId(),
                    "cover", revision, inheritedTarget, inheritedRevision, null, null);
        });
    }

    private Mono<Attachment> attachment(Target target, String id) {
        return database.sql("""
                SELECT media_type, state, version, owner_id FROM arte_article_attachment
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :id FOR UPDATE
                """).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("id", id)
                .map((row, metadata) -> new Attachment(new ResourceDescriptor(new ResourceRef(target.scope().tenantId(), ARTICLE_ATTACHMENT, id),
                        new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, target.scope().tenantId(), target.scope().workspaceId()),
                        row.get("state", String.class), row.get("version", Long.class), row.get("owner_id", String.class)),
                        row.get("media_type", String.class))).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> linkAttachment(Principal principal, WorkspaceSnapshot snapshot, Target target, ResourceDescriptor attachment,
                                      String kind, String reference, String node, long revision, Target inheritedTarget, long inheritedRevision,
                                      String inheritedDraft, Long previousDraftVersion) {
        String id = attachment.resource().resourceId();
        var formalKind = "COVER".equals(kind) ? "COVER" : "REVISION";
        var inherited = inheritedRevision <= 0 ? Mono.just(false)
                : attachmentLinked(inheritedTarget, id, formalKind, inheritedTarget.articleId(), inheritedRevision);
        return inherited.flatMap(allowed -> allowed || previousDraftVersion == null ? Mono.just(allowed)
                        : attachmentLinked(target, id, "DRAFT", inheritedDraft, previousDraftVersion))
                .flatMap(allowed -> allowed ? Mono.empty() : access.requireAttachment(principal, target, snapshot, attachment))
                .then(scoped(target, """
                        INSERT INTO arte_article_attachment_link
                            (tenant_id, workspace_id, article_id, attachment_id, reference_kind, reference_id, reference_version, node_id)
                        VALUES (:tenant, :space, :article, :id, :kind, :reference, :revision, :node)
                        """).bind("id", id).bind("kind", kind).bind("reference", reference)
                        .bind("revision", revision).bind("node", node).then());
    }

    private Mono<Boolean> attachmentLinked(Target target, String id, String kind, String reference, long version) {
        return scoped(target, """
                SELECT attachment_id FROM arte_article_attachment_link
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND reference_kind = :kind
                  AND reference_id = :reference AND reference_version = :revision AND attachment_id = :id LIMIT 1 FOR UPDATE
                """).bind("kind", kind).bind("reference", reference).bind("revision", version).bind("id", id)
                .mapValue(String.class).one().hasElement();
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
