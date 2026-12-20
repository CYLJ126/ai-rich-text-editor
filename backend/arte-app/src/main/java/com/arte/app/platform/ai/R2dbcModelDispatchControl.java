package com.arte.app.platform.ai;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.pojo.budget.BudgetDefinition;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.tool.ToolPrice;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.arte.ai.application.auth.AdmissionAuthorization.*;
import static com.arte.core.constant.platform.PlatformActions.*;

/**
 * 在模型派发写事务中锁定当前执行主体、工作区 AI 设置、预算定义、精确费率规则与审核目录指针。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:06 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcModelDispatchControl {
    private static final Set<String> EXECUTION_SCOPES = Set.of(INVOKE, CONVERSATION, READ, BUDGET_ADMIN);
    private static final Set<String> ADMISSION_SCOPES = Set.of(INVOKE, CONVERSATION, READ, BUDGET_ADMIN, RECONCILIATION);

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcCurrentOperations operations;
    private final PlatformJson json;
    private final Clock clock;

    public R2dbcModelDispatchControl(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                    PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.json = json;
        this.clock = clock;
    }

    public Mono<BudgetDefinition> requireBudget(ExecutionContext context, DefinitionRef expectedRate) {
        return lock(context).map(facts -> facts.requireBudget(context, expectedRate));
    }

    Mono<ExecutionAuthorization> resolveAuthorization(String authenticatedName, Scope scope, Set<String> requested) {
        return resolveAuthorizedWorkspace(authenticatedName, scope, requested).map(AuthorizedWorkspace::authorization);
    }

    Mono<AuthorizedWorkspace> resolveAuthorizedWorkspace(String authenticatedName, Scope scope, Set<String> requested) {
        Set<String> actions = Set.copyOf(requested);
        boolean reconcile = actions.contains(RECONCILIATION);
        boolean invoke = actions.contains(INVOKE);
        if (!validAdmissionScopes(actions)) {
            return Mono.error(denied());
        }
        return transactions.required(() -> identities.resolveAuthenticatedName(authenticatedName)
                .switchIfEmpty(Mono.error(R2dbcModelDispatchControl::denied)).flatMap(actor -> {
                    var principal = actor.actor().principal();
                    var workspace = reconcile ? workspaces.currentReconciliationSnapshot(principal, scope) : workspaces.currentSnapshot(principal, scope);
                    return workspace.flatMap(snapshot -> {
                        var action = reconcile ? WORKSPACE_RECONCILE : invoke ? WORKSPACE_AI_USE : WORKSPACE_READ;
                        if (DefaultRolePermissions.workspace(action, snapshot) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
                        return requireBudgetAdmin(actor.accountName(), actions).then(workspaceConfiguration(scope, invoke, true))
                                .map(settings -> new AuthorizedWorkspace(
                                        new ExecutionAuthorization(ExecutionPrincipal.from(principal, actor.accountName()),
                                                scope.tenantId(), scope.workspaceId(), actions, "workspace-ai:" + settings.version()),
                                        settings));
                    });
                })).onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                        ? failure : new AccessDeniedException("Workspace AI access denied", failure));
    }

    record AuthorizedWorkspace(ExecutionAuthorization authorization, AiControlData.WorkspaceConfiguration settings) {
    }

    Mono<Void> requireCurrentAuthorization(ExecutionContext context) {
        var authorization = context.authorization();
        var expected = authorization.principal();
        return transactions.requireWritable().then(Mono.defer(() -> {
            if (expected.kind() != ExecutionPrincipal.Kind.USER) return Mono.error(denied());
            return resolveAuthorization(expected.subjectName(), new Scope(authorization.tenantId(), authorization.workspaceId()), authorization.scopes())
                    .filter(current -> expected.equals(current.principal())).switchIfEmpty(Mono.error(R2dbcModelDispatchControl::denied)).then();
        }));
    }

    static boolean validAdmissionScopes(Set<String> actions) {
        return ADMISSION_SCOPES.containsAll(actions)
                && !(actions.contains(RECONCILIATION) && (actions.contains(INVOKE) || actions.contains(CONVERSATION)));
    }

    Mono<WorkspaceSnapshot> workspaceInSnapshot(Principal principal, Scope scope, boolean reconciliation) {
        return workspaces.displayWorkspaces(principal, Set.of(scope), reconciliation)
                .flatMap(facts -> facts.getOrDefault(scope, Mono.empty())).switchIfEmpty(Mono.error(R2dbcModelDispatchControl::denied));
    }

    Mono<Boolean> budgetAdminInSnapshot(String accountName) {
        return operations.permittedInSnapshot(accountName, BUDGET_ADMIN);
    }

    Mono<BudgetDefinition> requireToolBudget(ExecutionContext context, ToolPrice price) {
        return lock(context).map(facts -> {
            var budget = facts.requireBudget(context, price.rate());
            if (facts.catalog().rates().stream().noneMatch(rate -> rate.definition().equals(price.rate())
                    && price.perCall().equals(rate.toolPerCall()))) throw denied();
            return budget;
        });
    }

    Mono<LockedControl> lock(ExecutionContext context) {
        return transactions.requireWritable().then(Mono.defer(() -> {
            var authority = context.authorization();
            if (!authority.scopes().contains(INVOKE) || !EXECUTION_SCOPES.containsAll(authority.scopes())) {
                return Mono.error(denied());
            }
            var scope = new Scope(authority.tenantId(), authority.workspaceId());
            return identities.requireCurrentExecutionPrincipal(authority.principal())
                    .flatMap(principal -> workspaces.currentSnapshot(principal, scope)
                            .flatMap(snapshot -> lock(context, principal, snapshot, scope)));
        })).onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                ? failure : new AccessDeniedException("Workspace AI access denied", failure));
    }

    Mono<Void> shareLockedWorkspace(ExecutionContext context, LockedControl control) {
        return R2dbcLockedExecutionWorkspace.remember(transactions, context, control.workspace());
    }

    private Mono<LockedControl> lock(ExecutionContext context, Principal principal, WorkspaceSnapshot snapshot, Scope scope) {
        if (DefaultRolePermissions.workspace(WORKSPACE_AI_USE, snapshot) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
        return requireBudgetAdmin(context.authorization().principal().subjectName(), context.authorization().scopes())
                .then(lockedWorkspaceConfiguration(scope))
                .flatMap(state -> new R2dbcWorkspaceAiConfigurationStore(database, json).effectiveRules(state.getT2())
                        .map(rules -> Tuples.of(state.getT1(), rules)))
                .flatMap(settings -> budgetDefinitions(scope, ExecutionOwners.from(context), true)
                        .flatMap(definitions -> catalog().map(catalog ->
                                new LockedControl(principal, snapshot, settings.getT1(), settings.getT2(), catalog, definitions))))
                .doOnNext(ignored -> {
                    if (!clock.instant().isBefore(context.deadline())) throw new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED);
                });
    }

    private Mono<Void> requireBudgetAdmin(String accountName, Set<String> actions) {
        return actions.contains(BUDGET_ADMIN) ? operations.permitted(accountName, BUDGET_ADMIN)
                .flatMap(allowed -> allowed ? Mono.empty() : Mono.error(denied())) : Mono.empty();
    }

    Mono<AiControlData.WorkspaceConfiguration> workspaceConfiguration(Scope scope, boolean requireEnabled, boolean lock) {
        return scope(scope, """
                SELECT payload, version FROM arte_ai_workspace_configuration
                WHERE tenant_id = :tenant AND workspace_id = :workspace
                """ + (lock ? " FOR UPDATE" : "")).map((row, metadata) ->
                workspaceConfiguration(scope, requireEnabled, row.get("payload", String.class), row.get("version", Long.class)))
                .one().switchIfEmpty(Mono.error(R2dbcModelDispatchControl::denied));
    }

    private AiControlData.WorkspaceConfiguration workspaceConfiguration(Scope scope, boolean requireEnabled, String payload, Long version) {
        var settings = json.read(payload, AiControlData.WorkspaceConfiguration.class);
        if (!scope.equals(settings.scope()) || settings.version() != version) throw unavailable();
        if (requireEnabled && !settings.enabled()) throw denied();
        return settings;
    }

    Mono<List<ControlConfiguration.Budget>> budgetDefinitions(Scope scope, ExecutionOwner owner, boolean lock) {
        return scope(scope, """
                SELECT budget_ref, payload FROM arte_ai_budget_definition
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject ORDER BY budget_ref
                """ + (lock ? " FOR UPDATE" : "")).bind("subject", owner.subjectId()).map((row, metadata) -> {
            var budget = json.read(row.get("payload", String.class), ControlConfiguration.Budget.class);
            if (!owner.equals(budget.owner()) || !budget.budgetRef().equals(row.get("budget_ref", String.class))) throw unavailable();
            return budget;
        }).all().collectList().map(List::copyOf);
    }

    private Mono<Tuple2<AiControlData.WorkspaceConfiguration, AiControlData.BudgetRules>> lockedWorkspaceConfiguration(Scope scope) {
        return scope(scope, """
                SELECT c.payload, c.version, b.payload AS budget_payload, b.version AS budget_version
                FROM arte_ai_workspace_configuration c LEFT JOIN arte_ai_workspace_budget_rule b
                  ON b.tenant_id = c.tenant_id AND b.workspace_id = c.workspace_id
                WHERE c.tenant_id = :tenant AND c.workspace_id = :workspace FOR UPDATE
                """).map((row, metadata) -> {
            var settings = workspaceConfiguration(scope, true, row.get("payload", String.class), row.get("version", Long.class));
            String payload = row.get("budget_payload", String.class);
            if (payload == null) throw unavailable();
            var rules = json.read(payload, AiControlData.BudgetRules.class);
            if (!scope.equals(rules.scope()) || rules.version() != row.get("budget_version", Long.class)) throw unavailable();
            return Tuples.of(settings, rules);
        }).one().switchIfEmpty(Mono.error(R2dbcModelDispatchControl::denied));
    }

    private Mono<AiControlData.Catalog> catalog() {
        return currentCatalog(database, json).filter(current -> current.getT1() > 0)
                .map(Tuple2::getT2).switchIfEmpty(Mono.error(R2dbcModelDispatchControl::unavailable));
    }

    static Mono<Tuple2<Long, AiControlData.Catalog>> currentCatalog(DatabaseClient database, PlatformJson json) {
        return catalog(database, json, true);
    }

    static Mono<Tuple2<Long, AiControlData.Catalog>> catalog(DatabaseClient database, PlatformJson json, boolean lock) {
        return database.sql("""
                        SELECT h.version, r.payload
                        FROM arte_ai_control_head h LEFT JOIN arte_ai_control_revision r ON r.version = h.version
                        WHERE h.id = 1
                        """ + (lock ? " FOR SHARE OF h" : ""))
                .map((row, metadata) -> {
                    long revision = row.get("version", Long.class);
                    if (revision == 0) return Tuples.of(revision, AiControlData.Catalog.empty());
                    String payload = row.get("payload", String.class);
                    if (payload == null) throw unavailable();
                    return Tuples.of(revision, json.read(payload, AiControlData.Catalog.class));
                }).one()
                .switchIfEmpty(Mono.error(R2dbcModelDispatchControl::unavailable));
    }

    private DatabaseClient.GenericExecuteSpec scope(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Workspace AI access denied");
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "database-ai-authority");
    }

    /**
     * 本次派发事务锁定的工作区及预算控制事实。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 22:06 ✾
     */
    record LockedControl(Principal principal, WorkspaceSnapshot workspace, AiControlData.WorkspaceConfiguration settings,
                         AiControlData.BudgetRules rules, AiControlData.Catalog catalog, List<ControlConfiguration.Budget> definitions) {

        BudgetDefinition requireBudget(ExecutionContext context, DefinitionRef expectedRate) {
            return requireBudget(context, expectedRate, catalog.rates());
        }

        BudgetDefinition requireBudget(ExecutionContext context, DefinitionRef expectedRate, List<ControlConfiguration.Rate> rates) {
            return requireBudget(context, context.budgetRef(), expectedRate, rates);
        }

        BudgetDefinition requireBudget(ExecutionContext context, String budgetRef, DefinitionRef expectedRate, List<ControlConfiguration.Rate> rates) {
            var activeRefs = activeBudgetRefs();
            var budget = definitions.stream().filter(definition -> definition.budgetRef().equals(budgetRef) && activeRefs.contains(definition.budgetRef()))
                    .findFirst().orElseThrow(() -> new AdmissionException(ResultCodeEnum.AI_BUDGET_NOT_AVAILABLE));
            if (!budget.rate().equals(expectedRate) || !budget.owner().equals(ExecutionOwners.from(context))
                    || rates.stream().noneMatch(rate -> rate.definition().equals(expectedRate) && rate.currency().equals(budget.limit().currency()))) {
                throw new AdmissionException(ResultCodeEnum.AI_RATE_MISMATCH);
            }
            return new BudgetDefinition(budget.budgetRef(), budget.owner(), budget.limit(), budget.rate());
        }

        Set<String> activeBudgetRefs() {
            var activeRates = rules.rules().stream().filter(rule -> rule.limit().amount().signum() > 0)
                    .map(AiControlData.BudgetPreset::rate).collect(Collectors.toSet());
            return definitions.stream().filter(definition -> activeRates.contains(definition.rate()))
                    .map(ControlConfiguration.Budget::budgetRef).collect(Collectors.toUnmodifiableSet());
        }
    }
}
