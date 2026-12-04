package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.tool.LocalToolCall;
import com.arte.ai.pojo.tool.ToolAdmissionInput;
import com.arte.ai.pojo.tool.ToolBindingResolution;
import com.arte.ai.pojo.tool.ToolExecutionSnapshot;
import com.arte.ai.pojo.tool.ToolExecutionPolicy;
import com.arte.ai.spi.auth.ToolAdmissionAccess;
import com.arte.ai.spi.auth.ToolExecutionAccess;
import com.arte.app.platform.ai.tool.ToolUsagePolicy;
import com.arte.app.platform.ai.tool.LocalTextTools;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.util.HashSet;

/**
 * 受理与实际执行的宿主授权：复用现有当前平台资格，再按完整受信契约核验免费策略与领域资源资格。
 * 不按 READ_ONLY 或空预算推断免费，不接受任意同名工具；提交及重放在原物理事务复核。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/19 11:18 ✾
 */
public final class PlatformToolExecutionAccess implements ToolAdmissionAccess, ToolExecutionAccess {
    private final PlatformToolManagementAccess platform;
    private final ToolUsagePolicy tools;

    private final PlatformPaidToolAccess paid;
    private R2dbcToolUseAuthorization reactive;

    public PlatformToolExecutionAccess(PlatformToolManagementAccess platform, ToolUsagePolicy tools) {
        this(platform, tools, null);
    }

    public PlatformToolExecutionAccess(PlatformToolManagementAccess platform, ToolUsagePolicy tools, PlatformPaidToolAccess paid) {
        this.paid = paid;
        this.platform = platform;
        this.tools = tools;
    }

    PlatformToolExecutionAccess reactive(R2dbcToolUseAuthorization authorization) {
        this.reactive = authorization;
        return this;
    }

    @Override
    public Mono<Permit> authorizeFreeReadOnly(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        if (binding.tool().tool().risk().sideEffect() != com.arte.ai.pojo.control.CapabilityDescriptor.SideEffect.READ_ONLY)
            return Mono.error(denied());
        return authorizeReviewed(input, context, binding);
    }

    private Mono<Permit> authorizeReviewed(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        return Mono.defer(() -> {
            verify(input, context, binding);
            if (reactive != null) {
                var tool = binding.tool().tool();
                return reactive.authorize(context, tool.definition(), tool.risk().requiredScopes()).map(scopes -> {
                    var allowed = new HashSet<>(context.authorization().scopes());
                    allowed.retainAll(scopes);
                    var authorization = context.authorization().restrictTo(allowed);
                    return new Permit() {
                        public ExecutionAuthorization authorization() { return authorization; }

                        public boolean supportsReactiveTransaction() { return true; }

                        public Mono<Void> requireInReactiveTransaction(ToolExecutionSnapshot actual) {
                            return Mono.defer(() -> {
                                verify(actual.input(), context, actual.binding());
                                var effective = actual.binding().tool().tool();
                                return reactive.require(context, effective.definition(), effective.risk().requiredScopes()).then();
                            });
                        }

                        public void requireInCurrentTransaction(ToolExecutionSnapshot actual) {
                            throw denied();
                        }
                    };
                });
            }
            return platform.authorizeUse(context).map(permit -> {
                tools.requireResource(input, context, binding);
                var scopes = new HashSet<>(context.authorization().scopes());
                scopes.retainAll(permit.executionScopes());
                if (!scopes.containsAll(binding.tool().tool().risk().requiredScopes())) throw denied();
                var authorization = context.authorization().restrictTo(scopes);
                return new Permit() {
                    public ExecutionAuthorization authorization() {
                        return authorization;
                    }

                    public void requireInCurrentTransaction(ToolExecutionSnapshot actual) {
                        verify(actual.input(), context, actual.binding());
                        permit.requireInCurrentTransaction(actual.binding().tool().tool().risk().requiredScopes());
                        tools.requireResource(actual.input(), context, actual.binding());
                    }
                };
            });
        });
    }

    @Override
    public Mono<Permit> authorizeFreeWrite(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        if (binding.tool().tool().risk().sideEffect() != com.arte.ai.pojo.control.CapabilityDescriptor.SideEffect.RESOURCE_WRITE)
            return Mono.error(denied());
        return authorizeReviewed(input, context, binding);
    }

    @Override
    public Mono<ExecutionAuthorization> authorize(LocalToolCall call) {
        var request = call.call().request();
        var input = new ToolAdmissionInput(call.binding().definition().id(), request.input().arguments(),
                request.options().requestedTimeout(), request.options().maxAttempts(), request.options().maxOutputBytes());
        return authorizeFree(input, call.call().runtime().execution(), call.binding()).map(Permit::authorization);
    }

    @Override
    public Mono<ExecutionAuthorization> authorizeRemote(com.arte.ai.pojo.tool.RemoteToolCall call) {
        var request = call.call().request();
        var input = new ToolAdmissionInput(call.binding().definition().id(), request.input().arguments(),
                request.options().requestedTimeout(), request.options().maxAttempts(), request.options().maxOutputBytes());
        return authorizeFreeReadOnly(input, call.call().runtime().execution(), call.binding()).map(Permit::authorization);
    }

    @Override
    public Mono<Permit> authorizeCharged(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        return paid == null || McpToolAuthorization.delegated(context) ? Mono.error(denied()) : paid.authorize(input, context, binding);
    }

    @Override
    public boolean supportsReactiveCharge(ExecutionContext context) {
        return paid != null && paid.supportsReactiveCharge(context);
    }

    @Override
    public Mono<ExecutionAuthorization> authorizeCharged(com.arte.ai.pojo.tool.ToolExecutionCall call) {
        var request = call.call().request();
        var input = new ToolAdmissionInput(call.binding().definition().id(), request.input().arguments(), request.options().requestedTimeout(),
                request.options().maxAttempts(), request.options().maxOutputBytes(), request.context().budgetRef());
        return authorizeCharged(input, call.call().runtime().execution(), call.binding()).map(Permit::authorization);
    }

    private void verify(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
        if (context.budgetRef() != null || !binding.owner().equals(ExecutionOwners.from(context)))
            throw denied();
        if (McpToolAuthorization.delegated(context) && (reactive == null || !LocalTextTools.TOOL.equals(binding.tool().tool().definition())
                || binding.effectivePolicy().approvalMode() != ToolExecutionPolicy.ApprovalMode.NONE
                || binding.tool().tool().price() != null)) {
            throw denied();
        }
        tools.requireFree(input, binding);
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Current local tool execution access denied");
    }
}
