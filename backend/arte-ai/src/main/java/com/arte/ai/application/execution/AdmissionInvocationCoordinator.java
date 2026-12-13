package com.arte.ai.application.execution;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.control.ModelControlService;
import com.arte.ai.application.support.AdmissionDigests;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.application.tool.chat.ToolChatInputs;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.config.AiProperties;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.AiExecutionPolicy;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.spi.adapter.ResourceContextAdapter.Purpose;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.auth.ToolInvocationAccess;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.persistence.ContextSnapshotStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.ExecutionStore;
import com.arte.ai.spi.persistence.GenerationAdmissionStore;
import com.arte.ai.spi.persistence.InvocationControlStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 生成调用的可靠受理与耐久控制；只在真实事务提交后返回回执，实际派发由能力专属组件完成。
 * <p>
 * admission 意为“准入与可靠受理”。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 16:22 ✾
 */
@Slf4j
public final class AdmissionInvocationCoordinator implements InvocationCoordinator {

    private final AdmissionAuthorization admissionAuthorization;
    private final CapabilityCatalog capabilityCatalog;
    private final BindingManager bindingManager;
    private final BudgetService budgetService;
    private final ContextSnapshotStore contextSnapshotStore;
    private final ExecutionStore executionStore;
    private final AiProperties properties;
    private final Clock clock;
    private final AiExecutionPolicyProvider policies;
    private final AiAdmissionAuthorizationGuard guard;
    private final PublishedAiCatalog published;
    private final BudgetDefinitionProvider definitions;
    private GenerationAdmissionStore reactiveAdmission;
    private ExecutionLookupStore executionLookups;
    private InvocationControlStore reactiveControl;

    public AdmissionInvocationCoordinator reactiveAdmission(GenerationAdmissionStore store) {
        this.reactiveAdmission = store;
        return this;
    }

    public AdmissionInvocationCoordinator reactiveControl(ExecutionLookupStore lookups, InvocationControlStore store) {
        this.executionLookups = java.util.Objects.requireNonNull(lookups);
        this.reactiveControl = store;
        return this;
    }

    @Override
    public Mono<AcceptedExecution> submit(InvocationSubmission<?> submission) {
        return submit(submission, null);
    }

    @Override
    public Mono<AcceptedExecution> submitPreparedAction(InvocationSubmission<?> submission, Runnable claim) {
        return submit(submission, new PreparedClaim(java.util.Objects.requireNonNull(claim), null, null));
    }

    @Override
    public Mono<AcceptedExecution> submitPreparedActionReactive(InvocationSubmission<?> submission, Supplier<Mono<Void>> claim) {
        java.util.Objects.requireNonNull(claim);
        return submit(submission, new PreparedClaim(null, ignored -> claim.get(), null));
    }

    @Override
    public Mono<AcceptedExecution> submitLinkedPreparedAction(InvocationSubmission<?> submission, Function<ExecutionContext, Mono<Void>> claim,
            Function<AcceptedExecution, Mono<Void>> link) {
        return submit(submission, new PreparedClaim(null, java.util.Objects.requireNonNull(claim), java.util.Objects.requireNonNull(link)));
    }

    private Mono<AcceptedExecution> submit(InvocationSubmission<?> submission, PreparedClaim claim) {
        var action = submission.snapshot() == null ? null : submission.snapshot().preparedAction();
        if ((action == null) != (claim == null) || action != null && (submission.conversation() != null
                || submission.request().context().parentExecutionId() != null || submission.snapshot().sources().isEmpty()
                || !(submission.request().input() instanceof GenerationRequest generation)
                || !action.equals(generation.action()) || !generation.tools().isEmpty())) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT));
        }
        Set<String> requiredAuthorizations = submission.conversation() == null
                ? Set.of(AdmissionAuthorization.INVOKE) : Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION);
        boolean needFresh = claim != null || submission.request().context().parentExecutionId() != null;
        return admissionAuthorization.prepare(submission.request().context(), requiredAuthorizations, needFresh,
                        current -> {
                            // 普通受理复用本次可信预检，最终资格由 accept 的原写事务当前复核；模型子调用单独准备自己的范围。
                            if (!(submission.request().input() instanceof GenerationRequest generation)) {
                                throw new AdmissionException(ResultCodeEnum.AI_UNSUPPORTED_CAPABILITY);
                            }
                            var original = submission.request();
                            var lineage = submission.snapshot().lineage();
                            var options = original.options().withInheritedToolEvidence(lineage != null && !lineage.tools().isEmpty());
                            var request = new InvocationRequest<>(original.capability(), original.binding(), original.kind(), generation, options, current);
                            var refreshed = new InvocationSubmission<>(request, submission.snapshot(), submission.conversation(),
                                    submission.newTurn(), submission.replacesInvocationId());
                            boolean ordinaryChat = submission.conversation() != null && submission.replacesInvocationId() == null
                                    && current.parentExecutionId() == null && submission.snapshot().assistant() == null
                                    && submission.snapshot().sources().isEmpty() && generation.vision() == null && generation.tools().isEmpty();
                            var validation = claim != null || ordinaryChat
                                    ? ModelControlService.withValidatedBinding(capabilityCatalog, bindingManager, request,
                                            binding -> admit(refreshed, binding, claim))
                                    : ModelControlService.validateAndResolve(capabilityCatalog, bindingManager, request)
                                            .flatMap(binding -> admit(refreshed, binding, null));
                            if (submission.snapshot().hasSystemMessage()) {
                                validation = validation.contextWrite(values -> values.put(ContextSnapshot.class, submission.snapshot()));
                            }
                            return validation;
                        })
                .doOnError(error -> log.warn("AI admission failed, invocationId={}, traceId={}, capabilityId={}, code={}, type={}",
                        submission.request().context().executionId(), submission.request().context().traceId(), submission.request().capability().id(),
                        error instanceof AdmissionException rejected ? rejected.getResultCode().name() : "ADMISSION_FAILED",
                        error.getClass().getName()));
    }

    public AdmissionInvocationCoordinator(AdmissionAuthorization authorization, CapabilityCatalog capabilities, BindingManager bindings,
                                          BudgetService budgets, ContextSnapshotStore snapshots, ExecutionStore executions, AiProperties properties, Clock clock,
                                          AiExecutionPolicyProvider policies, AiAdmissionAuthorizationGuard guard, PublishedAiCatalog published, BudgetDefinitionProvider definitions) {
        this.admissionAuthorization = authorization;
        this.capabilityCatalog = capabilities;
        this.bindingManager = bindings;
        this.budgetService = budgets;
        this.contextSnapshotStore = snapshots;
        this.executionStore = executions;
        this.executionLookups = executions;
        this.properties = properties;
        this.clock = clock;
        this.policies = policies;
        this.guard = guard;
        this.published = published;
        this.definitions = definitions;
    }

    private Mono<AcceptedExecution> admit(InvocationSubmission<GenerationRequest> submission, ResolvedBinding binding, PreparedClaim claim) {
        return policies.current(submission.request().context()).flatMap(policy -> admit(submission, binding,
                policy.intersect(ExecutionPolicies.from(properties.limits())), claim));
    }

    private Mono<AcceptedExecution> admit(InvocationSubmission<GenerationRequest> submission, ResolvedBinding binding, AiExecutionPolicy policy, PreparedClaim claim) {
        var request = submission.request();
        var snapshot = submission.snapshot();
        if (request.context().parentExecutionId() == null) {
            TextInputs.verify(snapshot, binding, ExecutionPolicies.legacy(policy));
            if (!request.input().sources().equals(snapshot.sources())) {
                throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
            }
        } else if (!ToolChatInputs.TOKENIZER.equals(snapshot.tokenizerVersion())
                || !snapshot.modelBinding().equals(binding.definition()) || submission.conversation() != null || !request.input().sources().isEmpty() || request.input().action() != null) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
        }
        if (request.input().options().maxOutputTokens() > snapshot.budget().reservedOutputTokens()) {
            throw new AdmissionException(ResultCodeEnum.AI_OUTPUT_RESERVATION_EXCEEDED);
        }
        if (submission.conversation() != null && submission.newTurn() == null) {
            throw new AdmissionException(ResultCodeEnum.AI_REGENERATION_NOT_SUPPORTED);
        }
        var turn = submission.newTurn();
        if (turn != null && submission.replacesInvocationId() == null && (turn.parentTurnId() != null || turn.supersedesTurnId() != null
                || turn.version() != 0 || turn.selectedInvocationId() != null
                || !turn.invocationIds().equals(List.of(request.context().executionId()))
                || !TextInputs.contentDigest(List.of(turn.userMessage())).equals(TextInputs.contentDigest(List.of(TextInputs.userMessage(snapshot)))))) {
            throw new AdmissionException(ResultCodeEnum.AI_INVALID_NEW_TURN);
        }
        var digest = AdmissionDigests.submission(submission);
        var owner = ExecutionOwners.from(request.context());
        var accepted = claim != null && claim.link() != null ? Mono.<Invocation>empty() : reactiveAdmission == null
                ? executionStore.findAccepted(owner, request.capability().id(), request.context().idempotencyKey())
                : reactiveAdmission.findAccepted(owner, request.capability().id(), request.context().idempotencyKey());
        return accepted
                .flatMap(original -> {
                    if (!original.requestDigest().equals(digest)) {
                        log.warn("AI admission idempotency conflict, requestedInvocationId={}, originalInvocationId={}, traceId={}",
                                request.context().executionId(), original.request().context().executionId(), request.context().traceId());
                        throw new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT);
                    }
                    log.info("AI admission replayed, requestedInvocationId={}, originalInvocationId={}, traceId={}, state={}",
                            request.context().executionId(), original.request().context().executionId(), request.context().traceId(), original.state());
                    return admissionAuthorization.readInvocation(original, request.context()).map(AdmissionInvocationCoordinator::receipt);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    var now = clock.instant();
                    if (!request.options().deadline().isAfter(now)) {
                        throw new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED);
                    }
                    if (!snapshot.expiresAt().isAfter(now) || snapshot.createdAt().isAfter(now)
                            || snapshot.expiresAt().isAfter(snapshot.createdAt().plus(policy.snapshotRetention()))) {
                        throw new AdmissionException(ResultCodeEnum.AI_CONTEXT_EXPIRED_OR_INVALID);
                    }
                    return com.arte.ai.application.context.ChatLineageAccess.requireTools(snapshot.lineage(), request.context(), executionLookups, admissionAuthorization)
                            .then(admissionAuthorization.resourceContexts().verifyForAdmission(snapshot, request.context()))
                            .then(budgetService.account(owner, request.context().budgetRef()))
                            .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_BUDGET_NOT_INITIALIZED)))
                            .flatMap(account -> definitions.resolve(request.context().budgetRef(), request.context(), BudgetDefinitionProvider.Operation.EXECUTE).map(definition -> {
                                if (!account.budgetRef().equals(request.context().budgetRef())
                                        || !account.owner().equals(owner)
                                        || !account.rateVersion().equals(binding.rate())
                                        || !account.limit().currency().equals(definition.limit().currency())) {
                                    throw new AdmissionException(ResultCodeEnum.AI_BUDGET_CONFIGURATION_CONFLICT);
                                }
                                return definition;
                            }))
                            .flatMap(ignored -> {
                                var candidate = new Invocation(request, digest, submission.conversation(), snapshot.snapshotId(), submission.replacesInvocationId(),
                                        Invocation.State.ACCEPTED, 0, null, null, null, now, now);
                                return published.connection(binding.connection(), request.context()).flatMap(connection -> {
                                    var command = new ExecutionCommands.Accept(candidate, turn, new DispatchPlan(OutboxMessage.WorkClass.GENERATION, connection.providerId()));
                                    return guard.authorize(new AiAdmissionAuthorizationGuard.Check(request, binding, snapshot, null, AiAdmissionAuthorizationGuard.Boundary.ADMISSION))
                                            .flatMap(permit -> accept(command, snapshot, owner, permit, claim));
                                });
                            })
                            .map(stored -> {
                                if (!stored.successful()) {
                                    throw AdmissionException.fromStoreRejection(stored.code());
                                }
                                var value = stored.value();
                                log.info("AI admission committed, invocationId={}, traceId={}, snapshotId={}, conversationId={}, outcome={}, state={}",
                                        value.request().context().executionId(), request.context().traceId(), value.contextSnapshotId(),
                                        value.conversation() == null ? null : value.conversation().conversationId(), stored.code(), value.state());
                                return receipt(value);
                            });
                }));
    }

    private Mono<StoreOutcome<Invocation>> accept(ExecutionCommands.Accept command, ContextSnapshot snapshot, ExecutionOwner owner,
                                                  AiAdmissionAuthorizationGuard.Permit permit, PreparedClaim claim) {
        var invocation = command.invocation();
        var request = invocation.request();
        var context = request.context();
        var refs = snapshot.sources().stream().map(SourceRef::resource).toList();
        if (reactiveAdmission != null && permit.supportsReactiveAdmission() && (claim == null || claim.reactive() != null)) {
            Supplier<Mono<Void>> authority = () -> permit.requireInReactiveTransaction(request)
                    .then(admissionAuthorization.resourceContexts().requireInReactiveTransaction(refs, Purpose.ADMISSION, context));
            if (claim == null) return reactiveAdmission.accept(command, snapshot, authority);
            Supplier<Mono<Void>> claimInTransaction = () -> claim.reactive().apply(context);
            if (claim.link() == null) return reactiveAdmission.acceptPrepared(command, snapshot, authority, claimInTransaction);
            return reactiveAdmission.acceptLinkedPrepared(command, snapshot, authority, claimInTransaction,
                    invocationRecord -> claim.link().apply(receipt(invocationRecord)));
        }
        if (executionStore == null || (reactiveAdmission != null && context.parentExecutionId() != null)
                || (claim != null && claim.reactive() != null)) {
            return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
        }
        if (refs.isEmpty()) {
            return contextSnapshotStore.put(owner, snapshot).flatMap(saved -> {
                if (!saved.successful()) throw AdmissionException.fromStoreRejection(saved.code());
                return executionStore.accept(command, () -> permit.requireInCurrentTransaction(request));
            });
        }
        return executionStore.accept(command, () -> {
            permit.requireInCurrentTransaction(request);
            admissionAuthorization.resourceContexts().requireInCurrentTransaction(refs, Purpose.ADMISSION, context);
        }, () -> {
            if (claim != null) claim.legacy().run();
            var stored = contextSnapshotStore.putInCurrentTransaction(owner, snapshot);
            if (!stored.successful()) throw AdmissionException.fromStoreRejection(stored.code());
        });
    }

    /**
     * 与一次动作受理绑定的凭证领取及当前目标复核。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 02:58 ✾
     */
    private record PreparedClaim(Runnable legacy, Function<ExecutionContext, Mono<Void>> reactive,
                                 Function<AcceptedExecution, Mono<Void>> link) {
    }

    private static AcceptedExecution receipt(Invocation value) {
        return new AcceptedExecution(value.request().context().executionId(), AcceptedExecution.Kind.INVOCATION, value.acceptedAt());
    }

    @Override
    public Mono<Void> dispatch(OutboxMessage message, ExecutionRuntimeContext runtime) {
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_DISPATCH_NOT_ENABLED));
    }

    @Override
    public Mono<Invocation> reconcile(ExecutionCommands.Version target, ExecutionRuntimeContext runtime) {
        return Mono.error(new AdmissionException(ResultCodeEnum.AI_RECONCILIATION_NOT_ENABLED));
    }

    /**
     * 受理当前主体对既有 Invocation 的耐久控制命令；目前支持取消，其他命令由存储返回 UNSUPPORTED 回执。
     * <p>
     * 先按当前租户、空间和主体定位调用，再根据权威能力种类重新授权。非 TOOL 沿用 INVOKE 资格；
     * TOOL 可使用 READ 上下文完成已有操作的收尾，但仍须独立核验当前工具取消资格，READ 本身不授予取消权限。
     * TOOL 的最终授权回调交由控制存储在原写事务内再次执行，初次提交和幂等重放均不能绕过撤权。
     * <p>
     * 存储负责命令防重，以及回执、控制事件、取消标记和必要终态的原子提交；成功或重放返回耐久回执，
     * 存储拒绝转换为统一业务异常，基础设施异常继续传播。ACCEPTED 仅表示命令已保存，不证明运行中的工具已停止；
     * 实际终态及可能的 UNKNOWN 须查询原调用，本方法不直接取消业务订阅或重新派发。
     *
     * @param request 目标调用、控制类型及命令身份；commandKey 用于主体／目标／命令范围内的幂等处理
     * @param context 本次控制请求的可信身份、权限上限和期限，不沿用原调用可能已经到期的执行期限
     * @return 已持久化的控制回执；调用不存在、无权操作、存储拒绝或基础设施故障时返回错误信号
     */
    @Override
    public Mono<ControlReceipt> control(ExecutionControlRequest request, ExecutionContext context) {
        // 按完整 owner 定位；不存在和不属于当前主体均返回 NOT_FOUND，避免泄露其他主体的调用。
        return executionLookups.find(ExecutionOwners.from(context), request.invocationId())
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                .flatMap(invocation -> {
                    if (invocation.request().kind() != CapabilityDescriptor.Kind.TOOL) {
                        // 非工具控制保持原 INVOKE 要求；requireWrite 强制重查当前授权，不复用展示读取快照。
                        return admissionAuthorization.requireWrite(context, AdmissionAuthorization.INVOKE)
                                .flatMap(current -> reactiveControl == null
                                        ? executionStore.requestControl(ExecutionOwners.from(current), request)
                                        : reactiveControl.requestControl(ExecutionOwners.from(current), request, Mono::empty));
                    }

                    // TOOL 优先使用 READ 收尾，允许关闭 AI 新调用后停止已有操作；仅 INVOKE 的原入口仍可使用。
                    // TOOL 专用取消入口只申请 READ；如果这里固定要求 INVOKE，就可能因为新调用资格已关闭而无法取消。
                    var requiredScope = AdmissionAuthorization.INVOKE;
                    if (context.authorization().scopes().contains(AdmissionAuthorization.READ)) {
                        requiredScope = AdmissionAuthorization.READ;
                    }
                    return admissionAuthorization.requireWrite(context, requiredScope)
                            // 基础身份／空间资格通过后，另查工具 CANCEL 资格，不能仅凭 READ 取消。
                            .flatMap(current -> admissionAuthorization.toolInvocation(invocation, current, ToolInvocationAccess.Operation.CANCEL)
                                    // 在保存控制命令的同一物理事务内重验并持有公共资格锁，重放也执行。
                                    .flatMap(permit -> reactiveControl != null && permit.supportsReactiveTransaction()
                                            ? reactiveControl.requestControl(ExecutionOwners.from(current), request, permit::requireInReactiveTransaction)
                                            : executionStore == null ? Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE))
                                            : executionStore.requestControl(ExecutionOwners.from(current), request, permit::requireInCurrentTransaction)));
                })
                .flatMap(outcome -> {
                    // APPLIED／REPLAYED 均返回耐久回执；版本、归属等存储拒绝统一转换为业务异常。
                    if (outcome.successful()) {
                        return Mono.just(outcome.value());
                    }
                    return Mono.error(AdmissionException.fromStoreRejection(outcome.code()));
                });
    }
}
