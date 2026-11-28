package com.arte.app.pojo.platform;

import lombok.Data;

/**
 * 平台租户策略：租户内空间和资源行为的策略上限。
 * 数据库实体，不继承旧 BaseDto；不承担授权或对外接口职责。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:28 ✾
 */
@Data

public class PlatformTenantPolicyPo implements java.io.Serializable {
    @java.io.Serial
    private static final long serialVersionUID = 1L;

    /**
     * 所属租户 ID。
     */

    private String tenantId;

    /**
     * 租户策略规则 JSON，使用固定版本结构，不包含可执行脚本或 Java 类型名。
     */

    private String rules;

    /**
     * 是否允许普通租户成员创建工作空间，仍须通过成员资格和基础授权检查。
     */

    private Boolean membersMayCreateWorkspace;

    /**
     * 策略 JSON 结构版本，正整数；不支持的版本拒绝处理。
     */

    private Integer policySchemaVersion;

    /**
     * 治理角色预设版本，正整数；不支持的版本拒绝处理。
     */

    private Integer rolePresetVersion;

    /**
     * 乐观锁版本号，非负；更新时用于版本比较。
     */

    private Long version;

    /**
     * 创建时采用的个人模板版本；旧政策／组织政策为空，治理更新保留此来源。
     */

    private Long personalTemplateVersion;
}
