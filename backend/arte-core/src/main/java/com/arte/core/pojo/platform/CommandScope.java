package com.arte.core.pojo.platform;

import com.arte.core.utils.platform.PlatformChecks;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 命令身份范围
 * <p>
 * 命令身份范围，支持个人级、租户级、空间级命令。
 * 双空为个人级命令；仅租户为空间外租户命令。全局 RBAC 失效事件使用显式命名空间。
 * 存储须编码明确范围，不能以 SQL NULL 绕过唯一约束。
 *
 *
 * @param tenantId    租户 ID，可选
 * @param workspaceId 工作空间 ID，可选，但有空间就必须有租户
 * @param namespace   全局 RBAC 失效事件的命名空间
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/09 14:25 ✾
 */
public record CommandScope(String tenantId, String workspaceId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String namespace) {

    public static final CommandScope GLOBAL_RBAC = new CommandScope(null, null, "GLOBAL_RBAC");

    public CommandScope(String tenantId, String workspaceId) {
        this(tenantId, workspaceId, null);
    }

    public CommandScope {
        if (tenantId != null) PlatformChecks.id(tenantId, "tenantId");
        if (workspaceId != null) PlatformChecks.id(workspaceId, "workspaceId");
        PlatformChecks.require(workspaceId == null || tenantId != null, "workspace requires tenant");
        PlatformChecks.require(namespace == null || ("GLOBAL_RBAC".equals(namespace) && tenantId == null && workspaceId == null),
                "Invalid command scope namespace");
    }
}
