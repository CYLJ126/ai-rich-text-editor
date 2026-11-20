package com.arte.app.platform.ai;

import com.arte.app.platform.ai.AiControlData.PolicyConnectionOptions;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.util.List;

import static com.arte.core.constant.platform.PlatformActions.TENANT_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_POLICY_WRITE;

/**
 * 使用 R2DBC 读取和核验租户、工作区的 AI 治理配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 00:54 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceAiGovernance {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcCurrentOperations operations;
    private final PlatformJson json;

    public R2dbcWorkspaceAiGovernance(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.json = json;
    }

    public Mono<PolicyConnectionOptions> policyConnectionOptions(Authentication auth, String tenantId, Scope scope) {
        if (scope != null && !tenantId.equals(scope.tenantId())) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                currentCeiling(actor.actor().principal(), tenantId, scope).flatMap(ceiling -> {
                    var platform = scope == null ? operations.permitted(actor.accountName(), R2dbcAiConfigurationService.CATALOG_OPERATIONS)
                            : Mono.just(false);
                    return platform.flatMap(canUseCatalog -> R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current -> {
                        var catalog = current.getT2();
                        if (current.getT1() == 0) {
                            return Mono.just(WorkspaceAiGovernanceService.connectionOptions(tenantId, scope, ceiling, null, List.of(), canUseCatalog));
                        }
                        return R2dbcModelDispatchEligibility.egress(database, json, false).map(egress ->
                                WorkspaceAiGovernanceService.connectionOptions(tenantId, scope, ceiling, catalog,
                                        egress.origins().stream().map(URI::create).toList(), canUseCatalog));
                    }));
                })));
    }

    private Mono<PolicyRules> currentCeiling(Principal principal, String tenantId, Scope scope) {
        if (scope == null) {
            return workspaces.currentTenantSnapshot(principal, tenantId).map(snapshot -> {
                requirePolicy(DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot));
                return snapshot.policy().rules();
            });
        }
        return workspaces.currentSnapshot(principal, scope).map(snapshot -> {
            requirePolicy(DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot));
            return snapshot.tenant().policy().rules();
        });
    }

    private static void requirePolicy(AccessReasonEnum decision) {
        if (decision != AccessReasonEnum.ALLOWED) {
            throw error(decision == AccessReasonEnum.LIFECYCLE_DENIED ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED);
        }
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-ai");
    }
}
