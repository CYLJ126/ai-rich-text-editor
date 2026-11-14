package com.arte.article.contract;

import com.arte.core.enums.MyEnum;
import com.baomidou.mybatisplus.annotation.IEnum;
import lombok.Getter;

/**
 * 文章对外错误
 * <p>
 * 不可见资源使用 NOT_FOUND，错误详情不携带私有内容或内部异常。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public enum ArticleErrorCode implements IEnum<String>, MyEnum<String> {

    // 资源不存在或对当前用户不可见
    NOT_FOUND(404, "资源不存在或不可见"),
    // 当前身份缺少所需权限
    ACCESS_DENIED(403, "权限不足"),
    // 空间交付规则需要先配置租户上限
    TENANT_DELIVERY_POLICY_REQUIRED(403, "先切换到租户上限，进行租户政策设置"),
    // 空间交付规则超出当前租户交付政策允许的范围
    DELIVERY_POLICY_EXCEEDS_TENANT(403, "空间交付政策超出租户上限，请先检查对应的租户政策或调低空间设置"),
    // 正式文章版本已变化
    VERSION_CONFLICT(409, "文章版本冲突"),
    // 私有草稿版本已变化
    DRAFT_CONFLICT(409, "草稿版本冲突"),
    // 原操作键已绑定其他请求内容
    IDEMPOTENCY_CONFLICT(409, "操作键冲突"),
    // 正文不符合文章结构约束
    INVALID_DOCUMENT(422, "文章正文无效"),
    // 原选区或正文节点已失效
    STALE_ANCHOR(409, "编辑锚点已失效"),
    // 固定来源与操作基准不一致
    SOURCE_CHANGED(409, "来源内容已变化"),
    // 当前无法读取固定来源
    SOURCE_UNAVAILABLE(403, "来源不可用"),
    // 来源策略禁止保存或传播该结果
    PROPAGATION_DENIED(403, "来源政策禁止传播"),
    // 此修订通过内容审阅后才能公开发布
    REVIEW_REQUIRED(409, "该修订须通过内容审阅后才能公开发布"),
    // 所需文章能力尚未启用或就绪
    CAPABILITY_NOT_READY(503, "文章能力尚未就绪"),
    // 检索索引尚未就绪
    INDEX_NOT_READY(503, "文章索引尚未就绪"),
    // 请求超出文章限制
    LIMIT_EXCEEDED(422, "超出文章限制"),
    // 服务当前繁忙
    OVERLOADED(429, "服务繁忙，请稍后重试"),
    // 原 AI 操作已过期，需重新确认
    AI_OPERATION_EXPIRED(409, "原操作已到期，请重新确认后发起"),
    // 完整的 AI 提案尚不可用
    AI_PROPOSAL_NOT_READY(409, "完整结果尚不可用"),
    // 原操作是否完成仍待核对
    OPERATION_PENDING(202, "操作结果待确认"),
    // 当前无法核验授权事实
    AUTHORITY_UNAVAILABLE(503, "无法确认当前授权");

    private final int httpStatus;
    @Getter
    private final String description;

    ArticleErrorCode(int httpStatus, String description) {
        this.httpStatus = httpStatus;
        this.description = description;
    }

    @Override
    public String getValue() {
        return name();
    }

    public int httpStatus() {
        return httpStatus;
    }
}
