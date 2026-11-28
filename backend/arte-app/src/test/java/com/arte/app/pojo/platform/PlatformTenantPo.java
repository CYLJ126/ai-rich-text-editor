package com.arte.app.pojo.platform;

import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

/**
 * 平台租户：个人或组织的治理与资源隔离边界。
 * 数据库实体，不继承旧 BaseDto；不承担授权或对外接口职责。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:28 ✾
 */
@Data

public class PlatformTenantPo implements Serializable {

    @Serial
    private static final long serialVersionUID = 5338729906901429082L;
    /**
     * 租户唯一 ID。
     */

    private String id;

    /**
     * 租户显示名称。
     */

    private String name;

    /**
     * 租户类型：0 个人，1 组织。
     */

    private TenantTypeEnum type;

    /**
     * 个人租户关联的稳定主体 ID；组织租户为空，每个主体最多一个个人租户。
     */

    private String personalSubjectId;

    /**
     * 租户状态：0 正常，1 停用，2 关闭处理中。
     */

    private TenantStateEnum state;

    /**
     * 创建人稳定主体 ID，仅用于审计，不代表资源归属或权限。
     */

    private String createdBy;

    /**
     * 乐观锁版本号，非负；更新时用于版本比较。
     */

    private Long version;

    /**
     * 租户授权变更代次，非负；用于使旧授权缓存失效。
     */

    private Long authEpoch;

    /**
     * 不可变创建时间，明确按 UTC 映射的 DATETIME(6)，精度为微秒。
     */

    private java.time.LocalDateTime createdAt;

    /**
     * 非递减更新时间，明确按 UTC 映射的 DATETIME(6)，允许同一微秒内版本递增。
     */

    private java.time.LocalDateTime updatedAt;
}
