package com.arte.article.contract;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;

/**
 * AC3 的批注、文件与生命周期视图。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleCollaboration {

    public static final String THREAD_RESULT = "article:comment-thread:v1";
    public static final String COMMENT_RESULT = "article:comment:v1";
    public static final String TRASH_RESULT = "article:lifecycle:v1";
    public static final String TRASH_BATCH_RESULT = "article:lifecycle-batch:v1";
    public static final String ATTACHMENT_RESULT = "article:attachment:v1";
    public static final String DELIVERY_RESULT = "article:delivery:v1";
    public static final String EXPORT_RESULT = "article:export:v1";
    public static final String POLICY_RESULT = "article:delivery-policy:v1";

    private ArticleCollaboration() {
    }

    public record Anchor(long revisionNo, String nodeId, int start, int end, String selectedTextDigest) {
        public Anchor {
            ArticleContracts.version(revisionNo);
            ArticleContracts.resourceId(nodeId);
            if (revisionNo == 0 || start < 0 || end <= start || selectedTextDigest == null
                    || !selectedTextDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid comment anchor");
            }
        }
    }

    public record ThreadView(String id, Target target, Anchor anchor, String creator, String state,
                             boolean anchorNeedsConfirmation, long version, Instant createdAt) {
    }

    public record Comment(String id, String threadId, String author, String body, String state, long version,
                          Instant createdAt, Instant updatedAt) {
    }

    public record Discussion(ThreadView thread, List<Comment> comments) {
    }

    public record Lifecycle(Target target, String state, long articleVersion) {
    }

    public record LifecycleBatch(List<Lifecycle> articles) {
    }

    public record Attachment(Scope scope, String id, String name, String mediaType, long size, String digest,
                             String state, long version, Instant expiresAt) {
    }

    public record Binary(String name, String mediaType, byte[] bytes) {
    }

    public enum DeliveryKind {PUBLICATION, LINK}

    public enum DeliveryMode {FIXED, FOLLOW}

    public record ItemSelection(String articleId, long revisionNo, Long relationGeneration) {
        public ItemSelection {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(revisionNo);
            if (revisionNo == 0 || relationGeneration != null && relationGeneration < 0) {
                throw new IllegalArgumentException("invalid delivery item");
            }
        }
    }

    public record Delivery(String id, ArticleOrganization.Container source, DeliveryKind kind, DeliveryMode mode,
                           String state, long version, long contentGeneration, Instant expiresAt, String label,
                           Instant updatedAt, String updateState, List<DeliveredItemStatus> items,
                           boolean hasUnpublishedChanges) {
        public Delivery(String id, ArticleOrganization.Container source, DeliveryKind kind, DeliveryMode mode,
                        String state, long version, long contentGeneration, Instant expiresAt, String label,
                        Instant updatedAt, String updateState) {
            this(id, source, kind, mode, state, version, contentGeneration, expiresAt, label, updatedAt, updateState,
                    List.of(), false);
        }
    }

    public record DeliveredItemStatus(String articleId, long revisionNo, String title, boolean deliverable) {
    }

    public record DeliveredArticle(String articleId, long revisionNo, String title, String author,
                                   String canonicalJson, List<String> attachments) {
    }

    public record DeliveryContent(String id, long contentGeneration, List<DeliveredArticle> items) {
    }

    public enum ExportFormat {JSON, TEXT, MARKDOWN, ZIP}

    public record Export(String id, Target target, long revisionNo, ExportFormat format, String state) {
    }
}
