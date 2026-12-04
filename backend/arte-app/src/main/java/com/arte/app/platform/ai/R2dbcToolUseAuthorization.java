package com.arte.app.platform.ai;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.pojo.tool.ToolApproval;
import com.arte.ai.pojo.tool.ToolExecutionSnapshot;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.app.platform.ai.tool.LocalWorkspaceTools;
import com.arte.app.platform.ai.tool.LocalTextTools;
import com.arte.app.platform.article.ArticleMcpGrants;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import static com.arte.core.constant.platform.PlatformActions.*;

/**
 * 在工具受理的物理事务中复核当前账户、空间 AI 开关、RBAC 和领域写权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:17 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class R2dbcToolUseAuthorization {
    private static final Set<String> EXECUTION_SCOPES = Set.of(AdmissionAuthorization.READ, AdmissionAuthorization.INVOKE);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcCurrentOperations operations;
    private final PlatformJson json;
    private final Clock clock;
    private final ObjectProvider<McpToolAuthorization> mcp;

    public R2dbcToolUseAuthorization(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      PlatformJson json, @Qualifier("aiClock") Clock clock) {
        this(database, transactions, identities, json, clock, null);
    }

    @Autowired
    public R2dbcToolUseAuthorization(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      PlatformJson json, @Qualifier("aiClock") Clock clock, ObjectProvider<McpToolAuthorization> mcp) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.json = json;
        this.clock = clock;
        this.mcp = mcp;
    }

    Mono<Set<String>> authorize(ExecutionContext context, DefinitionRef tool, Set<String> required) {
        return beforeDeadline(context, () -> require(context, tool, required));
    }

    Mono<Void> authorizeConnectionUse(ExecutionContext context) {
        return beforeDeadline(context, () -> require(context, false, Set.of(AdmissionAuthorization.INVOKE))).then();
    }

    Mono<Set<String>> require(ExecutionContext context, DefinitionRef tool, Set<String> required) {
        Mono<Set<String>> platform = require(context, LocalWorkspaceTools.TOOL.equals(tool), required);
        if (!McpToolAuthorization.delegated(context)) {
            return platform;
        }
        McpToolAuthorization authority = mcp == null ? null : mcp.getIfAvailable();
        if (authority == null || !LocalTextTools.TOOL.equals(tool)) {
            return Mono.error(denied());
        }
        return transactions.requireWritable().then(authority.require(context))
                .onErrorMap(ArticleMcpGrants.InvalidGrant.class, failure -> denied()).then(platform);
    }

    private Mono<Set<String>> require(ExecutionContext context, boolean workspaceWrite, Set<String> required) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            var authorization = context.authorization();
            var principal = authorization.principal();
            if (principal.kind() != ExecutionPrincipal.Kind.USER || !authorization.scopes().contains(AdmissionAuthorization.INVOKE)
                    || !authorization.scopes().containsAll(required) || !EXECUTION_SCOPES.containsAll(required)
                    || !clock.instant().isBefore(context.deadline())) return Mono.error(denied());
            var scope = new Scope(authorization.tenantId(), authorization.workspaceId());
            return identities.requireCurrentExecutionPrincipal(principal)
                    .flatMap(current -> workspaces.currentSnapshot(current, scope))
                    .flatMap(workspace -> {
                        if (DefaultRolePermissions.workspace(WORKSPACE_AI_USE, workspace) != AccessReasonEnum.ALLOWED
                                || workspaceWrite
                                && DefaultRolePermissions.workspace(WORKSPACE_UPDATE, workspace) != AccessReasonEnum.ALLOWED) {
                            return Mono.error(denied());
                        }
                        return operations.permitted(principal.subjectName(), List.of("admin", "aiTool:invoke"));
                    }).flatMap(allowed -> allowed ? enabled(scope) : Mono.error(denied()))
                    .flatMap(enabled -> enabled && clock.instant().isBefore(context.deadline()) ? Mono.just(EXECUTION_SCOPES) : Mono.error(denied()));
        })).onErrorMap(PlatformException.class, R2dbcToolUseAuthorization::mapDenial);
    }

    Mono<Void> requireApproval(ExecutionContext context, boolean requester, boolean deciding, Set<String> required) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            var authorization = context.authorization();
            var principal = authorization.principal();
            boolean confirmation = requester && deciding;
            if (principal.kind() != ExecutionPrincipal.Kind.USER || !clock.instant().isBefore(context.deadline())
                    || confirmation && !EXECUTION_SCOPES.containsAll(required)) return Mono.error(denied());
            var scope = new Scope(authorization.tenantId(), authorization.workspaceId());
            var action = confirmation ? WORKSPACE_AI_USE : WORKSPACE_READ;
            var menu = !requester ? List.of("aiTool:approve") : List.of("admin", confirmation ? "aiTool:invoke" : "aiTool:list");
            return identities.requireCurrentExecutionPrincipal(principal)
                    .flatMap(current -> workspaces.currentSnapshot(current, scope))
                    .flatMap(workspace -> DefaultRolePermissions.workspace(action, workspace) == AccessReasonEnum.ALLOWED
                            ? operations.permitted(principal.subjectName(), menu) : Mono.error(denied()))
                    .flatMap(allowed -> allowed ? enabled(scope) : Mono.error(denied()))
                    .flatMap(enabled -> (enabled || requester && !deciding) && clock.instant().isBefore(context.deadline())
                            ? Mono.<Void>empty() : Mono.error(denied()));
        })).onErrorMap(PlatformException.class, R2dbcToolUseAuthorization::mapDenial);
    }

    Mono<Void> checkApproval(ExecutionContext context, boolean requester, boolean deciding, Set<String> required) {
        return beforeDeadline(context, () -> requireApproval(context, requester, deciding, required));
    }

    Mono<Map.Entry<TrustedActor, Set<String>>> checkReviewLogin(Authentication login, Scope scope,
                                                               ToolManagementAccess.Operation operation, Instant deadline) {
        return beforeDeadline(deadline, () -> requireReviewLogin(login, scope, operation, deadline));
    }

    Mono<Map.Entry<TrustedActor, Set<String>>> requireReviewLogin(Authentication login, Scope scope,
                                                                 ToolManagementAccess.Operation operation, Instant deadline) {
        boolean reconcile = operation == ToolManagementAccess.Operation.RECONCILE;
        boolean manage = operation == ToolManagementAccess.Operation.MANAGE;
        boolean write = operation == ToolManagementAccess.Operation.BINDING_WRITE;
        boolean approve = operation == ToolManagementAccess.Operation.APPROVE;
        if (!reconcile && !manage && !write && !approve && operation != ToolManagementAccess.Operation.BINDING_DISABLE
                && operation != ToolManagementAccess.Operation.LIST) return Mono.error(denied());
        return transactions.requireWritable().then(Mono.defer(() -> {
            if (!clock.instant().isBefore(deadline)) return Mono.error(denied());
            return identities.requireCurrentActor(login).flatMap(current -> workspaces.currentSnapshot(current.actor().principal(), scope)
                    .flatMap(workspace -> {
                        if (DefaultRolePermissions.workspace(write ? WORKSPACE_AI_USE : WORKSPACE_READ, workspace) != AccessReasonEnum.ALLOWED
                                || reconcile && DefaultRolePermissions.workspace(WORKSPACE_UPDATE, workspace) != AccessReasonEnum.ALLOWED)
                            return Mono.error(denied());
                        return managementMenu(current.accountName(), operation).flatMap(allowed -> allowed ? enabled(scope) : Mono.error(denied()))
                                .map(ai -> {
                                    if ((write || approve) && !ai || !clock.instant().isBefore(deadline)) throw denied();
                                    boolean canInvoke = ai && DefaultRolePermissions.workspace(WORKSPACE_AI_USE, workspace) == AccessReasonEnum.ALLOWED;
                                    return Map.entry(current.actor(), canInvoke ? EXECUTION_SCOPES : Set.of(AdmissionAuthorization.READ));
                                });
                    }));
        })).onErrorMap(PlatformException.class, R2dbcToolUseAuthorization::mapDenial);
    }

    private Mono<Boolean> managementMenu(String account, ToolManagementAccess.Operation operation) {
        if (operation == ToolManagementAccess.Operation.RECONCILE) return operations.permitted(account, "aiTool:reconcile");
        if (operation == ToolManagementAccess.Operation.APPROVE) return operations.permitted(account, "aiTool:approve");
        if (operation == ToolManagementAccess.Operation.LIST) return operations.permitted(account, List.of("admin", "aiTool:list"));
        if (operation == ToolManagementAccess.Operation.BINDING_WRITE || operation == ToolManagementAccess.Operation.BINDING_DISABLE)
            return operations.permitted(account, List.of("admin", "aiTool:invoke"));
        return operations.current(account).map(grants ->
                grants.contains("admin") || grants.containsAll(Set.of("aiTool:manage", "aiConfiguration:manage")));
    }

    Mono<Void> checkApprovalPlan(ExecutionContext context, ToolExecutionSnapshot snapshot, ToolApproval.Plan plan) {
        return beforeDeadline(context, () -> requireApprovalPlan(context, snapshot, plan));
    }

    Mono<Void> requireApprovalPlan(ExecutionContext context, ToolExecutionSnapshot snapshot, ToolApproval.Plan plan) {
        var subjects = new TreeSet<>(plan.approverSubjectIds());
        var requester = context.authorization().principal();
        subjects.add(requester.subjectId());
        var tool = snapshot.binding().tool().tool();
        return transactions.requireWritable().then(Flux.fromIterable(subjects)
                .concatMap(identities::requireCurrentExecutionActor).collectList())
                .flatMap(locked -> require(context, tool.definition(), tool.risk().requiredScopes())
                        .thenMany(Flux.fromIterable(locked)).filter(actor -> !requester.subjectId().equals(actor.actor().principal().subjectId()))
                        .concatMap(actor -> {
                            var owner = snapshot.binding().owner();
                            var authorization = new ExecutionAuthorization(ExecutionPrincipal.from(actor.actor().principal(), actor.accountName()),
                                    owner.tenantId(), owner.workspaceId(), Set.of(AdmissionAuthorization.READ), "tool-approval-policy");
                            var reviewer = new ExecutionContext(context.executionId(), context.traceId(), authorization, context.deadline(),
                                    null, null, context.releaseRef(), context.idempotencyKey());
                            return requireApproval(reviewer, false, false, Set.of(AdmissionAuthorization.READ));
                        }).then())
                .onErrorMap(PlatformException.class, R2dbcToolUseAuthorization::mapDenial);
    }

    <T> Mono<T> beforeDeadline(ExecutionContext context, Supplier<Mono<T>> work) {
        return beforeDeadline(context.deadline(), work);
    }

    private <T> Mono<T> beforeDeadline(Instant deadline, Supplier<Mono<T>> work) {
        return Mono.defer(() -> {
            var remaining = java.time.Duration.between(clock.instant(), deadline);
            if (remaining.isZero() || remaining.isNegative()) return Mono.error(denied());
            return transactions.required(work).timeout(remaining);
        });
    }

    private static RuntimeException mapDenial(PlatformException error) {
        return switch (error.getCode()) {
            case UNAUTHENTICATED, ACCESS_DENIED, POLICY_DENIED, NOT_FOUND, SPACE_READ_ONLY, SPACE_CLOSING,
                 CAPABILITY_NOT_ENABLED, IDENTITY_CONFLICT, TENANT_INACTIVE -> denied();
            default -> error;
        };
    }

    private Mono<Boolean> enabled(Scope scope) {
        return database.sql("""
                        SELECT payload, version FROM arte_ai_workspace_configuration
                        WHERE tenant_id = :tenant AND workspace_id = :workspace FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).map((row, metadata) -> {
                    var value = json.read(row.get("payload", String.class), AiControlData.WorkspaceConfiguration.class);
                    if (!scope.equals(value.scope()) || value.version() != row.get("version", Long.class))
                        throw new IllegalStateException("Tool AI configuration identity mismatch");
                    return value.enabled();
                }).one().defaultIfEmpty(false);
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Current tool execution access denied");
    }
}
