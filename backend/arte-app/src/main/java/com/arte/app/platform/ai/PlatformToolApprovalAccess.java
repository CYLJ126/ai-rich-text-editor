package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.AiToolApprovalProperties;
import com.arte.ai.pojo.tool.ToolApproval;
import com.arte.ai.pojo.tool.ToolExecutionPolicy;
import com.arte.ai.pojo.tool.ToolExecutionSnapshot;
import com.arte.ai.spi.auth.ToolApprovalAccess;
import com.arte.app.platform.ai.tool.ToolUsagePolicy;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

import java.util.Set;

/**
 * 复用公共治理锁、当前稳定身份与既有工具资格；审批名单不授予角色，跨主体审批不替换执行身份。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 09:05 ✾
 */
public final class PlatformToolApprovalAccess implements ToolApprovalAccess {

    private final R2dbcToolUseAuthorization reactive;
    private final ToolUsagePolicy tools;
    private final AiToolApprovalProperties properties;

    PlatformToolApprovalAccess(R2dbcToolUseAuthorization reactive, ToolUsagePolicy tools, AiToolApprovalProperties properties) {
        this.reactive = reactive;
        this.tools = tools;
        this.properties = properties;
    }

    @Override
    public Mono<PlanPermit> authorizePlan(ToolExecutionSnapshot snapshot, ToolApproval.Plan plan, ExecutionContext requester) {
        return Mono.defer(() -> {
            validatePlan(snapshot, plan, requester);
            return reactive.checkApprovalPlan(requester, snapshot, plan).thenReturn(new PlanPermit() {
                public void requireInCurrentTransaction(ToolExecutionSnapshot actual, ToolApproval.Plan fixed) {
                    throw denied();
                }

                public boolean supportsReactiveTransaction() {
                    return true;
                }

                public Mono<Void> requireInReactiveTransaction(ToolExecutionSnapshot actual, ToolApproval.Plan fixed) {
                    return Mono.defer(() -> {
                        validatePlan(actual, fixed, requester);
                        return reactive.requireApprovalPlan(requester, actual, fixed);
                    });
                }
            });
        });
    }

    private void validatePlan(ToolExecutionSnapshot snapshot, ToolApproval.Plan plan, ExecutionContext current) {
        if (!properties.enabled() || !ExecutionOwners.from(current).equals(snapshot.binding().owner())) throw denied();
        plan.requireMatches(snapshot);
        tools.requireFree(snapshot.input(), snapshot.binding());
        if (plan.mode() == ToolExecutionPolicy.ApprovalMode.INDEPENDENT_APPROVAL && !configured(snapshot).containsAll(plan.approverSubjectIds()))
            throw denied();
    }

    @Override
    public Mono<Permit> authorize(ToolApproval approval, ToolExecutionSnapshot snapshot, ExecutionContext actor, boolean deciding) {
        return Mono.defer(() -> {
            boolean requester = checkActor(approval, snapshot, actor, deciding);
            return reactive.checkApproval(actor, requester, deciding, snapshot.binding().tool().tool().risk().requiredScopes())
                    .thenReturn(new Permit() {
                        public void requireInCurrentTransaction(ToolApproval actual, ToolExecutionSnapshot fixed) {
                            throw denied();
                        }

                        public boolean supportsReactiveTransaction() {
                            return true;
                        }

                        public Mono<Void> requireInReactiveTransaction(ToolApproval actual, ToolExecutionSnapshot fixed) {
                            return Mono.defer(() -> {
                                boolean current = checkActor(actual, fixed, actor, deciding);
                                return reactive.requireApproval(actor, current, deciding, fixed.binding().tool().tool().risk().requiredScopes());
                            });
                        }
                    });
        });
    }

    private boolean checkActor(ToolApproval approval, ToolExecutionSnapshot snapshot, ExecutionContext actor, boolean deciding) {
        if (!actor.authorization().tenantId().equals(approval.owner().tenantId()) || !actor.authorization().workspaceId().equals(approval.owner().workspaceId()))
            throw denied();
        tools.requireFree(snapshot.input(), snapshot.binding());
        String subject = actor.authorization().principal().subjectId();
        boolean requester = subject.equals(approval.owner().subjectId());
        if (requester) {
            if (deciding && approval.plan().mode() != ToolExecutionPolicy.ApprovalMode.REQUESTER_CONFIRMATION)
                throw denied();
        } else {
            if (approval.plan().mode() != ToolExecutionPolicy.ApprovalMode.INDEPENDENT_APPROVAL
                    || !approval.plan().approverSubjectIds().contains(subject) || !configured(snapshot).contains(subject))
                throw denied();
        }
        return requester;
    }

    private Set<String> configured(ToolExecutionSnapshot snapshot) {
        return properties.approvers().stream().filter(p -> p.tenantId().equals(snapshot.binding().owner().tenantId())
                        && p.workspaceId().equals(snapshot.binding().owner().workspaceId())).findFirst()
                .map(AiToolApprovalProperties.Approvers::subjectIds).orElse(Set.of());
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Current tool approval qualification denied");
    }
}
