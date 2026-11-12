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

    NOT_FOUND(404, "资源不存在或不可见"),
    ACCESS_DENIED(403, "权限不足"),
    VERSION_CONFLICT(409, "文章版本冲突"),
    DRAFT_CONFLICT(409, "草稿版本冲突"),
    IDEMPOTENCY_CONFLICT(409, "操作键冲突"),
    INVALID_DOCUMENT(422, "文章正文无效"),
    STALE_ANCHOR(409, "编辑锚点已失效"),
    SOURCE_CHANGED(409, "来源内容已变化"),
    SOURCE_UNAVAILABLE(403, "来源不可用"),
    PROPAGATION_DENIED(403, "来源政策禁止传播"),
    REVIEW_REQUIRED(409, "该修订须通过内容审阅后才能公开发布"),
    CAPABILITY_NOT_READY(503, "文章能力尚未就绪"),
    INDEX_NOT_READY(503, "文章索引尚未就绪"),
    LIMIT_EXCEEDED(422, "超出文章限制"),
    OVERLOADED(429, "服务繁忙，请稍后重试"),
    AI_OPERATION_EXPIRED(409, "原操作已到期，请重新确认后发起"),
    AI_PROPOSAL_NOT_READY(409, "完整结果尚不可用"),
    OPERATION_PENDING(202, "操作结果待确认"),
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
