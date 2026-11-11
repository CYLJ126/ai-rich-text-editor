package com.arte.article.contract;

import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 组织与共享所用的受权视图
 * <p>
 * 文章目录、文章位置、集合和集合成员关系等。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 22:40 ✾
 */
public final class ArticleOrganization {

    public static final String COLLECTION_RESULT = "article:collection:v1";
    public static final String FOLDER_RESULT = "article:folder:v1";
    public static final String POSITION_RESULT = "article:position:v1";
    public static final String POSITIONS_RESULT = "article:positions:v1";
    public static final String TAGS_RESULT = "article:tags:v1";
    public static final String PERSONAL_RESULT = "article:personal:v1";
    public static final String RESTRICTION_RESULT = "article:restriction:v1";
    public static final String RULE_RESULT = "article:share-rule:v1";

    private ArticleOrganization() {
    }

    public record Folder(Scope scope, String id, String parentId, String name, long rank, long version) {
    }

    public record Position(String articleId, String folderId, long rank, long version) {
    }

    public record Positions(List<Position> items) {
    }

    public record CollectionView(ResourceCollection collection, String cover) {
    }

    public record FolderContents(List<Folder> folders, List<ArticleWriting.Summary> articles) {
    }

    public record Tags(String articleId, List<String> names, long articleVersion) {
    }

    public enum FeedView {
        ALL, CREATED, SHARED, RECENT, FAVORITES
    }

    public record Personal(String articleId, Instant readAt, Instant favoriteAt) {
    }

    public enum RestrictionMode {
        UNRESTRICTED, DENY_LIST, ALLOW_LIST
    }

    public record Restriction(String articleId, RestrictionMode mode, List<String> subjects,
                              long articleVersion, long aclVersion) {
    }

    public record Container(Scope scope, ResourceRef resource) {
        public Container {
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(resource, "resource");
            if (!scope.tenantId().equals(resource.tenantId())) {
                throw new IllegalArgumentException("resource tenant must match scope");
            }
            ArticleContracts.resourceId(resource.resourceId());
        }
    }

    public enum ShareMode {
        FIXED, AUTOMATIC, REVOKED
    }

    public enum RecipientKind {
        SUBJECT, ROLE, SPACE
    }

    public record Recipient(RecipientKind kind, String value) {
        public Recipient {
            Objects.requireNonNull(kind, "kind");
            if (kind == RecipientKind.SPACE) {
                if (value != null && !value.isEmpty()) {
                    throw new IllegalArgumentException("space recipient uses current scope");
                }
                value = "";
            } else {
                com.arte.core.utils.platform.PlatformChecks.id(value, "recipient");
            }
        }
    }

    /**
     * 缺少文章或主体代表该维度上的全部目标。
     */
    public record Exclusion(String articleId, String subjectId) {
        public Exclusion {
            if (articleId == null && subjectId == null) {
                throw new IllegalArgumentException("exclusion must name an article or subject");
            }
            if (articleId != null) {
                ArticleContracts.resourceId(articleId);
            }
            if (subjectId != null) {
                com.arte.core.utils.platform.PlatformChecks.id(subjectId, "subjectId");
            }
        }
    }

    public record ShareRule(String id, Container container, Recipient recipient, ShareMode mode,
                            Instant expiresAt, long version, List<Exclusion> exclusions) {
    }

    public record ShareItem(String articleId, long generation, long articleVersion, long aclVersion,
                            boolean shareable, String reason, String title, Boolean alreadyReadable) {
    }

    public record SharePreview(long containerVersion, List<ShareItem> items) {
    }

    public record RuleResult(ShareRule rule, List<ShareItem> results) {
    }
}
