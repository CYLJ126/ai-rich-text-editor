package com.arte.app.platform.ai;

import com.arte.app.platform.ai.AiControlData.BudgetPreset;
import com.arte.app.platform.ai.AiControlData.BudgetRateOptions;
import com.arte.app.platform.ai.AiControlData.BudgetRules;
import com.arte.app.platform.ai.AiControlData.BudgetRulesView;
import com.arte.app.platform.ai.AiControlData.Catalog;
import com.arte.app.platform.ai.AiControlData.PolicyConnectionOptions;
import com.arte.app.platform.ai.AiControlData.WorkspaceConfiguration;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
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
import java.security.SecureRandom;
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
    private final byte[] cursorSecret = new byte[32];

    public R2dbcWorkspaceAiGovernance(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.json = json;
        new SecureRandom().nextBytes(cursorSecret);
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

    public Mono<BudgetRulesView> budgetRules(Authentication auth, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspacePolicy(actor.actor().principal(), scope).flatMap(workspace ->
                        operations.permitted(actor.accountName(), R2dbcAiConfigurationService.CATALOG_OPERATIONS)
                                .flatMap(canRaise -> budgetRulesView(scope, workspace, canRaise)))));
    }

    private Mono<BudgetRulesView> budgetRulesView(Scope scope, WorkspaceSnapshot workspace, boolean canRaise) {
        return configurationState(scope).flatMap(state -> R2dbcModelDispatchControl.currentCatalog(database, json)
                .flatMap(current -> templateCaps(state.configuration()).map(template ->
                        new BudgetRulesView(scope, state.rules(), workspace.workspace().version(), true, canRaise,
                                WorkspaceAiGovernanceService.approvedCaps(template, current.getT2().defaults().budgets(), state.rules())))));
    }

    public Mono<BudgetRateOptions> rateOptions(Authentication auth, Scope scope, String cursor) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspacePolicy(actor.actor().principal(), scope).flatMap(workspace -> configurationState(scope)
                        .flatMap(state -> R2dbcModelDispatchControl.currentCatalog(database, json).map(current -> {
                            String subject = actor.actor().principal().subjectId();
                            long revision = current.getT1();
                            var values = WorkspaceAiGovernanceService.rateValues(json, current.getT2(), state.rules());
                            int offset = WorkspaceAiGovernanceService.optionsOffset(json, cursorSecret, subject, scope, "rates", revision, values, cursor);
                            int end = Math.min(offset + 100, values.size());
                            String next = end < values.size()
                                    ? WorkspaceAiGovernanceService.optionsCursor(json, cursorSecret, subject, scope, "rates", revision, values, end)
                                    : null;
                            return new BudgetRateOptions(values.subList(offset, end), next, scope, workspace.workspace().version(),
                                    state.rules() == null ? null : state.rules().version(), revision);
                        })))));
    }

    private Mono<List<BudgetPreset>> templateCaps(WorkspaceConfiguration configuration) {
        if (configuration == null) return Mono.just(List.of());
        return database.sql("SELECT payload FROM arte_ai_control_revision WHERE version = :version")
                .bind("version", configuration.templateVersion()).mapValue(String.class).one()
                .map(payload -> json.read(payload, Catalog.class).defaults().budgets())
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
    }

    private Mono<ConfigurationState> configurationState(Scope scope) {
        var settings = database.sql("""
                        SELECT payload, version FROM arte_ai_workspace_configuration WHERE tenant_id = :tenant AND workspace_id = :space FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).map((row, metadata) -> {
            var value = json.read(row.get("payload", String.class), WorkspaceConfiguration.class);
            if (!scope.equals(value.scope()) || value.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return value;
        }).one();
        var rules = database.sql("""
                        SELECT payload, version FROM arte_ai_workspace_budget_rule WHERE tenant_id = :tenant AND workspace_id = :space FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).map((row, metadata) -> {
            var value = json.read(row.get("payload", String.class), BudgetRules.class);
            if (!scope.equals(value.scope()) || value.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return value;
        }).one();
        return settings.singleOptional().flatMap(configuration -> rules.singleOptional().map(budget -> {
            if (configuration.isPresent() != budget.isPresent()) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            return new ConfigurationState(configuration.orElse(null), budget.orElse(null));
        }));
    }

    private Mono<PolicyRules> currentCeiling(Principal principal, String tenantId, Scope scope) {
        if (scope == null) {
            return workspaces.currentTenantSnapshot(principal, tenantId).map(snapshot -> {
                requirePolicy(DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot));
                return snapshot.policy().rules();
            });
        }
        return requireWorkspacePolicy(principal, scope).map(snapshot -> snapshot.tenant().policy().rules());
    }

    private Mono<WorkspaceSnapshot> requireWorkspacePolicy(Principal principal, Scope scope) {
        return workspaces.currentSnapshot(principal, scope).doOnNext(snapshot ->
                requirePolicy(DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot)));
    }

    private static void requirePolicy(AccessReasonEnum decision) {
        if (decision != AccessReasonEnum.ALLOWED) {
            throw error(decision == AccessReasonEnum.LIFECYCLE_DENIED ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED);
        }
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-ai");
    }

    /**
     * 同一工作区已配对的 AI 配置与预算规则快照。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 01:02 ✾
     */
    private record ConfigurationState(WorkspaceConfiguration configuration, BudgetRules rules) {
    }
}
