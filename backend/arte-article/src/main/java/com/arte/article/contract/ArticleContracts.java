package com.arte.article.contract;

import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.List;
import java.util.Objects;

/**
 * 定义创建、保存、列出文章和同步私有草稿的契约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public final class ArticleContracts {

    public static final long MAX_SAFE_VERSION = 9_007_199_254_740_991L;
    public static final String SCHEMA_VERSION = "article-tiptap-v1";
    public static final String CANVAS_SCHEMA_VERSION = "article-tiptap-v2";

    public static boolean supportsDocumentSchema(String version) {
        return SCHEMA_VERSION.equals(version) || CANVAS_SCHEMA_VERSION.equals(version);
    }
    // MVC 路径相对于 app 的 servlet context-path=/arte。
    public static final String HTTP_PREFIX = "/article";
    public static final String PUBLIC_HTTP_PREFIX = "/article-public";
    public static final String PUBLIC_LINK_PATH = PUBLIC_HTTP_PREFIX + "/links";
    public static final String EVENT_PATH = HTTP_PREFIX + "/events";
    public static final String TOOL_PREFIX = "article.v1.";
    public static final String PRIVATE_INDEX_PREFIX = "arte-article-private-";
    public static final String PUBLIC_INDEX_PREFIX = "arte-article-public-";
    public static final String TASK_PREFIX = "article.v1.";
    public static final String RECOVERY_PREFIX = "arte-article:v1:";

    private ArticleContracts() {
    }

    /**
     * 服务端分配的文章／草稿 ID 为最长 64 字符；scope／subject 直接复用 core，最长 256。
     */
    public static void resourceId(String id) {
        PlatformChecks.require(id != null && id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"), "invalid article resource id");
    }

    public static void version(long value) {
        PlatformChecks.require(value >= 0 && value <= MAX_SAFE_VERSION, "version outside JavaScript safe range");
    }

    /**
     * 写入时提供的正文及其结构版本。
     *
     * @param schemaVersion 正文或协议采用的结构版本
     * @param canonicalJson 规范化后的正文 JSON
     */
    public record DocumentInput(String schemaVersion, String canonicalJson) {
        public DocumentInput {
            PlatformChecks.require(supportsDocumentSchema(schemaVersion), "unsupported document schema");
            Objects.requireNonNull(canonicalJson, "canonicalJson");
        }
    }

    /**
     * 创建文章并保存初始正文的命令。
     *
     * @param meta 包含幂等键和追踪标识的命令元数据
     * @param scope 所属租户和工作空间
     * @param folderId 目录标识
     * @param title 文章标题或目标副本标题
     * @param document 正文结构及其内容
     * @param sharingConfirmation 对目标位置共享影响的确认凭据
     */
    public record Create(CommandMeta meta, Scope scope, String folderId, String title, DocumentInput document,
                         String sharingConfirmation) {
        public Create(CommandMeta meta, Scope scope, String folderId, String title, DocumentInput document) {
            this(meta, scope, folderId, title, document, null);
        }

        public Create {
            Objects.requireNonNull(meta);
            Objects.requireNonNull(scope);
            Objects.requireNonNull(document);
            title = checkedTitle(title);
            if (folderId != null) {
                resourceId(folderId);
            }
        }
    }

    /**
     * 创建正式修订时的保存来源。
     */
    public enum SaveReason {
        // 编辑器自动保存
        AUTO_SAVE,
        // 用户主动保存
        MANUAL_SAVE
    }

    /**
     * 基于当前版本保存正式正文的命令。
     *
     * @param meta 包含幂等键和追踪标识的命令元数据
     * @param scope 所属租户和工作空间
     * @param articleId 文章标识
     * @param expectedVersion 调用方预期的资源版本
     * @param reason 保存、状态变更或未处理的原因
     * @param title 文章标题或目标副本标题
     * @param document 正文结构及其内容
     */
    public record Save(CommandMeta meta, Scope scope, String articleId, long expectedVersion,
                       SaveReason reason, String title, DocumentInput document) {
        public Save {
            Objects.requireNonNull(meta);
            Objects.requireNonNull(scope);
            Objects.requireNonNull(reason);
            Objects.requireNonNull(document);
            resourceId(articleId);
            version(expectedVersion);
            title = checkedTitle(title);
        }
    }

    /**
     * 同步私有草稿正文的命令。
     *
     * @param meta 包含幂等键和追踪标识的命令元数据
     * @param scope 所属租户和工作空间
     * @param articleId 文章标识
     * @param draftId 私有草稿标识
     * @param editorInstance 编辑器实例标识
     * @param expectedDraftRevision 调用方预期的草稿修订号
     * @param baseArticleVersion 草稿所依据的正式文章版本
     * @param baseRevision 草稿或编辑所依据的正式修订号
     * @param document 正文结构及其内容
     */
    public record SyncDraft(CommandMeta meta, Scope scope, String articleId, String draftId,
                            String editorInstance, long expectedDraftRevision, long baseArticleVersion,
                            long baseRevision, DocumentInput document) {
        public SyncDraft {
            Objects.requireNonNull(meta);
            Objects.requireNonNull(scope);
            Objects.requireNonNull(document);
            resourceId(articleId);
            resourceId(draftId);
            PlatformChecks.id(editorInstance, "editorInstance");
            version(expectedDraftRevision);
            version(baseArticleVersion);
            version(baseRevision);
        }
    }

    /**
     * 文章首页的空间筛选和分页条件。
     *
     * @param workspaceFilters 选定的工作空间范围
     * @param cursor 继续读取下一页使用的游标
     * @param limit 本次最多返回的条数
     */
    public record HomeQuery(List<Scope> workspaceFilters, String cursor, int limit) {
        public HomeQuery {
            workspaceFilters = List.copyOf(workspaceFilters);
            PlatformChecks.require(workspaceFilters.size() <= 100 && workspaceFilters.stream().distinct().count()
                    == workspaceFilters.size(), "invalid workspace filters");
            PlatformChecks.require(limit >= 1 && limit <= 100, "page limit must be 1..100");
            PlatformChecks.require(cursor == null || !cursor.isBlank() && cursor.length() <= 4096, "invalid cursor");
        }

        public static HomeQuery allAccessible() {
            return new HomeQuery(List.of(), null, 20);
        }
    }

    /**
     * 保存文章后确认的资源版本和正文摘要。
     *
     * @param articleId 文章标识
     * @param articleVersion 文章资源版本
     * @param revisionNo 文章正文修订号
     * @param contentDigest 规范化内容的摘要
     * @param noChange 本次保存是否未改变内容
     */
    public record SaveReceipt(String articleId, long articleVersion, long revisionNo, String contentDigest,
                              boolean noChange) {
        public SaveReceipt {
            resourceId(articleId);
            version(articleVersion);
            version(revisionNo);
            PlatformChecks.require(contentDigest != null && contentDigest.matches("[0-9a-f]{64}"), "invalid SHA-256");
        }
    }

    private static String checkedTitle(String value) {
        PlatformChecks.require(value != null && value.length() <= 500, "title exceeds 500 UTF-16 units");
        return value;
    }
}
