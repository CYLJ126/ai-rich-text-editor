package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.spi.auth.ToolInvocationAccess;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;

/**
 * TOOL 历史及停止沿用当前公共身份、空间成员和 RBAC；不要求模型目录、预算或仍处于启用状态的工具。
 * AI 关闭阻止新调用，当前有读取／控制资格的本人仍能查询及收尾；取消在原写事务重验权限并持锁。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 20:47 ✾
 */
public final class PlatformToolInvocationAccess implements ToolInvocationAccess {

    private final Clock clock;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcCurrentOperations permissions;

    public PlatformToolInvocationAccess(PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                        R2dbcWorkspaceAccessStore workspaces, R2dbcCurrentOperations permissions, Clock clock) {
        this.clock = clock;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    @Override
    public Mono<Permit> authorize(Invocation invocation, ExecutionContext context, Operation operation) {
        return authorizeOwner(ExecutionOwners.from(invocation.request().context()), context, operation);
    }

    /**
     * 本人同空间历史的宿主规则只依赖完整 owner、当前账户、空间和 RBAC。
     * 每条记录先核对归属，再以一次原有门控取得本批公共资格；返回前下一批必须重新读取。
     * 不扩大到其他主体／空间，不缓存允许决定，也不提供取消用的写许可。
     */
    @Override
    public Mono<List<ReadPermit>> authorizeReadBatch(List<Invocation> invocations, ExecutionContext context) {
        var batch = List.copyOf(invocations);
        if (batch.size() > 100) return Mono.error(new IllegalArgumentException("Tool read batch exceeds limit"));
        var owner = ExecutionOwners.from(context);
        for (var invocation : batch)
            if (invocation.request().kind() != CapabilityDescriptor.Kind.TOOL
                    || !owner.equals(ExecutionOwners.from(invocation.request().context())))
                return Mono.error(denied());
        if (batch.isEmpty()) return Mono.just(List.of());
        return authorizeOwner(owner, context, Operation.READ).map(permit -> batch.stream()
                .map(invocation -> new ReadPermit(invocation.request().context().executionId(), permit.authorization())).toList());
    }

    /**
     * Run 停止复用本人的当前读取／控制资格，不构造伪 Invocation。
     */
    @Override
    public Mono<Permit> authorizeOwner(ExecutionOwner owner, ExecutionContext context, Operation operation) {
        return Mono.defer(() -> {
            var remaining = Duration.between(clock.instant(), context.deadline());
            if (remaining.isNegative() || remaining.isZero()) return Mono.error(denied());
            return transactions.required(() -> check(owner, context, operation)).<Permit>thenReturn(new Permit() {
                public ExecutionAuthorization authorization() {
                    return context.authorization();
                }

                public void requireInCurrentTransaction() {
                    throw denied();
                }

                public boolean supportsReactiveTransaction() {
                    return true;
                }

                public Mono<Void> requireInReactiveTransaction() {
                    return check(owner, context, operation);
                }
            }).timeout(remaining);
        });
    }

    private Mono<Void> check(ExecutionOwner owner, ExecutionContext context, Operation operation) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            var principal = context.authorization().principal();
            if (principal.kind() != ExecutionPrincipal.Kind.USER || !owner.equals(ExecutionOwners.from(context))
                    || !clock.instant().isBefore(context.deadline())) return Mono.error(denied());
            var scope = new Scope(owner.tenantId(), owner.workspaceId());
            return identities.requireCurrentExecutionPrincipal(principal)
                    .flatMap(current -> workspaces.currentSnapshot(current, scope))
                    .flatMap(workspace -> DefaultRolePermissions.workspace(WORKSPACE_READ, workspace) == AccessReasonEnum.ALLOWED
                            ? permissions.permitted(principal.subjectName(), List.of("admin", operation == Operation.READ ? "aiTool:list" : "aiTool:invoke"))
                            : Mono.error(denied()))
                    .<Void>flatMap(allowed -> allowed && clock.instant().isBefore(context.deadline()) ? Mono.empty() : Mono.error(denied()));
        })).onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE ? failure : denied());
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Tool invocation access denied");
    }
}
