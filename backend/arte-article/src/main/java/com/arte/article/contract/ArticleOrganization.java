package com.arte.article.contract;

import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 定义目录、集合、个人阅读状态和文章共享的数据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 22:40 ✾
 */
public final class ArticleOrganization {

    public static final int MAX_FOLDER_DEPTH = 32;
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

    /**
     * 工作空间中用来归类文章的目录。
     *
     * @param scope    所属租户和工作空间
     * @param id       当前记录的标识
     * @param parentId 上一级目录标识
     * @param name     用于显示的名称
     * @param rank     条目在所属列表中的排序值
     * @param version  当前记录的版本
     */
    public record Folder(Scope scope, String id, String parentId, String name, long rank, long version) {
    }

    /**
     * 文章所在目录和排序位置。
     *
     * @param articleId 文章标识
     * @param folderId  目录标识
     * @param rank      条目在所属列表中的排序值
     * @param version   当前记录的版本
     */
    public record Position(String articleId, String folderId, long rank, long version) {
    }

    public enum DropSide {BEFORE, AFTER, INSIDE}

    /**
     * 以目标空间和同类相邻项表达拖拽位置。放入目录时追加到同类列表末尾。
     */
    public record DropPlacement(Scope scope, DropSide side, String anchorId) {
        public DropPlacement {
            Objects.requireNonNull(scope, "target scope");
            Objects.requireNonNull(side, "drop side");
            if (side == DropSide.INSIDE && anchorId != null) {
                throw new IllegalArgumentException("inside placement cannot use an anchor");
            }
            if (side != DropSide.INSIDE) {
                ArticleContracts.resourceId(anchorId);
            }
        }
    }

    /**
     * 多篇文章的目录位置。
     *
     * @param items 本页或本次操作包含的条目
     */
    public record Positions(List<Position> items) {
    }

    /**
     * 集合详情及成员版本。
     *
     * @param collection 集合本身或本次选中的集合资料
     * @param cover 文章封面
     */
    public record CollectionView(ResourceCollection collection, String cover) {
    }

    /**
     * 目录内可见的子目录和文章。
     *
     * @param folders 当前可见或选中的目录
     * @param articles 当前可见或选中的文章列表
     */
    public record FolderContents(List<Folder> folders, List<ArticleWriting.Summary> articles) {
    }

    /**
     * 独立授权入口中的目录、文章和分页游标。目录只返回本身，不包含上级路径。
     */
    public record DetachedCatalogPage(List<Folder> folders, List<ArticleWriting.Summary> articles, String nextCursor) {
    }

    /**
     * 一篇文章的标签集合。
     *
     * @param articleId 文章标识
     * @param names 名称列表
     * @param articleVersion 文章资源版本
     */
    public record Tags(String articleId, List<String> names, long articleVersion) {
    }

    /** 文章首页列表的查看范围。 */
    public enum FeedView {
        // 显示全部可读文章
        ALL,
        // 显示本人创建的文章
        CREATED,
        // 显示他人共享给本人的文章
        SHARED,
        // 显示本人最近阅读的文章
        RECENT,
        // 显示本人收藏的文章
        FAVORITES
    }

    /**
     * 用户在单篇文章上的阅读和收藏状态。
     *
     * @param articleId 文章标识
     * @param readAt 用户标记通知为已读的时间
     * @param favoriteAt 收藏时间
     */
    public record Personal(String articleId, Instant readAt, Instant favoriteAt) {
        public Personal change(Boolean favorite, Instant time) {
            if (favorite == null) return new Personal(articleId, time, favoriteAt);
            Instant savedAt = favorite ? favoriteAt == null ? time : favoriteAt : null;
            return new Personal(articleId, readAt, savedAt);
        }
    }

    /** 文章单独限制访问的方式。 */
    public enum RestrictionMode {
        // 不增加额外的文章访问限制
        UNRESTRICTED,
        // 排除指定主体，其余按原权限判断
        DENY_LIST,
        // 只允许选定主体访问
        ALLOW_LIST
    }

    /**
     * 文章级访问限制及其授权版本。
     *
     * @param articleId 文章标识
     * @param mode 本次操作采用的处理方式
     * @param subjects 当前处理的主体列表
     * @param articleVersion 文章资源版本
     * @param aclVersion 访问控制版本
     */
    public record Restriction(String articleId, RestrictionMode mode, List<String> subjects,
                              long articleVersion, long aclVersion) {
    }

    /**
     * 可以批量组织或分享文章的资源。
     *
     * @param scope 所属租户和工作空间
     * @param resource 当前操作的资源引用
     */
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

    /** 分享规则覆盖成员的方式和运行状态。 */
    public enum ShareMode {
        // 只共享本次选中的成员
        FIXED,
        // 成员变化时持续应用共享规则
        AUTOMATIC,
        // 共享规则已撤回
        REVOKED
    }

    /** 共享接收对象的类型。 */
    public enum RecipientKind {
        // 共享给指定主体
        SUBJECT,
        // 共享给指定角色
        ROLE,
        // 共享给工作空间内的成员
        SPACE
    }

    /**
     * 分享时选定的用户、角色或空间。
     *
     * @param kind 记录、请求或结果的类型
     * @param value 当前版本对应的业务数据
     */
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

        public GrantRecipient grantRecipient(Scope scope) {
            return switch (kind) {
                case SUBJECT -> new GrantRecipient.Subject(value);
                case ROLE -> new GrantRecipient.SpaceRole(scope, WorkspaceRoleEnum.valueOf(value));
                case SPACE -> new GrantRecipient.Space(scope);
            };
        }
    }

    /**
     * 缺少文章或主体代表该维度上的全部目标。
     *
     * @param articleId 文章标识
     * @param subjectId 稳定主体标识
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

    /**
     * 目录或集合上的共享规则。
     *
     * @param id 当前记录的标识
     * @param container 共享或交付对应的资源容器
     * @param recipient 接收共享或通知的主体
     * @param mode 本次操作采用的处理方式
     * @param expiresAt 到期时间
     * @param version 当前记录的版本
     * @param exclusions 不包含在本次规则中的文章或主体
     */
    public record ShareRule(String id, Container container, Recipient recipient, ShareMode mode,
                            Instant expiresAt, long version, List<Exclusion> exclusions) {
    }

    /**
     * 共享预览中一篇文章的可读情况。
     *
     * @param articleId 文章标识
     * @param generation 当前处理或使用的代次
     * @param articleVersion 文章资源版本
     * @param aclVersion 访问控制版本
     * @param shareable 该文章是否可以加入本次共享
     * @param reason 保存、状态变更或未处理的原因
     * @param title 文章标题或目标副本标题
     * @param alreadyReadable 接收对象是否已经可以阅读
     */
    public record ShareItem(String articleId, long generation, long articleVersion, long aclVersion,
                            boolean shareable, String reason, String title, Boolean alreadyReadable) {
    }

    /**
     * 确认共享前可见的文章和受众变化。
     *
     * @param containerVersion 目录或集合的资源版本
     * @param items 本页或本次操作包含的条目
     */
    public record SharePreview(long containerVersion, List<ShareItem> items) {
    }

    /**
     * 创建或更新共享规则的结果。
     *
     * @param rule 当前处理的共享或交付规则
     * @param results 本次查询或批处理返回的结果
     */
    public record RuleResult(ShareRule rule, List<ShareItem> results) {
    }
}
