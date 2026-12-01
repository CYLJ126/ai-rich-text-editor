package com.arte.app.platform.workspace;

import com.arte.core.pojo.platform.Scope;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * 读取目录展示使用的默认工作空间偏好。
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
}
