package com.arte.article.contract;

import com.arte.core.pojo.platform.Scope;

import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 定义文章详情、历史修订和私有草稿的读取结果。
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

    /**
     * 按工作空间和标识定位一篇文章。
     *
     * @param scope     所属租户和工作空间
     * @param articleId 文章标识
     */
    public record Target(Scope scope, String articleId) {
        public Target {
            java.util.Objects.requireNonNull(scope, "scope");
            ArticleContracts.resourceId(articleId);
        }
    }

    /**
     * 正文以外可单独维护的文章信息。
     *
     * @param summary     供文章列表和检索展示的摘要
     * @param cover       文章封面
     * @param articleType 文章类型
     * @param coverAttachmentId 受控封面附件 ID
     */
    public record Metadata(String summary, String cover, String articleType, String coverAttachmentId) {
        private static final Set<String> TYPES = Set.of("generic", "note", "blog", "novel", "essay");
        private static final Pattern LOCAL_COVER = Pattern.compile(
                "/(?:[a-zA-Z0-9_-]+/)*richText/file/local/image/[0-9]{4}/[0-9]{2}/[0-9a-f]{32}\\.(?:png|jpe?g|gif)",
                Pattern.CASE_INSENSITIVE);

        public Metadata {
            if (summary == null) {
                summary = "";
            }
            if (summary.length() > 1000) {
                throw new IllegalArgumentException("summary too long");
            }
            if (articleType == null) {
                articleType = "generic";
            }
            if (!TYPES.contains(articleType)) {
                throw new IllegalArgumentException("invalid article type");
            }
            if (coverAttachmentId != null) {
                ArticleContracts.resourceId(coverAttachmentId);
                if (cover != null) {
                    throw new IllegalArgumentException("multiple article covers");
                }
            }
            if (cover != null) {
                URI uri = URI.create(cover);
                boolean https = "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
                if (cover.length() > 2048 || !https && !LOCAL_COVER.matcher(cover).matches() && !projectPath(cover, uri)) {
                    throw new IllegalArgumentException("invalid cover");
                }
            }
        }

        private static boolean projectPath(String cover, URI uri) {
            String path = uri.getPath();
            return cover.startsWith("/") && !cover.startsWith("//") && uri.getRawAuthority() == null
                    && path != null && path.length() > 1 && !path.contains("//") && !path.contains("\\")
                    && !path.equalsIgnoreCase("/arte") && !path.regionMatches(true, 0, "/arte/", 0, 6)
                    && path.chars().noneMatch(Character::isISOControl)
                    && Arrays.stream(path.split("/")).noneMatch(segment -> segment.equals(".") || segment.equals(".."));
        }

        public Metadata(String summary, String cover) {
            this(summary, cover, null);
        }

        public Metadata(String summary, String cover, String articleType) {
            this(summary, cover, articleType, null);
        }
    }

    /**
     * 列表中显示的文章摘要信息和版本。
     *
     * @param scope          所属租户和工作空间
     * @param articleId      文章标识
     * @param title          文章标题或目标副本标题
     * @param author         作者标识或显示名称
     * @param updatedBy      最近一次更新的主体
     * @param articleVersion 文章资源版本
     * @param revisionNo     文章正文修订号
     * @param updatedAt      最近更新时间
     * @param cover          文章封面
     * @param summary        作者填写的摘要
     * @param coverAttachmentId 受控封面附件 ID
     */
    public record Summary(Scope scope, String articleId, String title, String author, String updatedBy,
                          long articleVersion, long revisionNo, Instant updatedAt, String cover, String summary,
                          String coverAttachmentId) {
        public Summary(Scope scope, String articleId, String title, String author, String updatedBy,
                       long articleVersion, long revisionNo, Instant updatedAt, String cover, String summary) {
            this(scope, articleId, title, author, updatedBy, articleVersion, revisionNo, updatedAt, cover, summary, null);
        }

        public Summary(Scope scope, String articleId, String title, String author, String updatedBy,
                       long articleVersion, long revisionNo, Instant updatedAt, String cover) {
            this(scope, articleId, title, author, updatedBy, articleVersion, revisionNo, updatedAt, cover, null);
        }

        public Summary withMetadata(Metadata metadata) {
            return new Summary(scope, articleId, title, author, updatedBy, articleVersion, revisionNo, updatedAt,
                    metadata.cover(), metadata.summary(), metadata.coverAttachmentId());
        }
    }

    /**
     * 读取一篇文章时返回的正文、信息和编辑资格。
     *
     * @param article 文章摘要和版本信息
     * @param metadata 文章标题之外的元数据
     * @param document 正文结构及其内容
     * @param characterCount 正文字符数
     * @param editable 当前用户是否可编辑
     * @param commentable 当前用户是否可批注
     * @param shareable 当前用户是否可管理或授予访问权限
     * @param exportable 当前用户是否可导出
     * @param createdAt 文章创建时间
     * @param fullControl 当前用户是否具备旧版完全控制对应的操作权限
     * @param authorLoginName 作者当前登录名
     * @param updatedByLoginName 最后修改人当前登录名
     */
    public record Detail(Summary article, Metadata metadata, ArticleContracts.DocumentInput document,
                         int characterCount, boolean editable, boolean commentable, boolean shareable,
                         boolean exportable,
                         Instant createdAt, boolean fullControl, String authorLoginName, String updatedByLoginName) {
        public Detail withLoginNames(String authorLoginName, String updatedByLoginName) {
            return new Detail(article, metadata, document, characterCount, editable, commentable, shareable, exportable,
                    createdAt, fullControl, authorLoginName, updatedByLoginName);
        }
    }

    /**
     * 文章首页或目录的分页列表。
     *
     * @param items 本页或本次操作包含的条目
     * @param nextCursor 存在下一页时使用的游标
     */
    public record Feed(List<Summary> items, String nextCursor) {
        public Feed {
            items = List.copyOf(items);
        }
    }

    /**
     * 可作为文章创建位置的目录。
     *
     * @param id 当前记录的标识
     * @param name 用于显示的名称
     */
    public record FolderOption(String id, String name) {
    }

    /**
     * 可选创建目录的分页列表。
     *
     * @param items 本页或本次操作包含的条目
     * @param nextCursor 存在下一页时使用的游标
     */
    public record FolderOptions(List<FolderOption> items, String nextCursor) {
        public FolderOptions {
            items = List.copyOf(items);
        }
    }

    /**
     * 历史列表中的修订信息。
     *
     * @param revisionNo 文章正文修订号
     * @param title 文章标题或目标副本标题
     * @param origin 修订来源或原始关联信息
     * @param createdBy 创建者标识
     * @param createdAt 创建时间
     * @param checkpointNames 标记该修订的检查点名称
     */
    public record RevisionSummary(long revisionNo, String title, String origin, String createdBy, Instant createdAt,
                                  List<String> checkpointNames) {
    }

    /**
     * 一份固定的历史正文及其元数据。
     *
     * @param summary 面向列表或预览的摘要信息
     * @param metadata 文章标题之外的元数据
     * @param document 正文结构及其内容
     */
    public record Revision(RevisionSummary summary, Metadata metadata, ArticleContracts.DocumentInput document) {
    }

    /**
     * 创建或保存私有草稿后的版本回执。
     *
     * @param articleId 文章标识
     * @param draftId 私有草稿标识
     * @param draftRevision 私有草稿修订号
     * @param baseArticleVersion 草稿所依据的正式文章版本
     * @param baseRevision 草稿或编辑所依据的正式修订号
     * @param state 当前处理状态
     */
    public record DraftReceipt(String articleId, String draftId, long draftRevision, long baseArticleVersion,
                               long baseRevision, String state) {
    }

    /**
     * 编辑者可继续处理的私有草稿。
     *
     * @param draft 私有草稿或待提交的草稿定义
     * @param editorInstance 编辑器实例标识
     * @param document 正文结构及其内容
     */
    public record Draft(DraftReceipt draft, String editorInstance, ArticleContracts.DocumentInput document) {
    }

    /**
     * 私有草稿列表中的摘要。
     *
     * @param draft 私有草稿或待提交的草稿定义
     * @param updatedAt 最近更新时间
     */
    public record DraftSummary(DraftReceipt draft, Instant updatedAt) {
    }

    /**
     * 用户命名并保留的历史修订。
     *
     * @param articleId 文章标识
     * @param checkpointId 历史修订检查点标识
     * @param revisionNo 文章正文修订号
     * @param name 用于显示的名称
     */
    public record Checkpoint(String articleId, String checkpointId, long revisionNo, String name) {
    }
}
