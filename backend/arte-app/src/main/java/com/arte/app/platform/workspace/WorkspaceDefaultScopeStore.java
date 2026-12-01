package com.arte.app.platform.workspace;

import com.arte.core.pojo.platform.Scope;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 读取工作空间目录和展示授权使用的默认空间偏好。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/01 21:35 ✾
 */
public interface WorkspaceDefaultScopeStore {

    /**
     * 按已认证主体读取默认空间，沿用调用方的数据访问上下文。
     * 无偏好记录时返回空 Optional，存储异常由调用方处理。偏好本身不授予访问权限。
     */
    Mono<Optional<Scope>> findDefaultScope(String subjectId);

    /**
     * 在调用方的数据访问上下文中批量读取已确定主体的默认空间。
     * 无偏好记录的主体不出现在结果中，空输入直接返回空结果。偏好本身不授予访问权限。
     *
     * @param subjectIds 调用方从当前授权快照中确定的主体 ID
     * @return 以主体 ID 为键的默认工作空间范围
     */
    Mono<Map<String, Scope>> findDefaultScopes(List<String> subjectIds);
}
