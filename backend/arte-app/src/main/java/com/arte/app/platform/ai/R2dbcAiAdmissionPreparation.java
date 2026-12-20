package com.arte.app.platform.ai;

import com.arte.ai.application.model.ModelPublicationRules;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.model.ModelPublication;
import com.arte.ai.pojo.model.ModelSelection;
import com.arte.ai.spi.auth.AiControlConfigurationSource;
import com.arte.ai.spi.auth.ExecutionPreparationAuthorizationResolver;
import com.arte.ai.spi.auth.ExecutionReadAuthorizationResolver;
import com.arte.app.platform.ai.R2dbcWorkspaceAiConfigurationStore.ConfigurationState;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.arte.ai.application.auth.AdmissionAuthorization.*;
import static com.arte.core.constant.platform.PlatformActions.*;

/**
 * 在同一 R2DBC 事务冻结 AI 准入所需的当前授权、审核目录、精确发布与兼容预算定义。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 02:21 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcAiAdmissionPreparation implements ExecutionReadAuthorizationResolver, ExecutionPreparationAuthorizationResolver, AiControlConfigurationSource {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcModelDispatchControl control;
    private final R2dbcWorkspaceAiGovernance governance;
    private final ObjectProvider<R2dbcModelAclOperations> models;
    private final PlatformJson json;
    private final AiProperties infrastructure;
    private final boolean publicationEnabled;

    public R2dbcAiAdmissionPreparation(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcModelDispatchControl control,
                                       R2dbcWorkspaceAiGovernance governance, ObjectProvider<R2dbcModelAclOperations> models,
                                       PlatformJson json, AiProperties infrastructure,
                                       @Value("${arte.ai.enabled:false}") boolean publicationEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.control = control;
        this.governance = governance;
        this.models = models;
        this.json = json;
        this.infrastructure = infrastructure;
        this.publicationEnabled = publicationEnabled;
    }

    @Override
    public Mono<ExecutionAuthorization> resolve(String name, String tenantId, String workspaceId, Set<String> requested) {
        return control.resolveAuthorization(name, new Scope(tenantId, workspaceId), requested);
    }

    @Override
    public Mono<Preparation> prepare(String name, String tenantId, String workspaceId, Set<String> requested) {
        return prepare(name, new Scope(tenantId, workspaceId), requested);
    }

    @Override
    public Mono<Preparation> preparePreview(String name, String tenantId, String workspaceId, Set<String> requested) {
        return preparePreview(name, new Scope(tenantId, workspaceId), requested, null);
    }

    @Override
    public Mono<Snapshot> readSnapshot(String name, String tenantId, String workspaceId, Set<String> requested, boolean includeConfiguration) {
        return readSnapshot(name, new Scope(tenantId, workspaceId), requested, includeConfiguration);
    }

    @Override
    public Mono<Void> requireInReactiveTransaction(ExecutionContext context) {
        return control.requireCurrentAuthorization(context);
    }

    @Override
    public Mono<ControlConfiguration.Rate> historicalRateReactive(DefinitionRef reference, Scheduler legacyScheduler) {
        return readHistoricalRate(reference);
    }

    @Override
    public Mono<ControlConfiguration.Grant> grantReactive(ExecutionContext context, Scheduler legacyScheduler) {
        return prepare(context).map(value -> value.configuration().grants().getFirst());
    }

    @Override
    public Mono<ControlConfiguration> configurationReactive(ExecutionContext context, Scheduler legacyScheduler) {
        return prepare(context).map(Preparation::configuration);
    }

    @Override
    public Mono<PreparedConfiguration> prepareConfigurationReactive(ExecutionContext context, Scheduler legacyScheduler) {
        return prepare(context).map(value -> new PreparedConfiguration(value.configuration(), value.catalogRevision()));
    }

    @Override
    public Mono<PreparedConfiguration> preparePreviewConfigurationReactive(ExecutionContext context, Scheduler legacyScheduler) {
        var authorization = context.authorization();
        var principal = authorization.principal();
        if (principal.kind() != ExecutionPrincipal.Kind.USER) return Mono.error(denied());
        return preparePreview(principal.subjectName(), new Scope(authorization.tenantId(), authorization.workspaceId()),
                authorization.scopes(), principal)
                .map(prepared -> new PreparedConfiguration(prepared.configuration(), prepared.catalogRevision()));
    }

    @Override
    public Mono<PreparedConfiguration> revalidateReactive(ExecutionContext context, PreparedConfiguration prepared, Scheduler legacyScheduler) {
        return prepareConfigurationReactive(context, legacyScheduler);
    }

    @Override
    public ControlConfiguration definitions() {
        throw unavailable();
    }

    @Override
    public ControlConfiguration configuration(ExecutionContext context) {
        throw unavailable();
    }

    @Override
    public ControlConfiguration.Grant grant(ExecutionContext context) {
        throw unavailable();
    }

    Mono<Preparation> prepare(String account, Scope scope, Set<String> requested) {
        return prepare(account, scope, requested, null);
    }

    Mono<Preparation> prepare(ExecutionContext context) {
        var authority = context.authorization();
        var principal = authority.principal();
        if (principal.kind() != ExecutionPrincipal.Kind.USER) return Mono.error(denied());
        return prepare(principal.subjectName(), new Scope(authority.tenantId(), authority.workspaceId()), authority.scopes(), principal);
    }

    private Mono<Preparation> prepare(String account, Scope scope, Set<String> requested, ExecutionPrincipal expected) {
        return transactions.required(() -> control.resolveAuthorizedWorkspace(account, scope, requested)
                .filter(workspace -> expected == null || expected.equals(workspace.authorization().principal()))
                .switchIfEmpty(Mono.error(R2dbcAiAdmissionPreparation::denied))
                .flatMap(workspace -> {
                    // 授权已在当前写事务锁定配置行，只需再锁定配套预算规则。
                    var authorization = workspace.authorization();
                    return governance.completeLockedConfiguration(workspace.settings())
                            .flatMap(state -> configuration(authorization, scope, authorization.scopes(), state, true));
                }));
    }

    private Mono<Preparation> preparePreview(String account, Scope scope, Set<String> requested, ExecutionPrincipal expected) {
        var actions = Set.copyOf(requested);
        if (!R2dbcModelDispatchControl.validAdmissionScopes(actions)) return Mono.error(denied());
        var locked = Mono.defer(() -> prepare(account, scope, actions, expected));
        return transactions.isTransactionActive().flatMap(active -> active ? locked
                : transactions.readOnly(() -> identities.findAuthenticatedActorInSnapshot(account)
                        .flatMap(actor -> previewInSnapshot(actor, scope, actions, expected)))
                        // 缺少稳定绑定时回到原事务，创建绑定与验证本次资格仍一起提交。
                        .switchIfEmpty(locked))
                .onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                        ? failure : new AccessDeniedException("Workspace AI access denied", failure));
    }

    private Mono<Preparation> previewInSnapshot(R2dbcRbacIdentityService.CurrentActor actor, Scope scope,
                                                Set<String> actions, ExecutionPrincipal expected) {
        var principal = actor.actor().principal();
        var executionPrincipal = ExecutionPrincipal.from(principal, actor.accountName());
        if (expected != null && !expected.equals(executionPrincipal)) return Mono.error(denied());
        boolean reconcile = actions.contains(RECONCILIATION);
        boolean invoke = actions.contains(INVOKE);
        var action = reconcile ? WORKSPACE_RECONCILE : invoke ? WORKSPACE_AI_USE : WORKSPACE_READ;
        return control.workspaceInSnapshot(principal, scope, reconcile).flatMap(workspace -> {
            if (DefaultRolePermissions.workspace(action, workspace) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
            var budgetAdmin = actions.contains(BUDGET_ADMIN)
                    ? control.budgetAdminInSnapshot(actor.accountName()).flatMap(allowed -> allowed ? Mono.empty() : Mono.error(denied()))
                    : Mono.empty();
            return budgetAdmin.then(governance.configurationState(scope, false)).flatMap(state -> governance.withEffectiveRules(state, false)).flatMap(state -> {
                var settings = state.configuration();
                if (settings == null || invoke && !settings.enabled()) return Mono.error(denied());
                var authorization = new ExecutionAuthorization(executionPrincipal, scope.tenantId(), scope.workspaceId(),
                        actions, "workspace-ai:" + settings.version());
                return configuration(authorization, scope, actions, state, false, true);
            });
        });
    }

    Mono<Snapshot> readSnapshot(String account, Scope scope, Set<String> requested, boolean includeConfiguration) {
        var actions = Set.copyOf(requested);
        if (!R2dbcModelDispatchControl.validAdmissionScopes(actions)) return Mono.error(denied());
        var current = identities.findAuthenticatedActorInSnapshot(account);
        return transactions.isTransactionActive().flatMap(active -> {
            if (active) {
                return snapshot(current, scope, actions, includeConfiguration);
            }
            return transactions.readOnly(() -> snapshot(current, scope, actions, includeConfiguration))
                    .switchIfEmpty(Mono.defer(() -> transactions.required(() -> identities.resolveAuthenticatedName(account))
                            .flatMap(captured -> transactions.readOnly(() ->
                                    snapshot(identities.findExecutionActorInSnapshot(captured.actor().principal().subjectId())
                                                    .filter(actor -> account.equals(actor.accountName())),
                                            scope, actions, includeConfiguration)))));
        }).switchIfEmpty(Mono.error(R2dbcAiAdmissionPreparation::denied))
                .onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                ? failure : new AccessDeniedException("Workspace AI access denied", failure));
    }

    Mono<ControlConfiguration.Rate> readHistoricalRate(DefinitionRef reference) {
        reference.requireType("rate");
        return transactions.isTransactionActive().flatMap(active -> active
                ? historicalRateInSnapshot(reference) : transactions.readOnly(() -> historicalRateInSnapshot(reference)));
    }

    private Mono<ControlConfiguration.Rate> historicalRateInSnapshot(DefinitionRef reference) {
        return R2dbcModelDispatchControl.catalog(database, json, false).flatMap(current -> {
            if (current.getT1() == 0) return Mono.error(unavailable());
            return Mono.justOrEmpty(current.getT2().rates().stream().filter(rate -> rate.definition().equals(reference)).findFirst())
                    .switchIfEmpty(Mono.error(() -> new AdmissionException(ResultCodeEnum.AI_RATE_MISMATCH)));
        });
    }

    private Mono<Snapshot> snapshot(Mono<R2dbcRbacIdentityService.CurrentActor> actor, Scope scope, Set<String> actions, boolean includeConfiguration) {
        boolean reconciliation = actions.contains(RECONCILIATION);
        boolean invocation = actions.contains(INVOKE);
        var action = reconciliation ? WORKSPACE_RECONCILE : invocation ? WORKSPACE_AI_USE : WORKSPACE_READ;
        return actor.flatMap(current -> {
            var principal = current.actor().principal();
            return control.workspaceInSnapshot(principal, scope, reconciliation).flatMap(workspace -> {
                if (DefaultRolePermissions.workspace(action, workspace) != AccessReasonEnum.ALLOWED) return Mono.error(denied());
                var budgetAdmin = includeConfiguration || actions.contains(BUDGET_ADMIN)
                        ? control.budgetAdminInSnapshot(current.accountName()) : Mono.just(false);
                return budgetAdmin.flatMap(canAdmin -> {
                    if (actions.contains(BUDGET_ADMIN) && !canAdmin) return Mono.error(denied());
                    return control.workspaceConfiguration(scope, invocation, false).flatMap(settings -> {
                        var authorization = new ExecutionAuthorization(ExecutionPrincipal.from(principal, current.accountName()),
                                scope.tenantId(), scope.workspaceId(), actions, "workspace-ai:" + settings.version());
                        if (!includeConfiguration) return Mono.just(new Snapshot(authorization, null));
                        var grantScopes = new HashSet<>(reconciliation ? Set.of(READ, RECONCILIATION) : Set.of(READ, CONVERSATION));
                        if (settings.enabled() && workspace.workspace().state() != WorkspaceStateEnum.CLOSING
                                && DefaultRolePermissions.workspace(WORKSPACE_AI_USE, workspace) == AccessReasonEnum.ALLOWED) {
                            grantScopes.add(INVOKE);
                        }
                        if (canAdmin) grantScopes.add(BUDGET_ADMIN);
                        return governance.configurationState(scope, false)
                                .flatMap(state -> governance.withEffectiveRules(state, false))
                                .flatMap(state -> configuration(authorization, scope, grantScopes, state, false))
                                .map(prepared -> new Snapshot(authorization, prepared.configuration()));
                    });
                });
            });
        });
    }

    private Mono<Preparation> configuration(ExecutionAuthorization authorization, Scope scope, Set<String> grantScopes,
                                            ConfigurationState state, boolean lock) {
        return configuration(authorization, scope, grantScopes, state, lock, false);
    }

    private Mono<Preparation> configuration(ExecutionAuthorization authorization, Scope scope, Set<String> grantScopes,
                                            ConfigurationState state, boolean lock, boolean preview) {
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), authorization.principal().subjectId());
        if (state.configuration() == null || !authorization.grantRef().equals("workspace-ai:" + state.configuration().version())) {
            return Mono.error(unavailable());
        }
        return control.budgetDefinitions(scope, owner, lock).flatMap(budgets ->
                R2dbcModelDispatchControl.catalog(database, json, lock).flatMap(current -> {
                    long revision = current.getT1();
                    if (revision == 0) return Mono.error(unavailable());
                    return publications(scope, state.configuration().models(), authorization.scopes().contains(RECONCILIATION), lock, preview)
                            .map(published -> new Preparation(authorization,
                                    configuration(authorization, grantScopes, current.getT2(), state, budgets, published), revision));
                }));
    }

    private Mono<List<ModelPublication>> publications(Scope scope, List<ModelSelection> selections, boolean reconciliation,
                                                      boolean lock, boolean preview) {
        if (!publicationEnabled || reconciliation) return Mono.just(List.of());
        var operations = models.getIfAvailable();
        if (operations == null) return Mono.error(unavailable());
        var releasesInScope = lock ? operations.lockedAdmissionPublications(scope)
                : preview ? operations.previewPublications(scope) : operations.scopePublications(scope, false);
        return releasesInScope.flatMap(releases -> {
            if (releases.size() > 256) return Mono.error(unavailable());
            var selected = releases.stream()
                    .filter(release -> selections.contains(new ModelSelection(release.resource().resourceId(), release.binding())))
                    .toList();
            return operations.publicationDefinitions(selected, lock);
        });
    }

    private ControlConfiguration configuration(ExecutionAuthorization authorization, Set<String> grantScopes, AiControlData.Catalog catalog,
            ConfigurationState state, List<ControlConfiguration.Budget> budgets, List<ModelPublication> published) {
        var base = AiCatalogRules.nonGenerationDefinitions(catalog, infrastructure);
        var merged = ModelPublicationRules.mergeDefinitions(base, published);
        Set<DefinitionRef> allowedRates = state.rules().rules().stream().filter(rule -> rule.limit().amount().signum() > 0)
                .map(AiControlData.BudgetPreset::rate).collect(Collectors.toSet());
        Set<String> budgetRefs = budgets.stream().filter(definition -> allowedRates.contains(definition.rate()))
                .map(ControlConfiguration.Budget::budgetRef).collect(Collectors.toSet());
        Set<String> bindings = new HashSet<>();
        base.bindings().forEach(binding -> bindings.add(binding.definition().id()));
        if (authorization.scopes().contains(RECONCILIATION)) {
            state.configuration().models().forEach(model -> bindings.add(model.binding().id()));
        } else {
            published.forEach(model -> bindings.add(model.binding().definition().id()));
        }
        var principal = authorization.principal();
        var grant = new ControlConfiguration.Grant(principal.subjectName(), principal.subjectId(), principal.kind(),
                authorization.tenantId(), authorization.workspaceId(), authorization.grantRef(), true, grantScopes, bindings, budgetRefs);
        return new ControlConfiguration(merged.enabled(), merged.releaseRef(), merged.limits(), List.of(grant), merged.capabilities(),
                merged.bindings(), merged.connections(), merged.rates(), budgets);
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "ai-admission-configuration");
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Workspace AI access denied");
    }
}
