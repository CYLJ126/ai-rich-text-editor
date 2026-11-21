package com.arte.core.enums.workspace;

import com.arte.core.enums.MyEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import lombok.Getter;

/**
 * 租户状态
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/09 14:25 ✾
 */
@Getter
public enum TenantStateEnum implements MyEnum<Integer> {
    ACTIVE(0, "正常"),
    SUSPENDED(1, "停用"),
    CLOSING(2, "关闭处理中");

    @EnumValue
    private final Integer value;
    private final String description;

    TenantStateEnum(int value, String description) {
        this.value = value;
        this.description = description;
    }

}
