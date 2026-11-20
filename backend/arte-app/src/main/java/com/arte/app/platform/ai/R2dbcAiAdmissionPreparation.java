package com.arte.app.platform.ai;

import com.arte.ainew.application.model.DefaultModelPublicationService;
import com.arte.ainew.common.execution.ExecutionAuthorization;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.model.ModelPublication;
import com.arte.ainew.pojo.model.ModelSelection;
import com.arte.ainew.spi.auth.ExecutionPreparationAuthorizationResolver.Preparation;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.arte.ainew.application.auth.AdmissionAuthorization.RECONCILIATION;

/**
 * 在同一 R2DBC 事务冻结 AI 准入所需的当前授权、审核目录、精确发布与兼容预算定义。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 02:21 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcAiAdmissionPreparation {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcModelDispatchControl control;
    private final R2dbcWorkspaceAiGovernance governance;
    private final ObjectProvider<R2dbcModelAclOperations> models;
    private final PlatformJson json;
    private final NewAiProperties infrastructure;
    private final boolean publicationEnabled;

    public R2dbcAiAdmissionPreparation(DatabaseClient database, PublicTransactionRunner transactions, R2dbcModelDispatchControl control,
                                       R2dbcWorkspaceAiGovernance governance, ObjectProvider<R2dbcModelAclOperations> models,
                                       PlatformJson json, NewAiProperties infrastructure,
                                       @Value("${arte.ai-new-model-publication.enabled:false}") boolean publicationEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.control = control;
        this.governance = governance;
        this.models = models;
        this.json = json;
        this.infrastructure = infrastructure;
        this.publicationEnabled = publicationEnabled;
    }

    Mono<Preparation> prepare(String account, Scope scope, Set<String> requested) {
        return transactions.required(() -> control.resolveAuthorization(account, scope, requested).flatMap(authorization -> {
            var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), authorization.principal().subjectId());
            return governance.configurationState(scope).flatMap(state -> {
                if (state.configuration() == null || !authorization.grantRef().equals("workspace-ai:" + state.configuration().version())) {
                    return Mono.error(unavailable());
                }
                return control.budgetDefinitions(scope, owner).flatMap(budgets ->
                        R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current -> {
                            long revision = current.getT1();
                            if (revision == 0) return Mono.error(unavailable());
                            return publications(scope, state.configuration().models(), authorization.scopes().contains(RECONCILIATION))
                                    .map(published -> new Preparation(authorization,
                                            configuration(authorization, current.getT2(), state, budgets, published), revision));
                        }));
            });
        }));
    }

    private Mono<List<ModelPublication>> publications(Scope scope, List<ModelSelection> selections, boolean reconciliation) {
        if (!publicationEnabled || reconciliation) return Mono.just(List.of());
        var operations = models.getIfAvailable();
        if (operations == null) return Mono.error(unavailable());
        return operations.scopePublications(scope).flatMapMany(releases -> {
            if (releases.size() > 256) return Flux.error(unavailable());
            return Flux.fromIterable(releases);
        }).filter(release -> selections.contains(new ModelSelection(release.resource().resourceId(), release.binding())))
                .concatMap(release -> operations.lockedPublicationVersion(release).map(version ->
                        ModelPublicationRuntimeAdapter.requireVersion(release, version).publication()), 1)
                .collectList();
    }

    private ControlConfiguration configuration(ExecutionAuthorization authorization, AiControlData.Catalog catalog,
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
                authorization.tenantId(), authorization.workspaceId(), authorization.grantRef(), true, authorization.scopes(), bindings, budgetRefs);
        return new ControlConfiguration(merged.enabled(), merged.releaseRef(), merged.limits(), List.of(grant), merged.capabilities(),
                merged.bindings(), merged.connections(), merged.rates(), budgets);
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "ai-admission-configuration");
    }
}
