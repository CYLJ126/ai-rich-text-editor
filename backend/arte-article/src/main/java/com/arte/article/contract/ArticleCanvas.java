package com.arte.article.contract;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 私有文章画布的固定版本、工作草稿和提交契约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 09:42 ✾
 */
public final class ArticleCanvas {

    public static final String DRAFT_RESULT = "article:canvas-draft:v1";
    public static final String COMMIT_RESULT = "article:canvas-commit:v1";

    private ArticleCanvas() {
    }

    public record Branch(String kind, long revisionNo, String draftId) {
        public Branch {
            ArticleContracts.version(revisionNo);
            if ("DRAFT".equals(kind)) {
                ArticleContracts.resourceId(draftId);
            } else if (!"FORMAL".equals(kind) || draftId != null || revisionNo == 0) {
                throw new IllegalArgumentException("invalid canvas branch");
            }
        }

        public String key() {
            return draftId == null ? "" : draftId;
        }
    }

    public record Position(String kind, String nodeId, String canvasId, String previousCanvasVersionId,
                           String nodeDigest, String anchorNodeId, String anchorDigest) {
        public Position {
            switch (Objects.requireNonNull(kind)) {
                case "REPLACE" -> {
                    ArticleContracts.resourceId(nodeId);
                    if (canvasId != null || previousCanvasVersionId != null) {
                        ArticleContracts.resourceId(canvasId);
                        ArticleContracts.resourceId(previousCanvasVersionId);
                    }
                    digest(nodeDigest);
                    if (anchorNodeId != null || anchorDigest != null)
                        throw new IllegalArgumentException("invalid replace");
                }
                case "INSERT_AFTER" -> {
                    ArticleContracts.resourceId(anchorNodeId);
                    digest(anchorDigest);
                    if (nodeId != null || canvasId != null || previousCanvasVersionId != null || nodeDigest != null) {
                        throw new IllegalArgumentException("invalid insert");
                    }
                }
                case "INSERT_EMPTY" -> {
                    if (nodeId != null || canvasId != null || previousCanvasVersionId != null || nodeDigest != null
                            || anchorNodeId != null || anchorDigest != null)
                        throw new IllegalArgumentException("invalid insert");
                }
                default -> throw new IllegalArgumentException("invalid canvas position");
            }
        }
    }

    public record Location(Scope scope, String articleId, Branch branch, String nodeId, String canvasDraftId) {
        public Location {
            new Target(scope, articleId);
            Objects.requireNonNull(branch);
            if (nodeId != null) ArticleContracts.resourceId(nodeId);
            if (canvasDraftId != null) ArticleContracts.resourceId(canvasDraftId);
            if (nodeId != null && canvasDraftId != null) throw new IllegalArgumentException("choose one canvas");
        }

        public Target target() {
            return new Target(scope, articleId);
        }
    }

    public record Source(String canvasType, String title, String source, String sourceDigest, int coverPage) {
        public Source {
            if (!Set.of("drawio", "mindmap", "whiteboard").contains(canvasType) || source == null || title == null
                    || title.length() > 200 || coverPage < 1)
                throw new IllegalArgumentException("invalid canvas source");
            digest(sourceDigest);
        }
    }

    public record SaveDraft(Scope scope, String articleId, Branch branch, Position targetNode, String editorInstance,
                            String canvasDraftId, long canvasDraftVersion, Source data) {
        public SaveDraft {
            new Target(scope, articleId);
            Objects.requireNonNull(branch);
            Objects.requireNonNull(targetNode);
            ArticleContracts.resourceId(editorInstance);
            if (canvasDraftId != null) ArticleContracts.resourceId(canvasDraftId);
            ArticleContracts.version(canvasDraftVersion);
            Objects.requireNonNull(data);
        }

        public Target target() {
            return new Target(scope, articleId);
        }
    }

    public record Commit(Scope scope, String articleId, Branch branch, Position targetNode, String canvasDraftId,
                         long canvasDraftVersion, Long expectedArticleVersion, Long expectedDraftRevision) {
        public Commit {
            new Target(scope, articleId);
            Objects.requireNonNull(branch);
            Objects.requireNonNull(targetNode);
            ArticleContracts.resourceId(canvasDraftId);
            ArticleContracts.version(canvasDraftVersion);
            if (branch.draftId() == null ? expectedArticleVersion == null || expectedDraftRevision != null
                    : expectedDraftRevision == null || expectedArticleVersion != null) {
                throw new IllegalArgumentException("invalid canvas branch version");
            }
            ArticleContracts.version(branch.draftId() == null ? expectedArticleVersion : expectedDraftRevision);
        }

        public Target target() {
            return new Target(scope, articleId);
        }
    }

    public record Copy(Location source, Scope scope, String articleId, Branch branch, Position targetNode) {
        public Copy {
            Objects.requireNonNull(source);
            new Target(scope, articleId);
            Objects.requireNonNull(branch);
            Objects.requireNonNull(targetNode);
            if (source.nodeId() == null || "REPLACE".equals(targetNode.kind())) {
                throw new IllegalArgumentException("invalid canvas copy");
            }
        }

        public Target target() {
            return new Target(scope, articleId);
        }
    }

    public record DraftReceipt(String canvasDraftId, long canvasDraftVersion, String sourceDigest, Instant updatedAt,
                               String canonicalSource) {
        public DraftReceipt(String canvasDraftId, long canvasDraftVersion, String sourceDigest, Instant updatedAt) {
            this(canvasDraftId, canvasDraftVersion, sourceDigest, updatedAt, null);
        }
    }

    public record DraftSummary(DraftReceipt receipt, Position targetNode, long baseRevision, String canvasType,
                               String title) {
    }

    public record VersionView(String canvasId, String canvasVersionId, String canvasType, String title,
                              String sourceDigest,
                              List<String> pages, int coverPage) {
    }

    public record Detail(VersionView version, Position targetNode, Source source, DraftSummary draft,
                         String draftEditorInstance, List<DraftSummary> drafts, boolean editable) {
    }

    /**
     * 固定画布版本的静态预览状态和已生成的 PNG。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 08:55 ✾
     */
    public record Preview(String state, byte[] png) {
    }

    public record CommitReceipt(String articleId, long articleVersion, long revisionNo, String draftId,
                                Long draftRevision, String nodeId, VersionView version, boolean unchanged) {
    }

    private static void digest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("invalid canvas digest");
    }
}
