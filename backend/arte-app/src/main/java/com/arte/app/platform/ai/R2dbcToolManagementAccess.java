package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 工具管理及调用的宿主授权适配器，统一核验当前账户、RBAC 操作、空间资格及 AI 开关。
 * 支持登录会话和可信执行上下文；初检返回的 Permit 在实际写入时仍须于原事务内重新授权。
 * 管理许可允许在 R2DBC 写事务中复核当前账户和空间资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 12:52 ✾
 */
public final class R2dbcToolManagementAccess implements PlatformToolManagementAccess {

    private final Clock clock;
    private final R2dbcToolUseAuthorization authorization;

    public R2dbcToolManagementAccess(R2dbcToolUseAuthorization authorization, Clock clock) {
        this.authorization = authorization;
        this.clock = clock;
    }

    /**
     * 捕获登录身份的必要字段，返回可按目标空间和操作重新检查当前资格的会话。
     */
    @Override
    public Session capture(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || !(authentication.getPrincipal() instanceof JwtUserDto(
                UserOnlineInfo online
        )))
            throw new org.springframework.security.authentication.AuthenticationCredentialsNotFoundException("Authenticated account required");
        // 只复制会话身份，不复制 token 中可能已过时的权限、角色或可变对象。
        var copy = new UserOnlineInfo().setId(online.getId()).setUserName(online.getUserName()).setAccountCreatedAt(online.getAccountCreatedAt());
        var captured = UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(copy), null, List.of());
        return (scope, operation) -> Mono.defer(() -> {
            var deadline = clock.instant().plus(Duration.ofSeconds(30));
            return authorization.checkReviewLogin(captured, scope, operation, deadline).map(value ->
                    new CurrentPermit(captured, value.getKey(), scope, operation, value.getValue(), deadline));
        });
    }

    @Override
    public Mono<Void> authorizeConnectionUse(ExecutionContext context) {
        return authorization.authorizeConnectionUse(context);
    }

    /**
     * 管理会话的初检结果及提交重验入口；保存原会话证据，不作为永久有效的授权凭证。
     */
    private final class CurrentPermit implements Permit {
        private final Authentication login;
        private final TrustedActor actor;
        private final Scope scope;
        private final Operation operation;
        private final Set<String> scopes;
        private final Instant deadline;

        /**
         * 保存本次管理操作的身份、范围、初检权限和重验期限。
         */
        private CurrentPermit(Authentication login, TrustedActor actor, Scope scope, Operation operation, Set<String> scopes, Instant deadline) {
            this.login = login;
            this.actor = actor;
            this.scope = scope;
            this.operation = operation;
            this.scopes = scopes;
            this.deadline = deadline;
        }

        /**
         * 返回初检核验的主体，供持久化门控使用。
         */
        public TrustedActor actor() {
            return actor;
        }

        /**
         * 组合租户、空间和主体，限定工具配置归属。
         */
        public ExecutionOwner owner() {
            return new ExecutionOwner(scope.tenantId(), scope.workspaceId(), actor.principal().subjectId());
        }

        /**
         * 返回本次已请求授权的管理操作。
         */
        public Operation operation() {
            return operation;
        }

        /**
         * 返回初检时允许的执行权限，不代替提交时复核。
         */
        public Set<String> executionScopes() {
            return scopes;
        }

        /**
         * 在调用方原写事务内重验会话、当前资格及本次要求的权限。
         */
        public void requireInCurrentTransaction(Set<String> requiredScopes) {
            throw denied();
        }

        @Override
        public Mono<Void> requireInReactiveTransaction(Set<String> requiredScopes) {
            return authorization.requireReviewLogin(login, scope, operation, deadline).doOnNext(value -> {
                if (!value.getKey().principal().equals(actor.principal()) || !value.getValue().containsAll(requiredScopes)) throw denied();
            }).then();
        }
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Tool management access denied");
    }
}
