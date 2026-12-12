package com.arte.app.platform.ai;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.model.ModelPublicationRules;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ConfigurationAiAdmissionAuthorizationGuard;
import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.pojo.control.AiEntitlement;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ControlConfiguration;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.model.ModelDrafts;
import com.arte.ai.pojo.model.ModelPublication;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard.Boundary;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard.Check;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard.ReactiveDispatchAuthorization;
import com.arte.app.platform.ai.R2dbcModelDispatchControl.LockedControl;
import com.arte.app.platform.ai.R2dbcModelDispatchEligibility.LockedModel;
import com.arte.app.platform.assistant.R2dbcAssistantDispatchAccess;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.DefinitionRef;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 模型派发标记的当前资格门控，复核执行范围、精确模型、预算规则、助手与确认费用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:15 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class R2dbcGenerationDispatchAuthorization implements ReactiveDispatchAuthorization {
    private final R2dbcModelDispatchControl controls;
    private final R2dbcModelDispatchEligibility models;
    private final AdmissionAuthorization authorization;
    private final AiProperties properties;
    private final Clock clock;
    private final ObjectProvider<R2dbcAssistantDispatchAccess> assistants;

    public R2dbcGenerationDispatchAuthorization(R2dbcModelDispatchControl controls, R2dbcModelDispatchEligibility models,
                                               AdmissionAuthorization authorization, AiProperties properties,
                                               @Qualifier("aiClock") Clock clock, ObjectProvider<R2dbcAssistantDispatchAccess> assistants) {
        this.controls = controls;
        this.models = models;
        this.authorization = authorization;
        this.properties = properties;
        this.clock = clock;
        this.assistants = assistants;
    }

    @Override
    public Mono<Void> require(Check check, AiEntitlement expected) {
        return Mono.defer(() -> {
            var request = check.request();
            var context = request.context();
            if ((check.boundary() != Boundary.DISPATCH && check.boundary() != Boundary.ADMISSION && check.boundary() != Boundary.TOOL_CHAT)
                    || check.snapshot() == null || expected.source() != AiEntitlement.Source.DATABASE
                    || expected.modelAccess() == null || !expected.executionOwner().equals(ExecutionOwners.from(context))
                    || !check.binding().equals(expected.binding()) || !context.releaseRef().equals(expected.releaseRef())
                    || !properties.releaseRef().equals(context.releaseRef())) return Mono.error(unavailable());
            return controls.lock(context).flatMap(control -> models.requireUse(control, check.binding(), expected.connection())
                    .flatMap(model -> {
                        requireModel(expected, model);
                        Mono<Void> qualified = requireAssistant(check, control).then(Mono.fromRunnable(() -> {
                            var configuration = configuration(context, control, model.selectedPublications());
                            authorization.requireConfigurationScope(configuration, context, AdmissionAuthorization.INVOKE);
                            ControlDefinitionChecks.validate(configuration);
                            control.requireBudget(context, check.budgetRef(), check.binding().rate(), configuration.rates());
                            var spend = request.options().spendLimit();
                            if (spend != null && (spend.egressRevision() != model.egress().version()
                                    || !HttpEgressPolicy.allows(model.egress().origins().stream().map(URI::create).toList(), expected.connection().endpoint()))) {
                                throw unavailable();
                            }
                            var limits = ExecutionPolicies.from(configuration.limits()).intersect(ExecutionPolicies.from(properties.limits()));
                            ConfigurationAiAdmissionAuthorizationGuard.requireDispatchPolicy(check, expected, configuration, limits, clock);
                        }));
                        return sharesLockedWorkspace(check)
                                ? qualified.then(controls.shareLockedWorkspace(context, control)) : qualified;
                    }));
        });
    }

    private static boolean sharesLockedWorkspace(Check check) {
        var snapshot = check.snapshot();
        var action = snapshot.preparedAction();
        if (action == null || !"translate".equals(action.id())) return false;
        if (check.boundary() == Boundary.ADMISSION) return true;
        if (check.boundary() != Boundary.DISPATCH || check.request().context().parentExecutionId() != null) return false;
        var sources = snapshot.sources();
        if (sources.size() != 1) return false;
        var reference = sources.getFirst().resource();
        return ARTICLE.value().equals(reference.resourceType()) && reference.draftId() == null;
    }

    Mono<ModelDrafts.Credential> requireCredential(DefinitionRef secret, ExecutionContext context, Invocation invocation) {
        if (!properties.releaseRef().equals(context.releaseRef())) return Mono.error(unavailable());
        return controls.lock(context).flatMap(control -> models.requireUse(control, invocation.request().binding()).map(model -> {
            var publication = model.publication();
            if (!secret.equals(model.release().secret()) || !secret.equals(publication.connection().credential())
                    || !invocation.request().capability().equals(publication.binding().capability().definition())) throw unavailable();
            var config = configuration(context, control, model.selectedPublications());
            authorization.requireConfigurationScope(config, context, AdmissionAuthorization.INVOKE);
            control.requireBudget(context, publication.rate().definition(), config.rates());
            return model.credential();
        }));
    }

    private Mono<Void> requireAssistant(Check check, LockedControl control) {
        if (check.snapshot().assistant() == null) return Mono.empty();
        var access = assistants.getIfAvailable();
        return access == null ? Mono.error(unavailable()) : access.require(control.workspace(), check.request().context(), check.snapshot());
    }

    private void requireModel(AiEntitlement expected, LockedModel model) {
        var access = expected.modelAccess();
        if (!access.resource().equals(model.resource().resource()) || !access.ownership().equals(model.resource().ownership())
                || access.definitionSource() != model.publication().source()
                || !Objects.equals(access.maxOutputTokens(), model.release().maxOutputTokens())) throw unavailable();
    }

    private ControlConfiguration configuration(ExecutionContext context, LockedControl control, List<ModelPublication> publications) {
        var catalog = control.catalog().properties(properties, List.of(), control.definitions());
        var otherBindings = catalog.bindings().stream().filter(binding -> binding.capability().kind() != CapabilityDescriptor.Kind.GENERATION).toList();
        var base = new ControlConfiguration(catalog.enabled(), catalog.releaseRef(), catalog.limits(), List.of(), catalog.capabilities(),
                otherBindings, catalog.connections(), catalog.rates(), catalog.budgets());
        var merged = ModelPublicationRules.mergeDefinitions(base, publications);
        var bindingIds = merged.bindings().stream().map(binding -> binding.definition().id()).collect(Collectors.toUnmodifiableSet());
        var scope = control.settings().scope();
        var principal = context.authorization().principal();
        var grant = new ControlConfiguration.Grant(principal.subjectName(), principal.subjectId(), principal.kind(), scope.tenantId(),
                scope.workspaceId(), "workspace-ai:" + control.settings().version(), true, context.authorization().scopes(), bindingIds, control.activeBudgetRefs());
        return new ControlConfiguration(merged.enabled(), merged.releaseRef(), merged.limits(), List.of(grant), merged.capabilities(),
                merged.bindings(), merged.connections(), merged.rates(), merged.budgets());
    }

    private static AdmissionException unavailable() {
        return new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE);
    }
}
