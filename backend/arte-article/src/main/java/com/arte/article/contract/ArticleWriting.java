package com.arte.article.contract;

import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 基础写作的受权视图
 * <p>
 * 正文仅在详情、草稿与修订读取中交付。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 20:44 ✾
 */
public final class ArticleWriting {

    public static final String SAVE_RESULT_SCHEMA = "article:save:v1";
    public static final String DRAFT_RESULT_SCHEMA = "article:draft:v1";
    public static final String CHECKPOINT_RESULT_SCHEMA = "article:checkpoint:v1";

    private ArticleWriting() {
    }

    public record Target(Scope scope, String articleId) {
        public Target {
            java.util.Objects.requireNonNull(scope, "scope");
            ArticleContracts.resourceId(articleId);
        }
    }

    public record Metadata(String summary, String cover, String articleType) {
        private static final Set<String> TYPES = Set.of("generic", "note", "blog", "novel", "essay");

        public Metadata {
            if (summary == null) summary = "";
            if (summary.length() > 1000) throw new IllegalArgumentException("summary too long");
            if (articleType == null) articleType = "generic";
            if (!TYPES.contains(articleType)) throw new IllegalArgumentException("invalid article type");
            if (cover != null) {
                var uri = java.net.URI.create(cover);
                if (cover.length() > 2048 || !"https".equalsIgnoreCase(uri.getScheme())
                        || uri.getHost() == null || uri.getUserInfo() != null)
                    throw new IllegalArgumentException("invalid cover");
            }
        }

        public Metadata(String summary, String cover) {
            this(summary, cover, null);
        }
    }

    public record Summary(Scope scope, String articleId, String title, String author, String updatedBy,
                          long articleVersion, long revisionNo, Instant updatedAt, String cover) {
        public Summary withCover(String value) {
            return new Summary(scope, articleId, title, author, updatedBy, articleVersion, revisionNo, updatedAt, value);
        }
    }

    public record Detail(Summary article, Metadata metadata, ArticleContracts.DocumentInput document,
                         int characterCount, boolean editable) {
    }

    public record Feed(List<Summary> items, String nextCursor) {
        public Feed {
            items = List.copyOf(items);
        }
    }

    public record FolderOption(String id, String name) {
    }

    public record FolderOptions(List<FolderOption> items, String nextCursor) {
        public FolderOptions {
            items = List.copyOf(items);
        }
    }

    public record RevisionSummary(long revisionNo, String title, String origin, String createdBy, Instant createdAt,
                                  List<String> checkpointNames) {
    }

    public record Revision(RevisionSummary summary, Metadata metadata, ArticleContracts.DocumentInput document) {
    }

    public record DraftReceipt(String articleId, String draftId, long draftRevision, long baseArticleVersion,
                               long baseRevision, String state) {
    }

    public record Draft(DraftReceipt draft, String editorInstance, ArticleContracts.DocumentInput document) {
    }

    public record DraftSummary(DraftReceipt draft, Instant updatedAt) {
    }

    public record Checkpoint(String articleId, String checkpointId, long revisionNo, String name) {
    }
}
