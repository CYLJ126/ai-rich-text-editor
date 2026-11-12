package com.arte.article.contract;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 文章知识治理的固定版本、命令和可见视图。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 17:50 ✾
 */
public final class ArticleGovernance {

    public static final String CHANGE_SCHEMA = "article:governance-change:v1";

    private ArticleGovernance() {
    }

    /**
     * 治理操作返回的对象标识和版本。
     *
     * @param id      当前记录的标识
     * @param version 当前记录的版本
     */
    public record Changed(String id, long version) {
    }

    /**
     * 固定到具体修订和可选节点的文章引用。
     *
     * @param target     本次操作的目标文章或资源
     * @param revisionNo 文章正文修订号
     * @param nodeId     正文中稳定的节点标识
     */
    public record Fixed(Target target, long revisionNo, String nodeId) {
        public Fixed {
            Objects.requireNonNull(target);
            ArticleContracts.version(revisionNo);
            if (revisionNo < 1) {
                throw new IllegalArgumentException("Revision required");
            }
            if (nodeId != null) {
                ArticleContracts.resourceId(nodeId);
            }
        }
    }

    /**
     * 可从固定修订创建文章的模板。
     *
     * @param id 当前记录的标识
     * @param source 原始文章、引用资料或交付资源
     * @param name 用于显示的名称
     * @param active 当前是否启用
     * @param version 当前记录的版本
     */
    public record Template(String id, Fixed source, String name, boolean active, long version) {
    }

    /**
     * 将固定文章修订登记为模板的请求。
     *
     * @param source 原始文章、引用资料或交付资源
     * @param name 用于显示的名称
     */
    public record CreateTemplate(Fixed source, String name) {
    }

    /**
     * 用指定模板版本创建私有文章的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     * @param version 当前记录的版本
     * @param title 文章标题或目标副本标题
     */
    public record UseTemplate(Scope scope, String id, long version, String title) {
    }

    /**
     * 停用指定模板版本的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     * @param version 当前记录的版本
     */
    public record DisableTemplate(Scope scope, String id, long version) {
    }

    /**
     * 两篇文章或节点之间的引用。
     *
     * @param id 当前记录的标识
     * @param article 保存引用的文章及其固定节点
     * @param source 原始文章、引用资料或交付资源
     * @param createdAt 创建时间
     */
    public record Link(String id, Fixed article, Fixed source, Instant createdAt) {
    }

    /**
     * 建立固定文章引用的请求。
     *
     * @param article 建立引用的文章及其固定节点
     * @param source 原始文章、引用资料或交付资源
     */
    public record CreateLink(Fixed article, Fixed source) {
    }

    /**
     * 引用所指内容当前的可用状态。
     */
    public enum LinkState {
        // 来源仍对应当前修订
        CURRENT,
        // 来源已有后续修订
        SOURCE_UPDATED,
        // 原节点在当前来源中不可用
        ANCHOR_UNAVAILABLE,
        // 当前无法访问该来源
        UNAVAILABLE
    }

    /**
     * 当前用户可见的引用或反链。
     *
     * @param id 当前记录的标识
     * @param article 建立引用的文章及其固定节点
     * @param source 原始文章、引用资料或交付资源
     * @param otherTitle 当前用户有权查看的对端文章标题
     * @param state 当前处理状态
     */
    public record LinkView(String id, Fixed article, Fixed source, String otherTitle, LinkState state) {
    }

    /**
     * 一篇文章的出站引用和入站反链。
     *
     * @param outgoing 当前文章保存的出站引用
     * @param incoming 其他文章指向当前文章的可见引用
     */
    public record Links(List<LinkView> outgoing, List<LinkView> incoming) {
    }

    /**
     * 固定修订的审阅状态。
     */
    public enum ReviewState {
        // 已发起，等待审阅
        REQUESTED,
        // 审阅人要求修改
        CHANGES_REQUESTED,
        // 固定修订已获批准
        APPROVED,
        // 审阅已取消
        CANCELLED
    }

    /**
     * 处理文章审阅时可执行的操作。
     */
    public enum ReviewAction {
        // 给审阅添加意见
        COMMENT,
        // 退回并要求修改
        REQUEST_CHANGES,
        // 批准当前审阅修订
        APPROVE,
        // 取消审阅任务
        CANCEL,
        // 更换当前审阅人
        REASSIGN
    }

    /**
     * 分配给指定人员的固定版本审阅。
     *
     * @param id 当前记录的标识
     * @param fixed 固定文章修订及其可选节点
     * @param requester 审阅或访问申请的发起人
     * @param reviewer 当前负责审阅的主体
     * @param instruction 用户为本次任务提供的要求
     * @param state 当前处理状态
     * @param version 当前记录的版本
     * @param updatedAt 最近更新时间
     */
    public record Review(String id, Fixed fixed, String requester, String reviewer, String instruction,
                         ReviewState state, long version, Instant updatedAt) {
    }

    /**
     * 审阅中的一条意见。
     *
     * @param id 当前记录的标识
     * @param author 作者标识或显示名称
     * @param body 提交或返回的正文、评论或通知内容
     * @param createdAt 创建时间
     */
    public record ReviewNote(String id, String author, String body, Instant createdAt) {
    }

    /**
     * 审阅记录及其当前可用性。
     *
     * @param review 固定修订的审阅记录
     * @param currentRevision 审阅目标是否仍为当前正式修订
     * @param reviewerAvailable 当前审阅人是否仍满足资格
     * @param notes 审阅中已提交的意见
     */
    public record ReviewView(Review review, boolean currentRevision, boolean reviewerAvailable,
                             List<ReviewNote> notes) {
    }

    /**
     * 为固定文章修订发起审阅的请求。
     *
     * @param fixed 固定文章修订及其可选节点
     * @param reviewer 当前负责审阅的主体
     * @param instruction 用户为本次任务提供的要求
     */
    public record RequestReview(Fixed fixed, String reviewer, String instruction) {
    }

    /**
     * 更新审阅状态或提交意见的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param id 当前记录的标识
     * @param version 当前记录的版本
     * @param action 本次执行的动作
     * @param reviewer 当前负责审阅的主体
     * @param note 本次操作附带的说明
     */
    public record UpdateReview(Target target, String id, long version, ReviewAction action, String reviewer,
                               String note) {
    }

    /**
     * 文章内容的验证与复查状态。
     */
    public enum MaintenanceState {
        // 尚未确认验证
        UNVERIFIED,
        // 当前验证仍有效
        VERIFIED,
        // 正文或来源有变化，需要复查
        NEEDS_UPDATE,
        // 已经超过计划复查时间
        EXPIRED
    }

    /**
     * 文章的责任人和复查计划。
     *
     * @param target 本次操作的目标文章或资源
     * @param owner 维护责任人或记录所属主体
     * @param applicability 正文适用范围
     * @param verifiedRevision 已经验证的正式修订号
     * @param verifiedAt 最近一次确认验证的时间
     * @param dueAt 计划复查时间
     * @param version 当前记录的版本
     */
    public record Maintenance(Target target, String owner, String applicability, Long verifiedRevision,
                              Instant verifiedAt, Instant dueAt, long version) {
    }

    /**
     * 维护计划及其当前时效。
     *
     * @param plan 已固定的编辑、调用或维护计划
     * @param state 当前处理状态
     * @param sourceChanged 固定来源是否已有更新
     */
    public record MaintenanceView(Maintenance plan, MaintenanceState state, boolean sourceChanged) {
    }

    /**
     * 更新文章维护计划的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param version 当前记录的版本
     * @param owner 维护责任人或记录所属主体
     * @param applicability 正文适用范围
     * @param dueAt 计划复查时间
     * @param verifyRevision 本次确认验证的正式修订号
     */
    public record ChangeMaintenance(Target target, long version, String owner, String applicability, Instant dueAt,
                                    Long verifyRevision) {
    }

    /**
     * 触发文章站内通知的事件类型。
     */
    public enum NoticeKind {
        // 通知接收人参与审阅
        REVIEW_REQUEST,
        // 通知审阅意见或状态已变化
        REVIEW_UPDATE,
        // 通知接收人接替审阅
        REVIEW_REASSIGNED,
        // 提醒责任人到期复查
        MAINTENANCE_DUE,
        // 提示固定来源已发生变化
        SOURCE_CHANGED,
        // 通知被评论提及的用户
        MENTION,
        // 通知原评论的用户收到回复
        COMMENT_REPLY,
        // 向文章管理者通知访问申请
        ACCESS_REQUEST
    }

    /**
     * 发送给指定用户的文章站内通知。
     *
     * @param id 当前记录的标识
     * @param scope 所属租户和工作空间
     * @param recipient 接收共享或通知的主体
     * @param articleId 文章标识
     * @param kind 记录、请求或结果的类型
     * @param referenceId 通知或操作所关联的记录标识
     * @param createdAt 创建时间
     * @param readAt 用户标记通知为已读的时间
     */
    public record Notice(String id, Scope scope, String recipient, String articleId, NoticeKind kind,
                         String referenceId, Instant createdAt, Instant readAt) {
    }

    /**
     * 用户可查看的站内通知。
     *
     * @param id 当前记录的标识
     * @param target 本次操作的目标文章或资源
     * @param title 当前用户可读的关联文章标题
     * @param kind 记录、请求或结果的类型
     * @param referenceId 通知或操作所关联的记录标识
     * @param createdAt 创建时间
     * @param readAt 用户标记通知为已读的时间
     */
    public record NoticeView(String id, Target target, String title, NoticeKind kind, String referenceId,
                             Instant createdAt, Instant readAt) {
    }

    /**
     * 标记一条通知为已读的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     */
    public record MarkRead(Scope scope, String id) {
    }

    /**
     * 用户在当前空间保存的写作偏好。
     *
     * @param enabled 当前是否启用
     * @param tone 偏好的写作语气
     * @param language 偏好的写作语言
     * @param length 偏好的写作篇幅
     * @param terminology 写作时应采用的术语
     * @param preserve 改写时需要保留的内容
     * @param muted 是否关闭当前空间的文章通知
     */
    public record Profile(boolean enabled, String tone, String language, String length, String terminology,
                          String preserve, boolean muted) {
    }

    /**
     * 空间统一术语、敏感提示和发布审阅要求。
     *
     * @param enabled 当前是否启用
     * @param terminology 写作时应采用的术语
     * @param preserve 改写时需要保留的内容
     * @param sensitivityNotice 空间设置的敏感内容提示
     * @param requireApprovedPublicRevision 公开发布前是否必须审阅通过固定修订
     */
    public record WorkspaceTerms(boolean enabled, String terminology, String preserve, String sensitivityNotice,
                                 boolean requireApprovedPublicRevision) {
    }

    /**
     * 个人写作偏好与空间规则的当前设置。
     *
     * @param personalVersion 个人写作偏好版本
     * @param personal 当前用户的个人设置或阅读状态
     * @param termsVersion 空间写作规则版本
     * @param terms 当前空间使用的术语及写作规则
     * @param canManageTerms 当前用户是否可管理空间写作规则
     */
    public record WritingSettings(long personalVersion, Profile personal, long termsVersion, WorkspaceTerms terms,
                                  boolean canManageTerms) {
    }

    /**
     * 保存个人写作偏好的请求。
     *
     * @param scope 所属租户和工作空间
     * @param version 当前记录的版本
     * @param profile 当前用户的写作偏好
     */
    public record ChangeProfile(Scope scope, long version, Profile profile) {
    }

    /**
     * 更新空间术语和发布审阅规则的请求。
     *
     * @param scope 所属租户和工作空间
     * @param version 当前记录的版本
     * @param terms 当前空间使用的术语及写作规则
     */
    public record ChangeTerms(Scope scope, long version, WorkspaceTerms terms) {
    }

    /**
     * 向文章管理者提出访问申请的请求。
     *
     * @param scope 所属租户和工作空间
     * @param articleId 文章标识
     */
    public record AccessApplication(Scope scope, String articleId) {
    }
}
