package com.arte.core.enums.platform;

import com.arte.core.enums.MyEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 公共体系错误
 * <p>
 * HTTP 映射由 app 完成。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/09 14:25 ✾
 */
@Getter
public enum PlatformErrorCodeEnum implements MyEnum<Integer> {
    INVALID_ARGUMENT(100, "参数无效"),
    UNKNOWN_ACTION(101, "动作未登记"),
    UNAUTHENTICATED(102, "未认证"),
    ACCESS_DENIED(103, "权限不足"),
    POLICY_DENIED(104, "政策禁止"),
    NOT_FOUND(105, "不存在或不可见"),
    VERSION_CONFLICT(106, "版本冲突"),
    MEMBER_ROLE_CONFLICT(107, "成员角色冲突"),
    OWNER_TRANSFER_REQUIRED(108, "请先交接负责人"),
    IDEMPOTENCY_CONFLICT(109, "操作键冲突"),
    SPACE_READ_ONLY(110, "空间只读"),
    SPACE_CLOSING(111, "空间关闭处理中"),
    CAPABILITY_NOT_ENABLED(112, "能力尚未开放"),
    AUTHORITY_UNAVAILABLE(113, "无法确认当前授权"),
    IDENTITY_CONFLICT(114, "稳定身份关联冲突"),
    TENANT_INACTIVE(115, "租户已停用或关闭中"),
    CURSOR_EXPIRED(116, "空间目录游标已过期，请刷新目录"),
    INVITATION_PENDING(117, "已有有效邀请，请等待处理或撤销后重新邀请"),
    ALREADY_MEMBER(118, "该账号已是成员，请使用角色管理调整权限"),
    TAG_NAME_CONFLICT(119, "该工作空间已使用此标签名称"),
    TAG_HAS_ACTIVE_CHILDREN(120, "请先移动或归档仍活跃的子标签"),
    TAG_INVALID_PARENT(121, "标签无法移动到自身或其子节点下"),
    TAG_ARCHIVED(122, "标签已归档，请重新选择");

    @EnumValue
    private final Integer value;
    private final String description;

    PlatformErrorCodeEnum(int value, String description) {
        this.value = value;
        this.description = description;
    }

}
