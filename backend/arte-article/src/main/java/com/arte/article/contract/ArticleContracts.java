package com.arte.article.contract;

import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.List;
import java.util.Objects;

/**
 * AC0 冻结的写作边界
 * <p>
 * 所有输入仍须经过应用服务的当前授权和正文验证。
 * 不接受 actor、owner、ACL 或客户端派生的 Markdown／纯文本作为正文权威。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public final class ArticleContracts {

    public static final long MAX_SAFE_VERSION = 9_007_199_254_740_991L;
    public static final String SCHEMA_VERSION = "article-tiptap-v1";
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
     * schemaVersion 位于信封中；canonicalJson 的根仍为原生 ProseMirror doc。
     */
    public record DocumentInput(String schemaVersion, String canonicalJson) {
        public DocumentInput {
            PlatformChecks.require(SCHEMA_VERSION.equals(schemaVersion), "unsupported document schema");
            Objects.requireNonNull(canonicalJson, "canonicalJson");
        }
    }

    /**
     * 默认私有；父目录为空表示根目录，不能借目录继承权限。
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
            if (folderId != null) resourceId(folderId);
        }
    }

    public enum SaveReason {AUTO_SAVE, MANUAL_SAVE}

    /**
     * 自动和手动保存共用此命令；响应未知时冻结原键、基准及载荷。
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
     * 私有分支的同步仅推进 draftRevision，不推进正式 articleVersion。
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
     * 为空明确表示全部可访问空间；游标必须绑定主体和完整查询摘要，不能充当授权。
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
     * 正文修订与资源 CAS 分别返回；回执只保存摘要及引用，不复制正文。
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
