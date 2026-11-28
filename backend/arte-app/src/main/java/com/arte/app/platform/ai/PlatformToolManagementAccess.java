package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.spi.auth.ToolManagementAccess;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.util.Set;

/** 宿主工具管理及连接授权。同步对照流程须提供自己的事务许可。 */
public interface PlatformToolManagementAccess extends ToolManagementAccess {

    Mono<Void> authorizeConnectionUse(ExecutionContext context);

    default Mono<Permit> authorizeUse(ExecutionContext context) {
        return Mono.error(PlatformToolManagementAccess::denied);
    }

    default void requireUseInCurrentTransaction(ExecutionContext context, Set<String> scopes) {
        throw denied();
    }

    default void requireApprovalReadInCurrentTransaction(ExecutionContext context, boolean independent) {
        throw denied();
    }

    default void requireConfirmationInCurrentTransaction(ExecutionContext context, Set<String> scopes) {
        throw denied();
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Tool management access denied");
    }
}
