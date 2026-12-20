package com.arte.ai.application.execution;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.control.ModelControlService;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.InvocationTiming;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.application.tool.chat.ToolChatContinuations;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.execution.LiveTextDelta;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.config.AiProperties;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.BudgetReservation;
import com.arte.ai.pojo.budget.BudgetSettlement;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.RateDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.*;
import com.arte.ai.pojo.thinking.ThinkingContracts.Completeness;
import com.arte.ai.pojo.tool.ToolChatStep;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.auth.OutboundInvocationAuthority;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.*;
import com.arte.ai.spi.vision.ChatImages;
import com.arte.core.diagnostics.SafeExceptionDiagnostics;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;

/**
 * 一次 Attempt 的耐久生成处理
 * <p>
 * 只对已证明未执行的瞬时失败创建新的 Attempt；结果未知时禁止重发。
 * 长交互续租与输出提交均读取新 Guard；失去归属即停止，过期执行由数据库原子停止。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 16:14 ✾
 */
@Slf4j
public final class GenerationDispatcher {

    private final AdmissionAuthorization admissionAuthorization;
    private final CapabilityCatalog capabilities;
    private final BindingManager bindings;
    private final PublishedAiCatalog publishedCatalog;
    private final AiAdmissionAuthorizationGuard admissionGuard;
    private final AiExecutionPolicyProvider policies;
    private final ExecutionStore executionStore;
    private ExecutionLookupStore lookups;
    private final ExecutionCancellationMonitor cancellationMonitor;
    private ExecutionAttemptStore attempts;
    private ExecutionCompletionStore completions;
    private ExecutionRecoveryStore expiredExecutions;
    private final ExecutionEventStore executionEventStore;
    private final ExecutionOutboxStore executionOutboxStore;
    private final ContextSnapshotReader contextSnapshotStore;
    private final ExecutionResultStore executionResultStore;
    private final BudgetService budgetService;
    private final ModelGateway modelGateway;
    private final AiProperties aiProperties;
    private final AiExecutionProperties aiExecutionProperties;
    private final Clock clock;
    private final LiveTextNotifier liveTextNotifier;
    private ThinkingSnapshotStore thinkingSnapshots;
    private ProviderContinuationStore providerContinuations;
    private ToolChatRunStore toolChats;
    private ToolChatContinuations toolChatContinuations;
    private ChatImages images;

    public void images(ChatImages access) {
        this.images = access;
    }

    private Mono<Void> authorizeImages(ExecutionContext current, GenerationRequest generation) {
        if (generation.vision() == null) {
            return Mono.empty();
        }
        if (images == null) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY));
        }
        return images.authorize(current, generation.vision());
    }

    public GenerationDispatcher toolChatContinuations(ToolChatContinuations service) {
        this.toolChatContinuations = service;
        return this;
    }
    private DispatchPreparationStore runDispatch;

    public GenerationDispatcher thinkingSnapshots(ThinkingSnapshotStore store) {
        this.thinkingSnapshots = Objects.requireNonNull(store);
        return this;
    }

    public GenerationDispatcher providerContinuations(ProviderContinuationStore store) {
        this.providerContinuations = Objects.requireNonNull(store);
        return this;
    }

    /**
     * 装配时注入；普通聊天不读取 Run。工具生成缺少该权威存储时拒绝。
     */
    public GenerationDispatcher toolChats(ToolChatRunStore runs) {
        this.toolChats = Objects.requireNonNull(runs);
        return this;
    }

    public GenerationDispatcher runDispatch(DispatchPreparationStore store) {
        this.runDispatch = Objects.requireNonNull(store);
        return this;
    }

    public GenerationDispatcher expiredExecutions(ExecutionRecoveryStore store) {
        this.expiredExecutions = Objects.requireNonNull(store);
        return this;
    }

    public GenerationDispatcher executionLookups(ExecutionLookupStore store) {
        this.lookups = Objects.requireNonNull(store);
        return this;
    }

    public GenerationDispatcher executionAttempts(ExecutionAttemptStore store) {
        this.attempts = Objects.requireNonNull(store);
        return this;
    }

    public GenerationDispatcher executionCompletions(ExecutionCompletionStore store) {
        this.completions = Objects.requireNonNull(store);
        return this;
    }

    /**
     * 生产装配显式提供控制面端口，不创建或探测固定配置兼容门面。
     */
    public GenerationDispatcher(AdmissionAuthorization admissionAuthorization, CapabilityCatalog capabilities, BindingManager bindings,
                                PublishedAiCatalog publishedCatalog, AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard,
                                ExecutionStore executionStore, ExecutionEventStore executionEventStore, ExecutionOutboxStore executionOutboxStore,
                                ContextSnapshotReader contextSnapshotStore, ExecutionResultStore executionResultStore, BudgetService budgetService,
                                ModelGateway modelGateway, AiProperties aiProperties, AiExecutionProperties aiExecutionProperties,
                                Clock clock, LiveTextNotifier liveTextNotifier, ExecutionCancellationMonitor cancellationMonitor) {
        this.publishedCatalog = Objects.requireNonNull(publishedCatalog);
        this.liveTextNotifier = liveTextNotifier;
        this.cancellationMonitor = Objects.requireNonNull(cancellationMonitor);
        this.admissionAuthorization = admissionAuthorization;
        this.capabilities = Objects.requireNonNull(capabilities);
        this.bindings = Objects.requireNonNull(bindings);
        this.admissionGuard = Objects.requireNonNull(guard);
        this.policies = Objects.requireNonNull(policies);
        this.executionStore = executionStore;
        this.lookups = executionStore;
        this.attempts = executionStore;
        this.completions = executionStore;
        this.expiredExecutions = executionStore;
        this.executionEventStore = executionEventStore;
        this.executionOutboxStore = executionOutboxStore;
        this.contextSnapshotStore = contextSnapshotStore;
        this.executionResultStore = executionResultStore;
        this.budgetService = budgetService;
        this.modelGateway = modelGateway;
        this.aiProperties = aiProperties;
        this.aiExecutionProperties = aiExecutionProperties;
        this.clock = clock;
        if (aiExecutionProperties.reservationRetention().compareTo(aiProperties.limits().maximumTimeout()) < 0) {
            throw new IllegalArgumentException("Reservation retention must cover maximum execution timeout");
        }
    }

    public Mono<Void> dispatch(OutboxMessage message, ExecutionRuntimeContext runtime) {
        return Mono.defer(() -> {
            if (message.kind() != OutboxMessage.Kind.DISPATCH
                    || !message.invocationId().equals(runtime.execution().executionId())
                    || !message.owner().equals(ExecutionOwners.from(runtime.execution()))) {
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_OWNER_MISMATCH));
            }
            var timing = InvocationTiming.start(runtime.execution(), null);
            timing.mark("DISPATCH_START");
            return executionOutboxStore.validateClaim(message).flatMap(GenerationDispatcher::applied)
                    .then(load(message.owner(), message.invocationId()))
                    .flatMap(invocation -> {
                        timing.mark("DISPATCH_LOADED");
                        if (!(invocation.request().input() instanceof GenerationRequest)) {
                            return Mono.error(new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY));
                        }
                        if (!invocation.request().context().authorization().scopes().containsAll(runtime.execution().authorization().scopes())
                                || !Objects.equals(invocation.request().context().budgetRef(), runtime.execution().budgetRef())
                                || !Objects.equals(invocation.request().context().releaseRef(), runtime.execution().releaseRef())
                                || runtime.execution().deadline().isAfter(invocation.request().options().deadline())) {
                            return Mono.error(new AdmissionException(ResultCodeEnum.AI_OWNER_MISMATCH));
                        }
                        if (invocation.state().terminal()) {
                            log.info("AI dispatch resumes settlement, invocationId={}, traceId={}, state={}, attemptId={}",
                                    message.invocationId(), runtime.execution().traceId(), invocation.state(), invocation.activeAttemptId());
                            return settle(invocation);
                        }
                        if (invocation.activeAttemptId() != null) {
                            return lookups.findAttempt(message.owner(), message.invocationId(), invocation.activeAttemptId())
                                    .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                                    .flatMap(attempt -> {
                                        if (invocation.state() == Invocation.State.QUEUED) {
                                            return settle(invocation).then(Mono.defer(() -> {
                                                if (!clock.instant().isBefore(invocation.request().options().deadline())) {
                                                    return rejectBeforeAttempt(invocation, new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED));
                                                }

                                                if (attempt.attemptNumber() >= aiExecutionProperties.retry().maxAttempts()) {
                                                    return rejectBeforeAttempt(invocation, new AdmissionException(ResultCodeEnum.AI_EXECUTION_LIMIT_EXCEEDED));
                                                }
                                                return attempts.retryNotBefore(message.owner(), message.invocationId(), attempt.attemptId())
                                                        .defaultIfEmpty(attempt.updatedAt().plus(aiExecutionProperties.retry().delay(attempt.attemptId(), attempt.attemptNumber())))
                                                        .flatMap(due -> clock.instant().isBefore(due)
                                                                ? deferred(invocation, Duration.between(clock.instant(), due))
                                                                : start(invocation, message, runtime, timing));
                                            }));
                                        }
                                        if (attempt.dispatch() == Attempt.Dispatch.NOT_STARTED
                                                && attempt.attemptNumber() < Math.min(invocation.request().options().maxAttempts(), aiExecutionProperties.retry().maxAttempts())
                                                && clock.instant().isBefore(invocation.request().options().deadline())) {
                                            return attempts.queueExpiredRetry(version(invocation), aiExecutionProperties.retry().delay(attempt.attemptId(), attempt.attemptNumber())).flatMap(outcome -> {
                                                if (outcome.successful())
                                                    return settle(outcome.value()).then(deferred(outcome.value(),
                                                            aiExecutionProperties.retry().delay(attempt.attemptId(), attempt.attemptNumber())));
                                                if (outcome.code() == StoreOutcome.Code.INVALID_STATE || outcome.code() == StoreOutcome.Code.RECONCILIATION_REQUIRED)
                                                    return recoverExpired(invocation, message);
                                                return applied(outcome).then();
                                            });
                                        }
                                        // 可能已发送的过期执行收敛 UNKNOWN，绝不重新请求模型。
                                        return recoverExpired(invocation, message);
                                    });
                        }
                        return start(invocation, message, runtime, timing);
                    }).doOnError(error -> !(error instanceof DispatchDeferredException.Persisted),
                            error -> log.warn("AI dispatch failed, invocationId={}, traceId={}, messageId={}, code={}, type={}",
                            message.invocationId(), runtime.execution().traceId(), message.messageId(),
                            error instanceof AdmissionException rejected ? rejected.getResultCode().name() : "DISPATCH_FAILED", error.getClass().getName()))
                    .doFinally(signal -> timing.mark("DISPATCH_END_" + signal.name()));
        });
    }

    private Mono<Void> recoverExpired(Invocation invocation, OutboxMessage message) {
        return expiredExecutions.stopExpiredOrDefer(version(invocation), message)
                .switchIfEmpty(Mono.error(DispatchDeferredException.Persisted::new))
                .flatMap(GenerationDispatcher::applied).flatMap(this::settle);
    }

    private Mono<Void> start(Invocation invocation, OutboxMessage message, ExecutionRuntimeContext runtime, InvocationTiming timing) {
        var persisted = invocation.request();
        if (!(persisted.input() instanceof GenerationRequest generation)) {
            return rejectBeforeAttempt(invocation, new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY));
        }
        var entered = new AtomicBoolean();
        return admissionAuthorization.prepare(runtime.execution(), java.util.Set.of(AdmissionAuthorization.INVOKE), true, current -> {
            entered.set(true);
            timing.mark("DISPATCH_AUTH_READY");
            return prepareAndStart(invocation, message, runtime, timing, persisted, generation, current);
        }).onErrorResume(error -> !entered.get() && predictable(error)
                ? rejectBeforeAttempt(invocation, error) : Mono.error(error));
    }

    private Mono<Void> prepareAndStart(Invocation invocation, OutboxMessage message, ExecutionRuntimeContext runtime,
                                       InvocationTiming timing, InvocationRequest<?> persisted, GenerationRequest generation,
                                       com.arte.ai.common.execution.ExecutionContext current) {
        return policies.current(current).flatMap(policy -> Mono.defer(() -> {
                    var request = new InvocationRequest<>(persisted.capability(), persisted.binding(), persisted.kind(),
                            generation, persisted.options(), current);
                    return contextSnapshotStore.findSnapshot(message.owner(), invocation.contextSnapshotId())
                            .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_NOT_FOUND)))
                            .flatMap(snapshot -> {
                                timing.mark("DISPATCH_SNAPSHOT_READY");
                                var validation = ModelControlService.withValidatedBinding(capabilities, bindings, request, binding -> {
                                            timing.mark("DISPATCH_BINDING_READY");
                                            if (!snapshot.messages().equals(generation.messages()) || !snapshot.sources().equals(generation.sources()) || !snapshot.expiresAt().isAfter(clock.instant())) {
                                            throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID);
                                        }
                                        Mono<java.util.Optional<com.arte.ai.pojo.tool.ToolSetSnapshot>> tools;
                                        if (current.parentExecutionId() == null) {
                                            TextInputs.verify(snapshot, binding, ExecutionPolicies.legacy(policy.intersect(ExecutionPolicies.from(aiProperties.limits()))));
                                            tools = Mono.just(java.util.Optional.empty());
                                        } else {
                                            if (toolChats == null)
                                                throw new AdmissionException(ResultCodeEnum.AI_DISPATCH_NOT_ENABLED);
                                            tools = toolChats.snapshot(message.owner(), current.parentExecutionId())
                                                    .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND))).map(root -> {
                                                        com.arte.ai.application.tool.chat.ToolChatInputs.verify(snapshot, root.tools(), ExecutionPolicies.legacy(policy.intersect(ExecutionPolicies.from(aiProperties.limits()))));
                                                        if (!root.model().equals(binding) || !root.tools().descriptions().equals(generation.tools()))
                                                            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
                                                        if (!root.generation().equals(generation.options()))
                                                            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
                                                        return java.util.Optional.of(root.tools());
                                                    });
                                        }
                                    Mono<List<ProviderContinuationRef>> references = current.parentExecutionId() == null
                                            || generation.options().thinkingEffort() == null ? Mono.just(List.of())
                                            : toolChats.step(message.owner(), current.parentExecutionId(), current.executionId())
                                            .filter(step -> step.input() instanceof ToolChatStep.Model model && model.context().equals(snapshot)
                                                    && model.continuations().size() == step.roundIndex())
                                            .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT)))
                                            .map(step -> ((ToolChatStep.Model) step.input()).continuations());
                                    return com.arte.ai.application.context.ChatLineageAccess.requireTools(snapshot.lineage(), current, lookups, admissionAuthorization)
                                            .then(admissionAuthorization.resourceContexts().authorize(generation.sources(), Purpose.DISPATCH, current))
                                            .then(authorizeImages(current, generation))
                                            .then(Mono.fromRunnable(() -> timing.mark("DISPATCH_SOURCES_READY")))
                                            .then(tools.zipWith(references).flatMap(pair -> publishedCatalog.rate(binding.rate(), current).flatMap(rate ->
                                                    admissionGuard.authorize(new AiAdmissionAuthorizationGuard.Check(request, binding, snapshot, pair.getT1().orElse(null), AiAdmissionAuthorizationGuard.Boundary.DISPATCH))
                                                            .map(permit -> new Prepared(request, binding, snapshot, new ExecutionRuntimeContext(current, runtime.cancellation()), rate,
                                                                    pair.getT1().orElse(null), permit, permit.connection().providerId(), pair.getT2())))));
                                });
                                return snapshot.hasSystemMessage()
                                        ? validation.contextWrite(values -> values.put(ContextSnapshot.class, snapshot)) : validation;
                            });
                }))
                .onErrorResume(error -> predictable(error)
                        ? rejectBeforeAttempt(invocation, error).then(Mono.empty()) : Mono.error(error))
                .doOnNext(prepared -> timing.mark("PREFLIGHT_READY"))
                .flatMap(prepared -> withPermit(invocation, message, prepared, () -> {
                    if (executionStore == null && !prepared.permit().supportsReactiveDispatch())
                        return rejectBeforeAttempt(invocation, new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
                    if (prepared.request().context().parentExecutionId() != null && attempts instanceof ExecutionAttemptStore.ReactiveDispatch) {
                        if (runDispatch == null || !prepared.permit().supportsReactiveDispatch())
                            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
                        return startAtomically(invocation, message, prepared, timing,
                                command -> runDispatch.prepareGenerationDispatch(command, () -> requireDispatchReactive(prepared)));
                    }
                    // 自定义预算/Outbox 包装器仍走独立端口，避免绕过其校验或故障恢复行为。
                    if (executionStore instanceof DispatchPreparationStore atomic
                            && budgetService == executionStore && executionOutboxStore == executionStore)
                        return startAtomically(invocation, message, prepared, timing,
                                command -> atomic.prepareDispatch(command, () -> requireDispatch(prepared)));
                    return executionOutboxStore.validateClaim(message).flatMap(GenerationDispatcher::applied)
                            .then(invocation.activeAttemptId() == null ? Mono.just(1)
                                    : lookups.findAttempt(message.owner(), message.invocationId(), invocation.activeAttemptId())
                                    .map(previous -> previous.attemptNumber() + 1))
                            .flatMap(number -> attempts.createAttempt(new ExecutionCommands.CreateAttempt(version(invocation),
                                    CanonicalJson.key(message.invocationId(), "attempt-" + number), message.workerId(), aiExecutionProperties.attemptLease())))
                            .flatMap(GenerationDispatcher::applied)
                            .flatMap(attempt -> new Session(invocation, message, prepared, attempt, timing.withAttempt(attempt.attemptId())).run());
                }));
    }

    private Mono<Void> startAtomically(Invocation invocation, OutboxMessage message, Prepared prepared, InvocationTiming timing,
                                       Function<DispatchPreparationStore.Command, Mono<StoreOutcome<DispatchPreparationStore.PreparedDispatch>>> prepare) {
        var amount = GenerationPricing.amount(prepared.rate(), prepared.snapshot().budget().maxInputTokens(),
                prepared.request().input().options().maxOutputTokens());
        return (invocation.activeAttemptId() == null ? Mono.just(1)
                : lookups.findAttempt(message.owner(), message.invocationId(), invocation.activeAttemptId())
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                .map(previous -> previous.attemptNumber() + 1))
                .flatMap(number -> {
                    long started = System.nanoTime();
                    timing.mark("DISPATCH_PREPARATION_STARTED");
                    DispatchPreparationStore.Command command = new DispatchPreparationStore.Command(version(invocation), message,
                            CanonicalJson.key(message.invocationId(), "attempt-" + number), aiExecutionProperties.attemptLease(),
                            new DispatchPreparationStore.Charge(amount, prepared.binding().rate(), aiExecutionProperties.reservationRetention()));
                    return prepare.apply(command)
                            .doOnNext(result -> {
                                if (result.successful()) timing.mark("DISPATCH_PREPARATION_COMMITTED", started, 0);
                            });
                })
                .flatMap(GenerationDispatcher::applied)
                .onErrorResume(AdmissionException.class, error -> confirmedPlanUnavailable(prepared, error)
                        ? rejectBeforeAttempt(invocation, error).then(Mono.empty()) : Mono.error(error))
                .onErrorResume(AccessDeniedException.class, error -> !prepared.snapshot().sources().isEmpty()
                        ? rejectBeforeAttempt(invocation, error).then(Mono.empty()) : Mono.error(error))
                .flatMap(result -> new Session(result.invocation(), message, prepared, result.attempt(),
                        timing.withAttempt(result.attempt().attemptId())).run(result));
    }

    private void requireDispatch(Prepared prepared) {
        prepared.permit().requireInCurrentTransaction(prepared.request());
        admissionAuthorization.resourceContexts().requireInCurrentTransaction(prepared.snapshot().sources().stream()
                .map(source -> source.resource()).toList(), Purpose.DISPATCH, prepared.request().context());
    }

    private Mono<Void> requireDispatchReactive(Prepared prepared) {
        return prepared.permit().requireInReactiveTransaction(prepared.request())
                .then(admissionAuthorization.resourceContexts().requireInReactiveTransaction(prepared.snapshot().sources().stream()
                        .map(source -> source.resource()).toList(), Purpose.DISPATCH, prepared.request().context()));
    }

    private Mono<Void> deferred(Invocation invocation, Duration delay) {
        var remaining = Duration.between(clock.instant(), invocation.request().options().deadline());
        return Mono.error(new DispatchDeferredException(delay.compareTo(remaining) > 0 ? remaining : delay));
    }

    private Mono<Void> withPermit(Invocation invocation, OutboxMessage message, Prepared prepared, Supplier<Mono<Void>> work) {
        if (!aiExecutionProperties.dispatchLimits().enabled()) return Mono.defer(work);
        if (!(executionOutboxStore instanceof DispatchLimitStore limits))
            return Mono.error(new IllegalStateException("Dispatch limit store required"));
        // 同一连接的不同绑定版本共享模型额度；不包含 URL 或凭据。
        String modelKey = CanonicalJson.key(prepared.binding().connection().id(), prepared.binding().remoteOperation());
        return Mono.usingWhen(Mono.just(message), ignored -> limits.acquireDispatchPermit(message, modelKey,
                        aiExecutionProperties.dispatchLimits()).flatMap(decision -> {
                    if (decision.granted()) return Mono.defer(work);
                    if (decision.rateWindowReaches(invocation.request().options().deadline())) {
                        return executionOutboxStore.validateClaim(message).flatMap(GenerationDispatcher::applied)
                                .then(Mono.defer(() -> completeBeforeDispatch(invocation, Invocation.State.TIMED_OUT,
                                        "DISPATCH_QUEUE_TIMEOUT", ExecutionError.Phase.DISPATCH)));
                    }
                    return attempts.queue(version(invocation)).flatMap(GenerationDispatcher::applied)
                            .flatMap(queued -> deferred(queued, decision.retryAfter()));
                }),
                limits::releaseDispatchPermit, (ignored, error) -> limits.releaseDispatchPermit(message), limits::releaseDispatchPermit);
    }

    private record Prepared(InvocationRequest<GenerationRequest> request, ResolvedBinding binding,
                            ContextSnapshot snapshot, ExecutionRuntimeContext runtime, RateDefinition rate,
                            com.arte.ai.pojo.tool.ToolSetSnapshot tools, AiAdmissionAuthorizationGuard.Permit permit,
                            String providerId, List<ProviderContinuationRef> continuations) {
    }

    private Mono<Void> rejectBeforeAttempt(Invocation invocation, Throwable error) {
        var state = error instanceof AdmissionException rejected && rejected.getResultCode() == ResultCodeEnum.AI_DEADLINE_EXCEEDED
                ? Invocation.State.TIMED_OUT : Invocation.State.FAILED;
        var code = error instanceof AdmissionException rejected ? rejected.getResultCode().name() : "AUTHORIZATION_DENIED";
        var phase = error instanceof AccessDeniedException ? ExecutionError.Phase.AUTHORIZATION : ExecutionError.Phase.VALIDATION;
        return completeBeforeDispatch(invocation, state, code, phase);
    }

    private Mono<Void> completeBeforeDispatch(Invocation invocation, Invocation.State state, String code, ExecutionError.Phase phase) {
        var fact = new ExecutionError(code, phase, false, ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN,
                invocation.request().context().traceId());
        var terminal = new ExecutionPayload.Terminal(state, null, fact);
        var completion = invocation.activeAttemptId() == null
                ? completions.commitCompletion(new ExecutionCommands.CompleteBeforeAttempt(version(invocation), "dispatch-preflight", terminal))
                : completions.stopQueued(version(invocation), terminal);
        return completion.flatMap(GenerationDispatcher::applied)
                .doOnNext(value -> log.warn("AI preflight rejection committed, invocationId={}, traceId={}, state={}, code={}, phase={}",
                        value.request().context().executionId(), value.request().context().traceId(), value.state(), code, fact.phase())).then();
    }

    private static boolean confirmedPlanUnavailable(Prepared prepared, AdmissionException error) {
        return error.getResultCode() == ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE
                && (prepared.snapshot().assistant() != null || prepared.request().options().spendLimit() != null);
    }

    private static boolean predictable(Throwable error) {
        return error instanceof AdmissionException || error instanceof AccessDeniedException || error instanceof IllegalArgumentException;
    }

    private Mono<Invocation> load(ExecutionOwner owner, String id) {
        return lookups.find(owner, id).switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    private static ExecutionCommands.Version version(Invocation invocation) {
        return new ExecutionCommands.Version(ExecutionOwners.from(invocation.request().context()),
                invocation.request().context().executionId(), invocation.version());
    }

    private static <T> Mono<T> applied(StoreOutcome<T> value) {
        return value.successful() ? Mono.just(value.value()) : Mono.error(AdmissionException.fromStoreRejection(value.code()));
    }

    /**
     * 终态后结算失败可通过同一个 Outbox 重投恢复；时间与防重键取自耐久事实，不随重投变化。
     */
    private Mono<Void> settle(Invocation invocation) {
        if (invocation.activeAttemptId() == null) {
            return Mono.empty();
        }
        var owner = ExecutionOwners.from(invocation.request().context());
        return lookups.findAttempt(owner, invocation.request().context().executionId(), invocation.activeAttemptId())
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                .flatMap(attempt -> attempt.budgetReservationId() == null ? Mono.empty()
                        : budgetService.reservation(owner, attempt.budgetReservationId())
                        .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                        .flatMap(reservation -> {
                            if (reservation.state() != BudgetReservation.State.RESERVED) {
                                return Mono.empty();
                            }
                            boolean notSent = attempt.dispatch() == Attempt.Dispatch.NOT_STARTED;
                            boolean noExecution = attempt.error() != null && attempt.error().certainty() == ExecutionError.Certainty.KNOWN
                                    && attempt.error().sideEffect() == ExecutionError.SideEffect.NONE;
                            boolean release = notSent || noExecution;
                            boolean reported = (invocation.state() == Invocation.State.SUCCEEDED
                                    || invocation.error() != null && invocation.error().code().equals("MODEL_OUTPUT_INCOMPLETE"))
                                    && GenerationPricing.known(attempt.usage());
                            return publishedCatalog.historicalRate(owner.tenantId(), reservation.rateVersion()).flatMap(price -> {
                                var charge = release ? GenerationPricing.amount(price, 0, 0)
                                        : reported ? GenerationPricing.amount(price, attempt.usage().inputTokens(), attempt.usage().outputTokens()) : null;
                                var state = release ? BudgetSettlement.State.RELEASED
                                        : reported ? BudgetSettlement.State.SETTLED : BudgetSettlement.State.PENDING_RECONCILIATION;
                                com.arte.ai.pojo.budget.Money providerCharge = null;
                                if (!release && reported && invocation.request().input() instanceof GenerationRequest generation
                                        && generation.vision() != null) {
                                    providerCharge = charge;
                                    ExecutionOptions.SpendLimit spendLimit = invocation.request().options().spendLimit();
                                    java.math.BigDecimal ceiling = spendLimit == null ? reservation.reserved().amount()
                                            : spendLimit.maximum().amount().min(reservation.reserved().amount());
                                    charge = new com.arte.ai.pojo.budget.Money(charge.amount().min(ceiling), charge.currency());
                                }
                                BudgetSettlement settlement = new BudgetSettlement(CanonicalJson.key(attempt.attemptId(), "dispatch-settlement"),
                                        reservation.reservationId(), state, attempt.usage(), charge, attempt.updatedAt(), providerCharge);
                                var evidence = notSent ? BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED
                                        : noExecution ? BudgetCommands.Evidence.PROVEN_NO_EXECUTION : reported ? BudgetCommands.Evidence.PROVIDER_BILL : BudgetCommands.Evidence.UNKNOWN_COST;
                                return budgetService.settle(new BudgetCommands.Settle(owner, reservation.version(), settlement, evidence,
                                                release ? "attempt:" + attempt.attemptId()
                                                        : reported ? "provider-usage:" + attempt.attemptId() : null))
                                        .flatMap(GenerationDispatcher::applied)
                                        .doOnNext(value -> {
                                            if (value.state() == BudgetReservation.State.PENDING_RECONCILIATION) {
                                                log.warn("AI budget requires reconciliation, invocationId={}, traceId={}, attemptId={}, reservationId={}, invocationState={}, dispatch={}, usageBasis={}",
                                                        invocation.request().context().executionId(), invocation.request().context().traceId(), attempt.attemptId(),
                                                        reservation.reservationId(), invocation.state(), attempt.dispatch(), attempt.usage().basis());
                                            } else {
                                                log.info("AI budget settlement committed, invocationId={}, traceId={}, attemptId={}, reservationId={}, state={}, evidence={}",
                                                        invocation.request().context().executionId(), invocation.request().context().traceId(), attempt.attemptId(),
                                                        reservation.reservationId(), value.state(), evidence);
                                            }
                                        }).then();
                            });
                        }));
    }

    private final class Session {
        final Invocation initial;
        final OutboxMessage message;
        final Prepared prepared;
        final Attempt claimed;
        final InvocationTiming timing;
        final AtomicBoolean firstTextReceived = new AtomicBoolean();
        final AtomicBoolean firstTextCommitted = new AtomicBoolean();
        final AtomicBoolean completed = new AtomicBoolean();
        final StringBuilder text = new StringBuilder();
        ThinkingCapture thinking;
        ProviderContinuationMaterial continuationMaterial;
        String continuationFailure;
        Usage usage = Usage.unknown();
        GenerationSignal terminal;
        long batchNumber;
        boolean hasTextDelta;
        int liveTextOffset;
        boolean liveTextEnded;

        Session(Invocation initial, OutboxMessage message, Prepared prepared, Attempt claimed, InvocationTiming timing) {
            this.timing = timing;
            timing.mark("ATTEMPT_CREATED");
            this.initial = initial;
            this.message = message;
            this.prepared = prepared;
            this.claimed = claimed;
        }

        Mono<Void> run() {
            return run(null);
        }

        Mono<Void> run(DispatchPreparationStore.PreparedDispatch atomic) {
            Mono<Void> work = (atomic == null ? reserveAndSend() : sendPrepared(atomic)).onErrorResume(AdmissionException.class, error -> {
                if (atomic == null && confirmedPlanUnavailable(prepared, error)) {
                    return finish(new GenerationSignal.Failure(new ExecutionError(error.getResultCode().name(),
                            ExecutionError.Phase.AUTHORIZATION, false, ExecutionError.SideEffect.NONE,
                            ExecutionError.Certainty.KNOWN, prepared.request().context().traceId()), Usage.unknown(), null));
                }
                if (error.getResultCode() != ResultCodeEnum.AI_INSUFFICIENT_BUDGET) {
                    return Mono.error(error);
                }
                return finish(new GenerationSignal.Failure(new ExecutionError("INSUFFICIENT_BUDGET",
                        ExecutionError.Phase.ADMISSION, false, ExecutionError.SideEffect.NONE,
                        ExecutionError.Certainty.KNOWN, prepared.request().context().traceId()), Usage.unknown(), null));
            });
            work = work.onErrorResume(AccessDeniedException.class, error -> atomic == null && !prepared.snapshot().sources().isEmpty()
                    ? finish(new GenerationSignal.Failure(new ExecutionError("SOURCE_UNAVAILABLE", ExecutionError.Phase.AUTHORIZATION,
                    false, ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, prepared.request().context().traceId()),
                    Usage.unknown(), null)) : Mono.error(error));
            // 定时提示可合并，仍按当前租约和 fencing 判定是否允许续期。
            var heartbeats = Flux.interval(aiExecutionProperties.attemptLease().dividedBy(3))
                    .onBackpressureLatest()
                    .concatMap(ignored -> completed.get() ? Mono.empty()
                            : load(message.owner(), message.invocationId()).flatMap(value ->
                                    value.state().terminal() ? Mono.empty()
                                            : guarded(guard -> attempts.renewLease(guard, aiExecutionProperties.attemptLease()), 3).then()), 1)
                    .then();
            // 同节点定时检查共用同库的新鲜读取，提示仍按调用立即核对。
            var cancellations = cancellationMonitor.watch(message.owner(), message.invocationId(), () -> !completed.get(),
                    () -> prepared.runtime().cancellation().cancel("USER_CANCELLED"));
            return Mono.firstWithSignal(work, heartbeats, cancellations)
                    .onErrorResume(AdmissionException.class, error -> {
                        // 仅恢复未派发取消造成的版本／fencing 竞争；结算或租约故障仍交由 Outbox 重投。
                        if (completed.get() || !java.util.Set.of(ResultCodeEnum.AI_VERSION_CONFLICT,
                                ResultCodeEnum.AI_LEASE_LOST, ResultCodeEnum.AI_INVALID_STATE).contains(error.getResultCode())) {
                            return Mono.error(error);
                        }
                        return executionOutboxStore.validateClaim(message).flatMap(GenerationDispatcher::applied)
                                .then(load(message.owner(), message.invocationId())).flatMap(current ->
                                        current.state() == Invocation.State.CANCELLED ? settle(current) : Mono.error(error));
                    });
        }

        Mono<Void> sendPrepared(DispatchPreparationStore.PreparedDispatch atomic) {
            if (!atomic.ready()) return Mono.error(new AdmissionException(ResultCodeEnum.AI_INSUFFICIENT_BUDGET));
            timing.mark("BUDGET_RESERVED");
            timing.mark("DISPATCH_MARKED");
            return consume(new GatewayCall<>(prepared.request(), prepared.binding(), atomic.attempt(), prepared.runtime()))
                    .flatMap(this::finish);
        }

        Mono<Void> reserveAndSend() {
            var pricing = prepared.rate();
            var amount = GenerationPricing.amount(pricing, prepared.snapshot().budget().maxInputTokens(),
                    prepared.request().input().options().maxOutputTokens());
            return guarded(guard -> budgetService.reserve(new BudgetCommands.Reserve(guard,
                    CanonicalJson.key(claimed.attemptId(), "reservation"), amount, prepared.binding().rate(),
                    aiExecutionProperties.reservationRetention())), 3)
                    .doOnNext(ignored -> timing.mark("BUDGET_RESERVED"))
                    .then(executionOutboxStore.validateClaim(message).flatMap(GenerationDispatcher::applied))
                    .then(guarded(this::markDispatch, 3))
                    .doOnNext(ignored -> timing.mark("DISPATCH_MARKED"))
                    .flatMap(attempt -> consume(new GatewayCall<>(prepared.request(), prepared.binding(), attempt, prepared.runtime())))
                    .flatMap(this::finish);
        }

        private Mono<StoreOutcome<Attempt>> markDispatch(ExecutionCommands.Guard guard) {
            var command = new ExecutionCommands.Dispatch(guard, CanonicalJson.key(claimed.attemptId(), "remote-request"));
            if (attempts instanceof ExecutionAttemptStore.ReactiveDispatch reactive && prepared.permit().supportsReactiveDispatch()) {
                return reactive.markGenerationDispatch(command, () -> requireDispatchReactive(prepared));
            }
            return executionStore.markDispatch(command, () -> requireDispatch(prepared));
        }

        <T> Mono<T> guarded(Function<ExecutionCommands.Guard, Mono<StoreOutcome<T>>> operation, int retries) {
            return load(message.owner(), message.invocationId()).flatMap(invocation ->
                    lookups.findAttempt(message.owner(), message.invocationId(), claimed.attemptId())
                            .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                            .flatMap(attempt -> {
                                if (!attempt.workerId().equals(claimed.workerId()) || attempt.fencingToken() != claimed.fencingToken()) {
                                    log.warn("AI attempt ownership lost, invocationId={}, attemptId={}, workerId={}, expectedFencingToken={}, currentFencingToken={}",
                                            message.invocationId(), claimed.attemptId(), claimed.workerId(), claimed.fencingToken(), attempt.fencingToken());
                                    return Mono.error(new AdmissionException(ResultCodeEnum.AI_LEASE_LOST));
                                }
                                return operation.apply(ExecutionCommands.Guard.from(message.owner(), invocation, attempt))
                                        .flatMap(outcome -> {
                                            if (outcome.code() == StoreOutcome.Code.VERSION_CONFLICT && retries > 0) {
                                                log.debug("AI guarded write retries version conflict, invocationId={}, attemptId={}, retriesRemaining={}",
                                                        message.invocationId(), claimed.attemptId(), retries);
                                                return guarded(operation, retries - 1);
                                            }
                                            if (!outcome.successful()) {
                                                log.warn("AI guarded write rejected, invocationId={}, traceId={}, attemptId={}, code={}",
                                                        message.invocationId(), timing.traceId(), claimed.attemptId(), outcome.code());
                                            }
                                            return applied(outcome);
                                        });
                            }));
        }

        private boolean canDelegateTranslationSourceCheck(GatewayCall<GenerationRequest> call) {
            var action = prepared.snapshot().preparedAction();
            var sources = prepared.snapshot().sources();
            if (prepared.tools() != null || call.runtime().execution().parentExecutionId() != null
                    || action == null || !"translate".equals(action.id()) || sources.size() != 1) {
                return false;
            }
            var reference = sources.getFirst().resource();
            return ARTICLE.value().equals(reference.resourceType()) && reference.draftId() == null;
        }

        private Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call) {
            if (prepared.tools() == null) return modelGateway.generate(call);
            if (call.request().input().options().thinkingEffort() == null) return modelGateway.generate(call, prepared.tools());
            if (toolChatContinuations == null) {
                return Flux.error(GenerationException.beforeSend("PROVIDER_CONTINUATION_STORAGE_UNAVAILABLE"));
            }
            return toolChatContinuations.requireFresh(prepared.snapshot(), call.runtime().execution())
                    .thenMany(Flux.defer(() -> modelGateway.generate(call, prepared.tools(), prepared.continuations())));
        }

        Mono<GenerationSignal> consume(GatewayCall<GenerationRequest> call) {
            if (thinkingSnapshots != null && initial.thinkingEnabled()) {
                thinking = new ThinkingCapture(message.invocationId(), claimed.attemptId());
            }
            var gatewayTerminal = new AtomicBoolean();
            var signals = Flux.defer(() -> {
                        timing.mark("GATEWAY_SUBSCRIBED");
                        Mono<Void> sourceCheck = Mono.defer(() -> admissionAuthorization.resourceContexts()
                                .authorize(prepared.snapshot().sources(), Purpose.EXTERNAL_SEND, prepared.request().context()));
                        Flux<GenerationSignal> output = com.arte.ai.application.context.ChatLineageAccess
                                .requireTools(prepared.snapshot().lineage(), prepared.request().context(), lookups, admissionAuthorization)
                                .thenMany(Flux.defer(() -> {
                                    if (canDelegateTranslationSourceCheck(call)) {
                                        return modelGateway.generateWithSourceCheck(call, sourceCheck);
                                    }
                                    return sourceCheck.thenMany(Flux.defer(() -> generate(call)));
                                }));
                        if (attempts instanceof ExecutionAttemptStore.GenerationSendFence fence) {
                            output = output.contextWrite(context -> OutboundInvocationAuthority.bind(context,
                                    Mono.defer(() -> fence.requireGenerationSend(message, call.attempt()))));
                        }
                        if (prepared.snapshot().assistant() != null || !prepared.snapshot().sources().isEmpty()
                                || prepared.request().options().spendLimit() != null) {
                            return output.contextWrite(context -> context.put(ContextSnapshot.class, prepared.snapshot()));
                        }
                        return output;
                    }).doOnNext(signal -> {
                        if (signal instanceof GenerationSignal.Delta(GenerationEvent.TextDelta delta)) {
                            if (firstTextReceived.compareAndSet(false, true)) timing.mark("FIRST_TEXT_DELTA");
                            preview(delta.text());
                        } else if (signal instanceof GenerationSignal.ThinkingText delta) {
                            if (thinking != null) thinking.append(delta.text(), delta.kind());
                        } else if (signal instanceof GenerationSignal.ContinuationCaptured captured) {
                            if (gatewayTerminal.get() || continuationMaterial != null || continuationFailure != null)
                                throw GenerationException.output("INVALID_PROVIDER_CONTINUATION");
                            continuationMaterial = captured.material();
                        } else if (signal instanceof GenerationSignal.ContinuationIssue issue) {
                            if (gatewayTerminal.get() || continuationMaterial != null || continuationFailure != null)
                                throw GenerationException.output("INVALID_PROVIDER_CONTINUATION");
                            continuationFailure = issue.code();
                        } else if (!(signal instanceof GenerationSignal.Delta)) {
                            liveTextEnded = true;
                            gatewayTerminal.set(true);
                        }
                    }).takeUntilOther(call.runtime().cancellation().signal())
                    .concatWith(Flux.defer(() -> call.runtime().cancellation().isCancelled() && !gatewayTerminal.get()
                            ? Flux.just(failure("INVOCATION_CANCELLED")) : Flux.empty()))
                    .doOnComplete(() -> timing.mark("GATEWAY_COMPLETED"))
                    .onErrorResume(error -> {
                        if (error instanceof GenerationException known) {
                            log.warn("AI gateway flow rejected, invocationId={}, traceId={}, attemptId={}, code={}, phase={}, type={}",
                                    message.invocationId(), timing.traceId(), claimed.attemptId(), known.error(timing.traceId()).code(),
                                    known.error(timing.traceId()).phase(), error.getClass().getName());
                        } else if (error instanceof TimeoutException || error instanceof java.util.concurrent.CancellationException) {
                            log.warn("AI gateway flow stopped, invocationId={}, traceId={}, attemptId={}, deadline={}, observedAt={}, type={}",
                                    message.invocationId(), timing.traceId(), claimed.attemptId(), call.runtime().execution().deadline(), clock.instant(), error.getClass().getName());
                        } else {
                            log.error("AI gateway flow interrupted, invocationId={}, traceId={}, attemptId={}, type={}",
                                    message.invocationId(), timing.traceId(), claimed.attemptId(), error.getClass().getName(), SafeExceptionDiagnostics.forLogging(error));
                        }
                        if (error instanceof AccessDeniedException && (!prepared.snapshot().sources().isEmpty()
                                || prepared.snapshot().lineage() != null && prepared.snapshot().lineage().toolRestricted())
                                || error instanceof AdmissionException admission && confirmedPlanUnavailable(prepared, admission)) {
                            return Flux.just(new GenerationSignal.Failure(new ExecutionError("SOURCE_UNAVAILABLE",
                                    ExecutionError.Phase.AUTHORIZATION, false, ExecutionError.SideEffect.NONE,
                                    ExecutionError.Certainty.KNOWN, prepared.request().context().traceId()), Usage.unknown(), null));
                        }
                        if (!call.runtime().cancellation().isCancelled() && error instanceof GenerationException known) {
                            return Flux.just(new GenerationSignal.Failure(known.error(prepared.request().context().traceId()), usage, null));
                        }
                        return Flux.just(failure(call.runtime().cancellation().isCancelled() ? "INVOCATION_CANCELLED" : "PROVIDER_FLOW_INTERRUPTED"));
                    });
            var answer = GenerationOutputBatches.batch(signals.filter(signal -> !(signal instanceof GenerationSignal.ThinkingText)
                            && !(signal instanceof GenerationSignal.ContinuationCaptured) && !(signal instanceof GenerationSignal.ContinuationIssue)))
                    .concatMap(this::saveBatch, 1)
                    .then(Mono.defer(() -> Mono.just(terminal == null ? failure("MISSING_GENERATION_TERMINAL") : terminal)))
                    .timeout(Duration.between(clock.instant(), prepared.runtime().execution().deadline()).isNegative()
                            ? Duration.ofMillis(1) : Duration.between(clock.instant(), prepared.runtime().execution().deadline()).plusMillis(1))
                    .onErrorResume(TimeoutException.class, error -> Mono.just(failure("INVOCATION_TIMED_OUT")))
                    .onErrorResume(GenerationException.class, error -> Mono.just(new GenerationSignal.Failure(
                            error.error(prepared.request().context().traceId()), usage, null)))
                    .flatMap(ending -> saveProviderContinuation(call, ending));
            return thinking == null ? answer : captureThinking(answer);
        }

        Mono<GenerationSignal> saveProviderContinuation(GatewayCall<GenerationRequest> call, GenerationSignal ending) {
            var material = continuationMaterial;
            continuationMaterial = null;
            if (prepared.tools() == null || call.request().input().options().thinkingEffort() == null
                    || !(ending instanceof GenerationSignal.Result result) || !result.result().complete())
                return Mono.just(ending);
            var model = result.result();
            boolean awaitsTools = model.finishReason() == ModelResult.FinishReason.TOOL_CALLS;
            if (material == null || model.outputs().size() != 1
                    || !material.messageDigest().equals(CanonicalJson.digest(model.outputs().getFirst())))
                return Mono.just(awaitsTools ? blockContinuation(model, continuationFailure == null
                        ? GenerationSignal.ContinuationIssue.MISSING.code() : continuationFailure) : ending);
            var unavailable = Mono.<GenerationSignal>fromSupplier(() -> awaitsTools
                    ? blockContinuation(model, "PROVIDER_CONTINUATION_STORAGE_UNAVAILABLE") : ending);
            var remaining = Duration.between(clock.instant(), call.runtime().execution().deadline());
            if (providerContinuations == null || remaining.isNegative() || remaining.isZero()) return unavailable;
            var scope = ProviderContinuationStore.Scope.from(call, prepared.permit().connection());
            return guarded(guard -> providerContinuations.save(guard, scope, material), 1).map(reference -> ending)
                    .timeout(remaining, unavailable)
                    .switchIfEmpty(unavailable)
                    .onErrorResume(error -> awaitsTools && error instanceof GenerationException
                            && "PROVIDER_CONTINUATION_LIMIT_EXCEEDED".equals(error.getMessage())
                            ? Mono.fromSupplier(() -> blockContinuation(model, error.getMessage())) : unavailable);
        }

        private GenerationSignal blockContinuation(ModelResult model, String code) {
            continuationFailure = code;
            var outputs = model.outputs().stream().filter(message -> !message.content().isEmpty())
                    .map(message -> new ChatMessage(message.messageId(), message.role(), message.content(), List.of(), null)).toList();
            return new GenerationSignal.Result(new ModelResult(model.resultId(), model.model(), outputs, ModelResult.FinishReason.OTHER,
                    false, model.structuredOutput(), model.usage(), model.sources()));
        }

        Mono<GenerationSignal> captureThinking(Mono<GenerationSignal> answer) {
            var done = Sinks.<GenerationSignal>one();
            return Mono.zip(answer.doOnNext(done::tryEmitValue),
                            Flux.interval(Duration.ofMillis(400)).onBackpressureLatest()
                                    .concatMap(ignored -> saveThinking(null), 1)
                                    .takeUntilOther(done.asMono()).then(Mono.just(Boolean.TRUE)))
                    .flatMap(pair -> {
                        var ending = pair.getT1();
                        var completeness = ending instanceof GenerationSignal.Result result && result.result().complete()
                                ? Completeness.COMPLETE
                                : Completeness.INCOMPLETE;
                        return saveThinking(completeness).thenReturn(ending);
                    });
        }

        Mono<Void> saveThinking(Completeness completeness) {
            return Mono.defer(() -> {
                var remaining = Duration.between(clock.instant(), prepared.runtime().execution().deadline());
                if (remaining.isNegative() || remaining.isZero()) return Mono.empty();
                var checkpoint = thinking.checkpoint(completeness);
                if (checkpoint == null) return Mono.empty();
                var timeout = remaining.compareTo(Duration.ofMillis(750)) < 0 ? remaining : Duration.ofMillis(750);
                return guarded(guard -> thinkingSnapshots.save(guard, checkpoint.version(), checkpoint.snapshot()), 1)
                        .timeout(timeout)
                        .doOnNext(thinking::saved)
                        .then()
                        .onErrorResume(error -> {
                            log.debug("AI thinking snapshot could not be saved, invocationId={}, attemptId={}, type={}",
                                    message.invocationId(), claimed.attemptId(), error.getClass().getSimpleName());
                            return Mono.empty();
                        });
            });
        }

        void preview(String value) {
            if (liveTextNotifier == null || liveTextEnded || completed.get() || prepared.runtime().cancellation().isCancelled()
                    || !clock.instant().isBefore(prepared.runtime().execution().deadline())) return;
            if (liveTextOffset + value.length() > com.arte.ai.common.validation.ContractChecks.MAX_TEXT_CHARS) {
                liveTextEnded = true;
                return;
            }
            // 大片段只做有界拆分，不增加定时等待，也不切断 UTF-16 代理对。
            for (int start = 0; start < value.length(); ) {
                int end = Math.min(value.length(), start + LiveTextDelta.MAX_CHARS);
                if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
                liveTextNotifier.emit(new LiveTextDelta(message.owner(), message.invocationId(), claimed.attemptId(),
                        liveTextOffset + start, value.substring(start, end)));
                start = end;
            }
            liveTextOffset += value.length();
        }

        Mono<Void> saveBatch(List<GenerationSignal> signals) {
            return Mono.defer(() -> {
                var deltas = new java.util.ArrayList<GenerationEvent>();
                for (var signal : signals) {
                    if (terminal != null) {
                        throw GenerationException.output("SIGNAL_AFTER_GENERATION_TERMINAL");
                    }
                    if (signal instanceof GenerationSignal.Delta(GenerationEvent event)) {
                        if (event instanceof GenerationEvent.TextDelta(String text1)) {
                            if (text.length() + text1.length() > com.arte.ai.common.validation.ContractChecks.MAX_TEXT_CHARS) {
                                throw GenerationException.output("OUTPUT_LIMIT_EXCEEDED");
                            }
                            text.append(text1);
                            hasTextDelta = true;
                        } else if (event instanceof GenerationEvent.ToolCallDelta && prepared.tools() == null) {
                            throw GenerationException.output("UNSUPPORTED_PROVIDER_OUTPUT");
                        } else if (event instanceof GenerationEvent.UsageReported(Usage usage1)) {
                            usage = usage1;
                        }
                        deltas.add(event);
                    } else {
                        terminal = signal;
                    }
                }
                if (deltas.isEmpty()) {
                    return Mono.empty();
                }
                String batchKey = claimed.attemptId() + ":" + batchNumber++;
                long started = System.nanoTime();
                return guarded(guard -> executionEventStore.appendBatch(new ExecutionCommands.Append(guard, batchKey,
                        List.of(new ExecutionPayload.OutputBatch(deltas)))), 3).doOnNext(events -> {
                    long sequence = events.getFirst().sequence();
                    if (deltas.stream().anyMatch(GenerationEvent.TextDelta.class::isInstance)
                            && firstTextCommitted.compareAndSet(false, true))
                        timing.mark("FIRST_OUTPUT_COMMITTED", started, sequence);
                    timing.batch("OUTPUT_BATCH_COMMITTED", started, sequence);
                }).then();
            });
        }

        GenerationSignal.Failure failure(String code) {
            return new GenerationSignal.Failure(new ExecutionError(code, ExecutionError.Phase.INVOCATION, false,
                    ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN,
                    prepared.request().context().traceId()), usage, null);
        }

        Mono<Void> finish(GenerationSignal ending) {
            return Mono.defer(() -> {
                if (ending instanceof GenerationSignal.Failure failure
                        && failure.error().sideEffect() == ExecutionError.SideEffect.NONE
                        && ResultCodeEnum.AI_LEASE_LOST.name().equals(failure.error().code())) {
                    // 权威已转移。旧 Worker 只停止，终态和结算交给现任领取者恢复。
                    return Mono.error(AdmissionException.fromStoreRejection(StoreOutcome.Code.LEASE_LOST));
                }
                var result = ending instanceof GenerationSignal.Result(ModelResult result1) ? result1
                        : ((GenerationSignal.Failure) ending).partialResult();
                var finalUsage = ending instanceof GenerationSignal.Result(ModelResult result1) ? result1.usage()
                        : ((GenerationSignal.Failure) ending).usage();
                if (ending instanceof GenerationSignal.Failure failure && failure.error().sideEffect() == ExecutionError.SideEffect.NONE
                        && (result != null || batchNumber > 0 || liveTextOffset > 0 || thinking != null && thinking.received())) {
                    return finish(new GenerationSignal.Failure(new ExecutionError(failure.error().code(), failure.error().phase(), false,
                            ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN, failure.error().correlationId()), finalUsage, result));
                }
                if (ending instanceof GenerationSignal.Failure failure && failure.partialResult() == null
                        && failure.error().retryable() && failure.error().certainty() == ExecutionError.Certainty.KNOWN
                        && failure.error().sideEffect() == ExecutionError.SideEffect.NONE
                        && claimed.attemptNumber() < Math.min(prepared.request().options().maxAttempts(), aiExecutionProperties.retry().maxAttempts())
                        && !prepared.runtime().cancellation().isCancelled()
                        && clock.instant().plus(aiExecutionProperties.retry().delay(claimed.attemptId(), claimed.attemptNumber()))
                        .isBefore(prepared.request().options().deadline())) {
                    return guarded(guard -> attempts.queueRetry(new ExecutionCommands.FailAttempt(guard,
                                    Attempt.State.FAILED, failure.error(), finalUsage),
                            aiExecutionProperties.retry().delay(claimed.attemptId(), claimed.attemptNumber())), 3)
                            .doOnNext(ignored -> completed.set(true))
                            .flatMap(queued -> settle(queued).then(deferred(queued,
                                    aiExecutionProperties.retry().delay(claimed.attemptId(), claimed.attemptNumber()))));
                }
                // 取消可能在供应商聚合终态之前切断流；只保存已提交批次中的文字作为部分结果。
                if (result == null && ending instanceof GenerationSignal.Failure failure && failure.error().code().equals("INVOCATION_CANCELLED") && !text.toString().isBlank()) {
                    var provider = prepared.providerId();
                    result = new ModelResult(CanonicalJson.key(message.invocationId(), claimed.attemptId(), "cancelled-result"),
                            new ModelResult.ModelIdentity(provider, prepared.binding().remoteOperation(), null),
                            List.of(new ChatMessage(CanonicalJson.key(claimed.attemptId(), "cancelled-output"), ChatMessage.Role.ASSISTANT,
                                    List.of(new ChatMessage.Text(text.toString())), List.of(), null)),
                            ModelResult.FinishReason.OTHER, false, null, finalUsage, List.of());
                }
                if (result != null) {
                    String output = result.outputs().stream().flatMap(value -> value.content().stream())
                            .filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast)
                            .map(ChatMessage.Text::text).reduce("", String::concat);
                    boolean valid = result.structuredOutput() == null && prepared.snapshot().sources().containsAll(result.sources())
                            && result.model().providerId().equals(prepared.providerId())
                            && result.outputs().stream().allMatch(value -> (value.toolCalls().isEmpty() || prepared.tools() != null
                            && value.toolCalls().stream().allMatch(c -> prepared.tools().entries().stream().anyMatch(e -> e.binding().tool().tool().definition().equals(c.tool()))))
                            && value.content().stream().allMatch(ChatMessage.Text.class::isInstance))
                            && (!hasTextDelta || output.contentEquals(text))
                            && (usage.basis() != Usage.Basis.PROVIDER_REPORTED || usage.equals(finalUsage));
                    if (!valid) {
                        return finish(failure("INVALID_MODEL_OUTPUT"));
                    }
                }
                Mono<java.util.Optional<ResultRef>> reference = result == null ? Mono.just(java.util.Optional.empty())
                        : executionResultStore.put(message.owner(), message.invocationId(), claimed.attemptId(), "generation-result",
                        new InvocationResult.Generation(result)).flatMap(GenerationDispatcher::applied).map(java.util.Optional::of);
                long resultStart = System.nanoTime();
                return reference.doOnNext(saved -> timing.mark(saved.isPresent() ? "RESULT_STORED" : "RESULT_NOT_AVAILABLE", resultStart, 0)).flatMap(saved -> {
                    var ref = saved.orElse(null);
                    Invocation.State state;
                    ExecutionError error;
                    String evidence = null;
                    if (ending instanceof GenerationSignal.Result(ModelResult result1) && result1.complete()) {
                        state = Invocation.State.SUCCEEDED;
                        error = null;
                    } else if (ending instanceof GenerationSignal.Result) {
                        state = Invocation.State.FAILED;
                        error = new ExecutionError(continuationFailure == null ? "MODEL_OUTPUT_INCOMPLETE" : continuationFailure,
                                continuationFailure == null ? ExecutionError.Phase.OUTPUT : ExecutionError.Phase.PERSISTENCE, false,
                                ExecutionError.SideEffect.CONFIRMED, ExecutionError.Certainty.KNOWN, prepared.request().context().traceId());
                        assert ref != null;
                        evidence = "model-result:" + ref.resultId();
                    } else {
                        error = ((GenerationSignal.Failure) ending).error();
                        boolean unknown = error.certainty() == ExecutionError.Certainty.UNKNOWN
                                || error.sideEffect() != ExecutionError.SideEffect.NONE;
                        if (unknown && error.certainty() != ExecutionError.Certainty.UNKNOWN) {
                            error = new ExecutionError(error.code(), error.phase(), false, error.sideEffect(),
                                    ExecutionError.Certainty.UNKNOWN, error.correlationId());
                        }
                        state = unknown ? Invocation.State.UNKNOWN : Invocation.State.FAILED;
                    }
                    var payload = new ExecutionPayload.Terminal(state, ref, error);
                    var proof = evidence;
                    long terminalStart = System.nanoTime();
                    return guarded(guard -> completions.commitCompletion(new ExecutionCommands.Complete(guard,
                            CanonicalJson.key(claimed.attemptId(), "generation-completion"), payload, finalUsage, proof)), 3)
                            .doOnNext(value -> {
                                completed.set(true);
                                timing.mark("TERMINAL_COMMITTED", terminalStart, 0);
                                if (value.state() == Invocation.State.SUCCEEDED) {
                                    log.info("AI generation completed, invocationId={}, traceId={}, attemptId={}, state={}, usageBasis={}, inputTokens={}, outputTokens={}",
                                            message.invocationId(), timing.traceId(), claimed.attemptId(), value.state(),
                                            finalUsage.basis(), finalUsage.inputTokens(), finalUsage.outputTokens());
                                } else {
                                    var fact = value.error();
                                    log.warn("AI generation terminal committed, invocationId={}, traceId={}, attemptId={}, state={}, code={}, phase={}, certainty={}, sideEffect={}, partialResult={}",
                                            message.invocationId(), timing.traceId(), claimed.attemptId(), value.state(), fact == null ? null : fact.code(),
                                            fact == null ? null : fact.phase(), fact == null ? null : fact.certainty(),
                                            fact == null ? null : fact.sideEffect(), ref != null && ref.partial());
                                }
                            })
                            .flatMap(invocation -> {
                                long budgetStart = System.nanoTime();
                                return GenerationDispatcher.this.settle(invocation)
                                        .doOnSuccess(ignored -> timing.mark("BUDGET_PROCESSING_DONE", budgetStart, 0));
                            });
                });
            });
        }
    }
}
