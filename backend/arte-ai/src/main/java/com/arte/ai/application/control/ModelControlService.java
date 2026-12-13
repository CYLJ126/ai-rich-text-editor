package com.arte.ai.application.control;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.ExecutionPolicyChecks;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.context.ControlPreparation;
import com.arte.ai.pojo.control.AiEntitlement;
import com.arte.ai.pojo.control.AiExecutionPolicy;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.auth.AiControlConfigurationSource.PreparedConfiguration;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.Objects;
import java.util.function.Function;

/**
 * 模型能力／绑定业务入口
 * <p>
 * 组合发布、资格、预算及政策端口；实际写入由独立事务门控复核。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/30 16:50 ✾
 */
public final class ModelControlService implements CapabilityCatalog, BindingManager {

    private final Object bindingSelectionKey = new Object();

    private record BindingSelection(ExecutionContext context, PreparedConfiguration preparation, ResolvedBinding binding) {
    }

    private final PublishedAiCatalog published;
    private final AiResourceEntitlementService entitlements;
    private final BudgetDefinitionProvider budgets;
    private final AiExecutionPolicyProvider policies;
    private final AiExecutionPolicy ceiling;
    private final Clock clock;

    public ModelControlService(PublishedAiCatalog published, AiResourceEntitlementService entitlements,
                               BudgetDefinitionProvider budgets, AiExecutionPolicyProvider policies,
                               AiExecutionPolicy ceiling, Clock clock) {
        this.published = Objects.requireNonNull(published);
        this.entitlements = Objects.requireNonNull(entitlements);
        this.budgets = Objects.requireNonNull(budgets);
        this.policies = Objects.requireNonNull(policies);
        this.ceiling = Objects.requireNonNull(ceiling);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public Mono<ResolvedBinding> resolve(DefinitionRef binding, DefinitionRef capability, ExecutionContext context) {
        return Mono.deferContextual(values -> {
            BindingSelection selection = values.getOrDefault(bindingSelectionKey, null);
            if (selection != null && selection.context().equals(context)
                    && selection.binding().definition().equals(binding)
                    && selection.binding().capability().definition().equals(capability)
                    && clock.instant().isBefore(context.deadline())
                    && ControlPreparation.findPrepared(values, context).orElse(null) == selection.preparation()) {
                return Mono.just(selection.binding());
            }
            return entitlements.resolve(binding, capability, context).map(AiEntitlement::binding);
        });
    }

    /** Reuse the exact binding while building one request under the same trusted preparation. */
    public static <T> Mono<T> withBinding(BindingManager manager, DefinitionRef binding, DefinitionRef capability,
                                           ExecutionContext context, Function<ResolvedBinding, Mono<T>> work) {
        if (!(manager instanceof ModelControlService control)) {
            return manager.resolve(binding, capability, context).flatMap(work);
        }
        return Mono.deferContextual(values -> {
            var preparation = ControlPreparation.findPrepared(values, context).orElse(null);
            return control.resolve(binding, capability, context).flatMap(resolved -> {
                var result = Mono.defer(() -> work.apply(resolved));
                return preparation == null ? result : result.contextWrite(inside -> inside.put(control.bindingSelectionKey,
                        new BindingSelection(context, preparation, resolved)));
            });
        });
    }

    @Override
    public Mono<CapabilityDescriptor> resolve(DefinitionRef capability, ExecutionContext context) {
        return entitlements.resolveCapability(capability, context);
    }

    @Override
    public Flux<CapabilityDescriptor> discover(CapabilityDescriptor.Kind kind, int limit, ExecutionContext context) {
        return Flux.defer(() -> {
            ContractChecks.range(limit, "limit", 1, 256);
            return entitlements.discover(kind, 256, context).map(value -> value.binding().capability()).distinct().take(limit);
        });
    }

    @Override
    public Mono<Void> validate(InvocationRequest<?> request) {
        return validatedBinding(request).then();
    }

    /** 同一个模型控制器在一次校验中返回已查到的精确绑定，避免第二次读取采用资格。 */
    public static Mono<ResolvedBinding> validateAndResolve(CapabilityCatalog capabilities, BindingManager bindings,
                                                            InvocationRequest<?> request) {
        if (capabilities == bindings && capabilities instanceof ModelControlService models) {
            return models.validatedBinding(request);
        }
        return capabilities.validate(request).then(Mono.defer(() -> bindings.resolve(request.binding(), request.capability(), request.context())));
    }

    private Mono<ResolvedBinding> validatedBinding(InvocationRequest<?> request) {
        return validatedBinding(request, false, Mono::just);
    }

    /** 在同一次控制准备中复用精确模型资格，事务写入和外发仍在各自边界复核。 */
    public static <T> Mono<T> withValidatedBinding(CapabilityCatalog capabilities, BindingManager bindings,
                                                   InvocationRequest<?> request, Function<ResolvedBinding, Mono<T>> work) {
        if (capabilities == bindings && capabilities instanceof ModelControlService models) {
            return models.validatedBinding(request, true, work);
        }
        return validateAndResolve(capabilities, bindings, request).flatMap(work);
    }

    private <T> Mono<T> validatedBinding(InvocationRequest<?> request, boolean reuse, Function<ResolvedBinding, Mono<T>> work) {
        return Mono.deferContextual(values -> published.inSnapshot(request.context(), configuration -> {
            Function<AiEntitlement, Mono<T>> validate = entitlement -> {
                var binding = entitlement.binding();
                if (!(request.input() instanceof GenerationRequest generation)
                        || request.kind() != CapabilityDescriptor.Kind.GENERATION
                        || !(generation.outputFormat() instanceof GenerationRequest.TextOutput)
                        || !generation.tools().isEmpty() && !binding.capability().features().contains(CapabilityDescriptor.Feature.TOOL_CALLS)) {
                    return Mono.error(new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY));
                }
                ExecutionContext current = request.context();
                if (!configuration.releaseRef().equals(current.releaseRef()) || current.budgetRef() == null) {
                    return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
                }
                return budgets.resolve(current.budgetRef(), current, BudgetDefinitionProvider.Operation.EXECUTE)
                        .onErrorMap(AdmissionException.class, error -> error.getResultCode() == ResultCodeEnum.AI_BUDGET_NOT_AVAILABLE
                                ? new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE) : error)
                        .flatMap(budget -> {
                            if (!budget.rate().equals(binding.rate())) {
                                return Mono.error(new AdmissionException(ResultCodeEnum.AI_RATE_MISMATCH));
                            }
                            return policies.current(current).doOnNext(policy -> ExecutionPolicyChecks.require(
                                    new AiAdmissionAuthorizationGuard.Check(request, binding,
                                            values.getOrDefault(com.arte.ai.pojo.context.ContextSnapshot.class, null), null,
                                            AiAdmissionAuthorizationGuard.Boundary.EXTERNAL_SEND), policy.intersect(ceiling), clock))
                                    .then(Mono.defer(() -> work.apply(binding)));
                        });
            };
            return reuse ? entitlements.withResolved(request.binding(), request.capability(), request.context(), validate)
                    : entitlements.resolve(request.binding(), request.capability(), request.context()).flatMap(validate);
        }));
    }
}
