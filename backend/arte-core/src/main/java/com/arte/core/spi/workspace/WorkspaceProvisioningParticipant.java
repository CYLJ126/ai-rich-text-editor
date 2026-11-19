package com.arte.core.spi.workspace;

import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import reactor.core.publisher.Mono;

/**
 * 新空间插入完整公共关联后，在创建事务中准备业务默认配置；失败回滚整个创建命令。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/13 17:22 ✾
 */
public interface WorkspaceProvisioningParticipant {

    void provision(TrustedActor actor, Scope scope, String operationId);

    /** 响应式创建事务调用此入口。实现使用同库 R2DBC 并加入调用方事务。 */
    default Mono<Void> provisionReactive(TrustedActor actor, Scope scope, String operationId) {
        return Mono.error(new IllegalStateException("Workspace provisioning participant requires an R2DBC implementation"));
    }
}
