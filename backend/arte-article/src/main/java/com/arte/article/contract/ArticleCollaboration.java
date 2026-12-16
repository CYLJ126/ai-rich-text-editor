package com.arte.article.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * 定义批注、附件、回收和对外交付的数据。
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
    public static final String IMPORT_BATCH_RESULT = "article:import-batch:v1";
    public static final String POLICY_RESULT = "article:delivery-policy:v1";

    private ArticleCollaboration() {
    }

    /**
     * 批注指向的固定修订和节点选区。
     *
     * @param revisionNo         文章正文修订号
     * @param nodeId             正文中稳定的节点标识
     * @param start              区间起始位置
     * @param end                区间结束位置
     * @param selectedTextDigest 批注选区文本的摘要
     * @param additionalSegments 同一线程内后续的段落选区，可为空
     */
    public record Anchor(long revisionNo, String nodeId, int start, int end, String selectedTextDigest,
                         List<AnchorSegment> additionalSegments) {
        public Anchor {
            ArticleContracts.version(revisionNo);
            new AnchorSegment(nodeId, start, end, selectedTextDigest);
            additionalSegments = additionalSegments == null ? List.of() : List.copyOf(additionalSegments);
            if (revisionNo == 0 || additionalSegments.size() >= ArticleContentLimits.defaults().maxNodes()) {
                throw new IllegalArgumentException("invalid comment anchor");
            }
            var nodes = new HashSet<String>();
            nodes.add(nodeId);
            for (AnchorSegment segment : additionalSegments) {
                if (!nodes.add(segment.nodeId())) throw new IllegalArgumentException("duplicate comment anchor node");
            }
        }

        public Anchor(long revisionNo, String nodeId, int start, int end, String selectedTextDigest) {
            this(revisionNo, nodeId, start, end, selectedTextDigest, List.of());
        }

        public List<AnchorSegment> segments() {
            var segments = new ArrayList<AnchorSegment>(additionalSegments.size() + 1);
            segments.add(new AnchorSegment(nodeId, start, end, selectedTextDigest));
            segments.addAll(additionalSegments);
            return List.copyOf(segments);
        }
    }

    public record AnchorSegment(String nodeId, int start, int end, String selectedTextDigest) {
        public AnchorSegment {
            ArticleContracts.resourceId(nodeId);
            if (start < 0 || end <= start || selectedTextDigest == null
                    || !selectedTextDigest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("invalid comment anchor");
            }
        }
    }

    /**
     * 一个批注线程的锚点和处理状态。
     *
     * @param id                      当前记录的标识
     * @param target                  本次操作的目标文章或资源
     * @param anchor                  批注所在的修订及选区
     * @param creator                 发起创建的用户
     * @param state                   当前处理状态
     * @param anchorNeedsConfirmation 批注锚点是否需要重新确认
     * @param version                 当前记录的版本
     * @param createdAt               创建时间
     */
    public record ThreadView(String id, Target target, Anchor anchor, String creator, String state,
                             boolean anchorNeedsConfirmation, long version, Instant createdAt) {
    }

    /**
     * 线程中的一条评论。
     *
     * @param id 当前记录的标识
     * @param threadId 批注线程标识
     * @param author 作者标识或显示名称
     * @param body 提交或返回的正文、评论或通知内容
     * @param state 当前处理状态
     * @param version 当前记录的版本
     * @param createdAt 创建时间
     * @param updatedAt 最近更新时间
     */
    public record Comment(String id, String threadId, String author, String body, String state, long version,
                          Instant createdAt, Instant updatedAt) {
    }

    /**
     * 批注线程及其可见评论。
     *
     * @param thread 批注线程的信息及状态
     * @param comments 当前可见的评论或回复
     * @param checkedRevisionNo 用于校验当前锚点的正式修订号
     * @param validSegments 当前仍可定位的选区序号，从 0 开始
     */
    public record Discussion(ThreadView thread, List<Comment> comments, long checkedRevisionNo,
                             List<Integer> validSegments) {
    }

    /**
     * 一篇文章的回收或恢复结果。
     *
     * @param target 本次操作的目标文章或资源
     * @param state 当前处理状态
     * @param articleVersion 文章资源版本
     */
    public record Lifecycle(Target target, String state, long articleVersion) {
    }

    /**
     * 批量变更文章生命周期的结果。
     *
     * @param articles 当前可见或选中的文章列表
     */
    public record LifecycleBatch(List<Lifecycle> articles) {
    }

    /**
     * 文章附件的元数据及可用状态。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     * @param name 用于显示的名称
     * @param mediaType 附件或导出产物的媒体类型
     * @param size 每页条数或文件字节大小
     * @param digest 内容或原操作的校验摘要
     * @param state 当前处理状态
     * @param version 当前记录的版本
     * @param expiresAt 到期时间
     */
    public record Attachment(Scope scope, String id, String name, String mediaType, long size, String digest,
                             String state, long version, Instant expiresAt) {
    }

    /**
     * 可供下载或传输的二进制内容。
     *
     * @param name 用于显示的名称
     * @param mediaType 附件或导出产物的媒体类型
     * @param bytes 文件内容字节
     */
    public record Binary(String name, String mediaType, byte[] bytes) {
    }

    /**
     * 文章对外发布或链接分享的类型。
     */
    public enum DeliveryKind {
        // 发布为公开内容
        PUBLICATION,
        // 通过持有密钥的链接分享
        LINK
    }

    /**
     * 对外交付的修订更新方式。
     */
    public enum DeliveryMode {
        // 始终交付固定修订
        FIXED,
        // 在策略允许时跟随最新修订
        FOLLOW
    }

    /**
     * 选入对外交付的一篇文章及修订。
     *
     * @param articleId 文章标识
     * @param revisionNo 文章正文修订号
     * @param relationGeneration 文章成员关系的代次
     */
    public record ItemSelection(String articleId, long revisionNo, Long relationGeneration) {
        public ItemSelection {
            ArticleContracts.resourceId(articleId);
            ArticleContracts.version(revisionNo);
            if (revisionNo == 0 || relationGeneration != null && relationGeneration < 0) {
                throw new IllegalArgumentException("invalid delivery item");
            }
        }
    }

    /**
     * 一次公开发布或链接分享的配置和状态。
     *
     * @param id 当前记录的标识
     * @param source 原始文章、引用资料或交付资源
     * @param kind 记录、请求或结果的类型
     * @param mode 本次操作采用的处理方式
     * @param state 当前处理状态
     * @param version 当前记录的版本
     * @param contentGeneration 读者可见内容的交付代次
     * @param expiresAt 到期时间
     * @param label 用于显示的标签
     * @param updatedAt 最近更新时间
     * @param updateState 交付条目的更新状态
     * @param items 本页或本次操作包含的条目
     * @param hasUnpublishedChanges 是否存在尚未进入交付的正式修订
     * @param allowCopy 是否允许登录读者另存当前单篇公开快照
     */
    public record Delivery(String id, ArticleOrganization.Container source, DeliveryKind kind, DeliveryMode mode,
                           String state, long version, long contentGeneration, Instant expiresAt, String label,
                           Instant updatedAt, String updateState, List<DeliveredItemStatus> items,
                           boolean hasUnpublishedChanges, boolean allowCopy) {
        public Delivery(String id, ArticleOrganization.Container source, DeliveryKind kind, DeliveryMode mode,
                        String state, long version, long contentGeneration, Instant expiresAt, String label,
                        Instant updatedAt, String updateState) {
            this(id, source, kind, mode, state, version, contentGeneration, expiresAt, label, updatedAt, updateState,
                    List.of(), false, false);
        }
    }

    /**
     * 交付中一篇文章的修订及更新状态。
     *
     * @param articleId 文章标识
     * @param revisionNo 文章正文修订号
     * @param title 文章标题或目标副本标题
     * @param deliverable 该条目当前是否可以交付
     */
    public record DeliveredItemStatus(String articleId, long revisionNo, String title, boolean deliverable) {
    }

    /**
     * 读者通过交付入口可见的固定文章内容。
     *
     * @param articleId 文章标识
     * @param revisionNo 文章正文修订号
     * @param title 文章标题或目标副本标题
     * @param author 作者标识或显示名称
     * @param canonicalJson 规范化后的正文 JSON
     * @param attachments 正文关联的附件或交付附件标识
     */
    public record DeliveredArticle(String articleId, long revisionNo, String title, String author,
                                   String canonicalJson, List<String> attachments) {
    }

    /**
     * 一次交付的可见内容和交付版本。
     *
     * @param id 当前记录的标识
     * @param contentGeneration 读者可见内容的交付代次
     * @param items 本页或本次操作包含的条目
     * @param allowCopy 是否允许登录读者另存当前单篇公开快照
     */
    public record DeliveryContent(String id, long contentGeneration, List<DeliveredArticle> items, boolean allowCopy) {
    }

    public record ImportedArticle(String path, String articleId) {
    }

    public record ImportedFolder(String path, String folderId) {
    }

    public record ImportBatch(List<ImportedArticle> articles,
                              @JsonInclude(JsonInclude.Include.NON_EMPTY)
                              List<ImportedFolder> folders) {
        public ImportBatch {
            folders = folders == null ? List.of() : List.copyOf(folders);
        }

        public ImportBatch(List<ImportedArticle> articles) {
            this(articles, List.of());
        }
    }

    /**
     * 文章导出的文件格式。
     */
    public enum ExportFormat {
        // 导出规范化 JSON
        JSON,
        // 导出纯文本
        TEXT,
        // 导出 Markdown
        MARKDOWN,
        // 导出正文和附件组成的 ZIP 包
        ZIP
    }

    /**
     * 导出任务和产物的状态。
     *
     * @param id 当前记录的标识
     * @param target 本次操作的目标文章或资源
     * @param revisionNo 文章正文修订号
     * @param format 输入、输出或导出的格式
     * @param state 当前处理状态
     */
    public record Export(String id, Target target, long revisionNo, ExportFormat format, String state) {
    }
}
