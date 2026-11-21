package com.arte.app.platform.ai;

import com.arte.ainew.application.model.DefaultModelPublicationService;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionPrincipal;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.model.ModelPublication;
import com.arte.ainew.pojo.model.ModelSelection;
import com.arte.ainew.spi.auth.AiControlConfigurationSource;
import com.arte.ainew.spi.auth.ExecutionPreparationAuthorizationResolver;
import com.arte.ainew.spi.auth.ExecutionReadAuthorizationResolver;
import com.arte.ainew.spi.auth.ExecutionPreparationAuthorizationResolver.Preparation;
import com.arte.ainew.spi.auth.ExecutionReadAuthorizationResolver.Snapshot;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.arte.ainew.application.auth.AdmissionAuthorization.BUDGET_ADMIN;
import static com.arte.ainew.application.auth.AdmissionAuthorization.CONVERSATION;
import static com.arte.ainew.application.auth.AdmissionAuthorization.INVOKE;
import static com.arte.ainew.application.auth.AdmissionAuthorization.READ;
import static com.arte.ainew.application.auth.AdmissionAuthorization.RECONCILIATION;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_AI_USE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_RECONCILE;

/**
 * 在同一 R2DBC 事务冻结 AI 准入所需的当前授权、审核目录、精确发布与兼容预算定义。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 02:21 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "platform.identity.enabled",
        "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public final class R2dbcAiAdmissionPreparation implements ExecutionReadAuthorizationResolver, ExecutionPreparationAuthorizationResolver, AiControlConfigurationSource {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcModelDispatchControl control;
    private final R2dbcWorkspaceAiGovernance governance;
    private final ObjectProvider<R2dbcModelAclOperations> models;
    private final PlatformJson json;
    private final NewAiProperties infrastructure;
    private final boolean publicationEnabled;

    public R2dbcAiAdmissionPreparation(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcModelDispatchControl control,
                                       R2dbcWorkspaceAiGovernance governance, ObjectProvider<R2dbcModelAclOperations> models,
                                       PlatformJson json, NewAiProperties infrastructure,
                                       @Value("${arte.ai-new-model-publication.enabled:false}") boolean publicationEnabled) {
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
        return transactions.required(() -> control.resolveAuthorization(account, scope, requested)
                .filter(authorization -> expected == null || expected.equals(authorization.principal()))
                .switchIfEmpty(Mono.error(R2dbcAiAdmissionPreparation::denied))
                .flatMap(authorization -> configuration(authorization, scope, authorization.scopes(), true)));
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
                        return configuration(authorization, scope, grantScopes, false).map(prepared -> new Snapshot(authorization, prepared.configuration()));
                    });
                });
            });
        });
    }

    private Mono<Preparation> configuration(ExecutionAuthorization authorization, Scope scope, Set<String> grantScopes, boolean lock) {
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), authorization.principal().subjectId());
        return governance.configurationState(scope, lock).flatMap(state -> {
            if (state.configuration() == null || !authorization.grantRef().equals("workspace-ai:" + state.configuration().version())) {
                return Mono.error(unavailable());
            }
            return control.budgetDefinitions(scope, owner, lock).flatMap(budgets ->
                    R2dbcModelDispatchControl.catalog(database, json, lock).flatMap(current -> {
                        long revision = current.getT1();
                        if (revision == 0) return Mono.error(unavailable());
                        return publications(scope, state.configuration().models(), authorization.scopes().contains(RECONCILIATION), lock)
                                .map(published -> new Preparation(authorization,
                                        configuration(authorization, grantScopes, current.getT2(), state, budgets, published), revision));
                    }));
        });
    }

    private Mono<List<ModelPublication>> publications(Scope scope, List<ModelSelection> selections, boolean reconciliation, boolean lock) {
        if (!publicationEnabled || reconciliation) return Mono.just(List.of());
        var operations = models.getIfAvailable();
        if (operations == null) return Mono.error(unavailable());
        return operations.scopePublications(scope, lock).flatMapMany(releases -> {
            if (releases.size() > 256) return Flux.error(unavailable());
            return Flux.fromIterable(releases);
        }).filter(release -> selections.contains(new ModelSelection(release.resource().resourceId(), release.binding())))
                .concatMap(release -> operations.publicationVersion(release, lock).map(version ->
                        ModelPublicationRuntimeAdapter.requireVersion(release, version).publication()), 1)
                .collectList();
    }

    private ControlConfiguration configuration(ExecutionAuthorization authorization, Set<String> grantScopes, AiControlData.Catalog catalog,
            R2dbcWorkspaceAiGovernance.ConfigurationState state, List<ControlConfiguration.Budget> budgets, List<ModelPublication> published) {
        var base = DatabaseAiControlService.nonGenerationDefinitions(catalog, infrastructure);
        var merged = DefaultModelPublicationService.mergeDefinitions(base, published);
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
