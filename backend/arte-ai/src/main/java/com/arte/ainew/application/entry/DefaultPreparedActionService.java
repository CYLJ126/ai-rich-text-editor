package com.arte.ainew.application.entry;

import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.entry.PreparedActionService;
import com.arte.ainew.api.entry.WritingActionDefinition;
import com.arte.ainew.api.execution.BudgetService;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.api.execution.InvocationCoordinator;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.execution.GenerationPricing;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.application.support.TextInputs;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.infrastructure.control.ExecutionPolicies;
import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.persistence.jdbc.JdbcPreparedActionStore;
import com.arte.ainew.persistence.jdbc.JdbcPreparedActionStore.Plan;
import com.arte.ainew.persistence.jdbc.JdbcPreparedActionStore.Ticket;
import com.arte.ainew.pojo.context.ContextBudget;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.control.AiExecutionPolicy;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.execution.*;
import com.arte.ainew.pojo.generation.GenerationOptions;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ainew.spi.control.AiExecutionPolicyProvider;
import com.arte.ainew.spi.control.PublishedAiCatalog;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.spi.persistence.ContextSnapshotStore;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.ainew.spi.persistence.ExecutionStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * Action 默认受理准备服务
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public final class DefaultPreparedActionService implements PreparedActionService {

    private static final Duration PREVIEW_TTL = Duration.ofMinutes(5);

    private final Map<DefinitionRef, WritingActionDefinition> definitions;
    private final ActionConfigurationService configurations;
    private final JdbcPreparedActionStore tickets;
    private final AdmissionAuthorization authorization;
    private final PreparedWritingContext contexts;
    private final BindingManager bindings;
    private final AiExecutionPolicyProvider policies;
    private final AiExecutionPolicy ceiling;
    private final PublishedAiCatalog catalog;
    private final HttpEgressPolicy egress;
    private final ModelGateway gateway;
    private final BudgetService budgets;
    private final AiAdmissionAuthorizationGuard guard;
    private final InvocationCoordinator coordinator;
    private final ExecutionControl control;
    private final ExecutionStore executions;
    private final ExecutionResultStore results;
    private final ContextSnapshotStore snapshots;
    private final PublicTransactionRunner transactions;
    private final Scheduler scheduler;
    private final Clock clock;

    public DefaultPreparedActionService(List<WritingActionDefinition> definitions, ActionConfigurationService configurations,
                                        JdbcPreparedActionStore tickets, AdmissionAuthorization authorization, BindingManager bindings,
                                        AiExecutionPolicyProvider policies, NewAiProperties.Limits ceiling, PublishedAiCatalog catalog,
                                        HttpEgressPolicy egress, ModelGateway gateway, BudgetService budgets, AiAdmissionAuthorizationGuard guard,
                                        InvocationCoordinator coordinator, ExecutionControl control, ExecutionStore executions,
                                        ExecutionResultStore results, ContextSnapshotStore snapshots, PublicTransactionRunner transactions, Scheduler scheduler, Clock clock) {
        this.definitions = definitions.stream().collect(Collectors.toUnmodifiableMap(WritingActionDefinition::action, Function.identity()));
        this.configurations = configurations;
        this.tickets = tickets;
        this.authorization = authorization;
        this.contexts = new PreparedWritingContext(authorization.resourceContexts());
        this.bindings = bindings;
        this.policies = policies;
        this.ceiling = ExecutionPolicies.from(ceiling);
        this.catalog = catalog;
        this.egress = egress;
        this.gateway = gateway;
        this.budgets = budgets;
        this.guard = guard;
        this.coordinator = coordinator;
        this.control = control;
        this.executions = executions;
        this.results = results;
        this.snapshots = snapshots;
        this.transactions = transactions;
        this.scheduler = scheduler;
        this.clock = clock;
    }

    @Override
    public Mono<ActiveTask> activeTask(String entryId, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(current ->
                configurations.effective(ExecutionOwners.from(current), entryId, Map.of()).map(effective -> {
                    if (!definitions.containsKey(effective.active().definitionRef()))
                        throw new AdmissionException(AI_ACTION_NOT_FOUND);
                    return new ActiveTask(effective.active(), effective.values());
                }));
    }

    @Override
    public Mono<Preview> prepare(Intent intent, ExecutionContext context) {
        return Mono.defer(() -> {
            if (context.parentExecutionId() != null || context.budgetRef() == null)
                throw new AdmissionException(AI_INVALID_ACTION_INPUT);
            var previewContext = context.idempotencyKey() != null ? context
                    : new ExecutionContext(context.executionId(), context.traceId(), context.authorization(), context.deadline(),
                    null, context.budgetRef(), context.releaseRef(), UUID.randomUUID().toString());
            return authorization.prepare(previewContext, Set.of(AdmissionAuthorization.INVOKE), true, current ->
                    configurations.effective(ExecutionOwners.from(current), intent.entryId(), intent.overrides())
                            .flatMap(effective -> policies.current(current).map(policy -> policy.intersect(ceiling))
                                    .flatMap(policy -> bindings.resolve(intent.binding(), intent.capability(), current)
                                            .flatMap(binding -> prepare(intent, current, effective, policy, binding)))));
        });
    }

    private Mono<Preview> prepare(Intent intent, ExecutionContext current, ActionConfigurationService.Effective effective,
                                  AiExecutionPolicy policy, ResolvedBinding binding) {
        var definition = definitions.get(effective.active().definitionRef());
        if (definition == null) throw new AdmissionException(AI_ACTION_NOT_FOUND);
        var now = clock.instant();
        var deadline = current.deadline().truncatedTo(ChronoUnit.MILLIS);
        if (!deadline.isAfter(now)) throw new AdmissionException(AI_DEADLINE_EXCEEDED);
        if (intent.maxOutputTokens() > policy.maxOutputTokens() || deadline.isAfter(now.plus(policy.maximumTimeout())))
            throw new AdmissionException(AI_EXECUTION_LIMIT_EXCEEDED);
        long inputLimit = Math.min(Math.min(intent.maxInputTokens(), binding.contextWindowTokens() - intent.maxOutputTokens()),
                TextInputs.estimatedTokens(List.of()) + policy.maxInputBytes());
        if (inputLimit < 1) throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);

        var budget = new ContextBudget(binding.contextWindowTokens(), inputLimit, intent.maxOutputTokens(), 0);
        var expiry = earlier(deadline, now.plus(PREVIEW_TTL)).truncatedTo(ChronoUnit.MILLIS);
        var maxCharacters = effective.values().get("maxCharacters").asInt();
        return quote(binding, current, policy, budget).flatMap(spend -> requireBudget(current, spend)
                .then(contexts.assemble(intent, definition, effective.values(), budget, current, now, now.plus(policy.snapshotRetention())))
                .flatMap(snapshot -> {
                    var options = new ExecutionOptions(deadline, 1, policy.maxOutputBytes(), 0, 0, null, spend);
                    var plan = new Plan(effective.active(), intent.capability(), binding.definition(), current.budgetRef(),
                            current.releaseRef(), options, snapshot.contentDigest(), definition.schema().reference(), maxCharacters, false, definition.candidateCount(effective.values()));
                    var request = submission(plan, snapshot, current).request();
                    return guard.authorize(new AiAdmissionAuthorizationGuard.Check(request, binding, snapshot, null,
                                    AiAdmissionAuthorizationGuard.Boundary.ADMISSION))
                            .then(savePreview(current, expiry, snapshot, plan));
                }));
    }

    @Override
    public Mono<Preview> prepareRepeat(String invocationId, ExecutionContext context) {
        ContractChecks.id(invocationId, "invocationId");
        var previewContext = context.idempotencyKey() != null ? context
                : new ExecutionContext(context.executionId(), context.traceId(), context.authorization(), context.deadline(),
                null, context.budgetRef(), context.releaseRef(), UUID.randomUUID().toString());
        return authorization.prepare(previewContext, Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ), true, current -> {
            var owner = ExecutionOwners.from(current);
            return executions.find(owner, invocationId).flatMap(value -> authorization.readInvocation(value, current))
                    .filter(value -> value.state().terminal() && value.state() != Invocation.State.UNKNOWN)
                    .switchIfEmpty(Mono.error(new AdmissionException(AI_NOT_FOUND)))
                    .flatMap(value -> ticket(owner, value.contextSnapshotId()).zipWith(snapshots.find(owner, value.contextSnapshotId()))
                            .switchIfEmpty(Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND)))
                            .flatMap(pair -> {
                                TextInputs.requireActualSnapshot(value, pair.getT2());
                                var plan = pair.getT1().plan();
                                if (pair.getT1().operationHash() == null || !Objects.equals(plan.budgetRef(), current.budgetRef())
                                        || !plan.action().definitionRef().equals(pair.getT2().preparedAction())) {
                                    throw new AdmissionException(AI_INVALID_ACTION_INPUT);
                                }
                                return policies.current(current).map(policy -> policy.intersect(ceiling)).flatMap(policy ->
                                        bindings.resolve(plan.binding(), plan.capability(), current).flatMap(binding ->
                                                prepareRepeat(plan, pair.getT2(), current, policy, binding)));
                            }));
        });
    }

    private Mono<Preview> prepareRepeat(Plan source, ContextSnapshot previous, ExecutionContext current,
                                        AiExecutionPolicy policy, ResolvedBinding binding) {
        var now = clock.instant();
        var deadline = current.deadline().truncatedTo(ChronoUnit.MILLIS);
        var expiry = earlier(deadline, now.plus(PREVIEW_TTL)).truncatedTo(ChronoUnit.MILLIS);
        var snapshot = new ContextSnapshot(UUID.randomUUID().toString(), null, previous.modelBinding(), previous.messages(),
                previous.fragments(), previous.budget(), previous.inputTokens(), previous.estimatedTokens(), previous.tokenizerVersion(),
                previous.truncations(), previous.contentDigest(), now, now.plus(policy.snapshotRetention()), null, List.of(), null,
                previous.preparedAction());
        return authorization.resourceContexts().verifyForAdmission(snapshot, current)
                .then(quote(binding, current, policy, snapshot.budget())).flatMap(spend ->
                        requireBudget(current, spend).then(Mono.defer(() -> {
                            var options = new ExecutionOptions(deadline, 1, policy.maxOutputBytes(), 0, 0, null, spend);
                            var prepared = new Plan(source.action(), source.capability(), source.binding(), current.budgetRef(),
                                    current.releaseRef(), options, snapshot.contentDigest(), source.schema(), source.maxCharacters(), true, source.candidateCount());
                            return guard.authorize(new AiAdmissionAuthorizationGuard.Check(submission(prepared, snapshot, current).request(),
                                            binding, snapshot, null, AiAdmissionAuthorizationGuard.Boundary.ADMISSION))
                                    .then(savePreview(current, expiry, snapshot, prepared));
                        })));
    }

    private Mono<ExecutionOptions.SpendLimit> quote(ResolvedBinding binding, ExecutionContext current,
                                                    AiExecutionPolicy policy, ContextBudget budget) {
        return catalog.rate(binding.rate(), current).zipWith(catalog.connection(binding.connection(), current))
                .flatMap(values -> Mono.fromCallable(() -> {
                    var rate = values.getT1();
                    var connection = values.getT2();
                    if (gateway == null || !gateway.supportsTextChat(binding, connection))
                        throw new AdmissionException(AI_UNSUPPORTED_CAPABILITY);
                    long egressRevision = egress == null ? 0 : egress.revision();
                    if (egress != null && (!HttpEgressPolicy.allows(egress.allowedOrigins(), connection.endpoint())
                            || egressRevision != egress.revision()))
                        throw new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE);
                    return new ExecutionOptions.SpendLimit(ExecutionOptions.SpendLimit.destination(binding, connection),
                            CanonicalJson.digest(policy), egressRevision, rate.definition(),
                            GenerationPricing.amount(rate, budget.maxInputTokens(), budget.reservedOutputTokens()));
                }).subscribeOn(scheduler))
                .switchIfEmpty(Mono.error(new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE)));
    }

    private Mono<Void> requireBudget(ExecutionContext context, ExecutionOptions.SpendLimit spend) {
        return budgets.account(ExecutionOwners.from(context), context.budgetRef())
                .switchIfEmpty(Mono.error(new AdmissionException(AI_BUDGET_NOT_INITIALIZED)))
                .doOnNext(account -> {
                    if (!account.rateVersion().equals(spend.rate()) || !account.limit().currency().equals(spend.maximum().currency()))
                        throw new AdmissionException(AI_RATE_MISMATCH);
                    if (account.available().compareTo(spend.maximum().amount()) < 0)
                        throw new AdmissionException(AI_INSUFFICIENT_BUDGET);
                }).then();
    }

    private Mono<Preview> savePreview(ExecutionContext context, Instant expiry, ContextSnapshot snapshot, Plan plan) {
        return Mono.fromCallable(() -> transactions.required(() -> {
            var now = clock.instant();
            if (!expiry.isAfter(now)) throw new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID);
            var owner = ExecutionOwners.from(context);
            tickets.pruneExpired(now);
            tickets.insert(owner, snapshot, expiry, plan);
            return new Preview(snapshot.snapshotId(), expiry, plan.action(), plan.contentDigest(), PreparedWritingContext.preview(snapshot),
                    snapshot.truncations(), snapshot.inputTokens(), plan.options().spendLimit().maximum());
        })).subscribeOn(scheduler);
    }

    @Override
    public Mono<AcceptedExecution> submitPrepared(String prepareId, ExecutionContext context, Runnable requireCurrentTarget) {
        return withTicket(prepareId, context, (current, ticket) -> accepted(prepareId, current, ticket)
                .switchIfEmpty(Mono.defer(() -> submitNew(prepareId, current, ticket, Objects.requireNonNull(requireCurrentTarget)))
                        .onErrorResume(AdmissionException.class, error -> accepted(prepareId, current, ticket).switchIfEmpty(Mono.error(error)))));
    }

    @Override
    public Mono<AcceptedExecution> receipt(String prepareId, ExecutionContext context) {
        return withTicket(prepareId, context, (current, ticket) -> accepted(prepareId, current, ticket));
    }

    private Mono<AcceptedExecution> withTicket(String prepareId, ExecutionContext context,
                                               BiFunction<ExecutionContext, Ticket, Mono<AcceptedExecution>> work) {
        return Mono.defer(() -> {
            ContractChecks.id(prepareId, "prepareId");
            ContractChecks.id(context.idempotencyKey(), "operationKey");
            if (context.parentExecutionId() != null) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
            return authorization.requireFreshRead(context, AdmissionAuthorization.INVOKE)
                    .flatMap(current -> ticket(ExecutionOwners.from(current), prepareId)
                            .switchIfEmpty(Mono.error(new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID)))
                            .flatMap(ticket -> work.apply(current, ticket)));
        });
    }

    private Mono<Ticket> ticket(ExecutionOwner owner, String prepareId) {
        return Mono.fromCallable(() -> tickets.find(owner, prepareId).orElse(null)).subscribeOn(scheduler);
    }

    private Mono<AcceptedExecution> accepted(String prepareId, ExecutionContext context, Ticket ticket) {
        String key = context.idempotencyKey();
        if (ticket.operationHash() != null && !ticket.operationHash().equals(JdbcPreparedActionStore.operationHash(key)))
            return Mono.error(new AdmissionException(AI_IDEMPOTENCY_CONFLICT));
        return executions.findAccepted(ExecutionOwners.from(context), ticket.plan().capability().id(), key).flatMap(invocation -> {
            if (!prepareId.equals(invocation.contextSnapshotId())
                    || !(invocation.request().input() instanceof GenerationRequest generation)
                    || !ticket.plan().action().definitionRef().equals(generation.action()))
                return Mono.error(new AdmissionException(AI_IDEMPOTENCY_CONFLICT));
            return authorization.readInvocation(invocation, context).map(value ->
                    new AcceptedExecution(value.request().context().executionId(), AcceptedExecution.Kind.INVOCATION, value.acceptedAt()));
        });
    }

    private Mono<AcceptedExecution> submitNew(String prepareId, ExecutionContext current, Ticket ticket, Runnable requireCurrentTarget) {
        var plan = ticket.plan();
        if (ticket.operationHash() != null || !ticket.expiry().isAfter(clock.instant()))
            return Mono.error(new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID));
        if (!Objects.equals(plan.budgetRef(), current.budgetRef()) || !Objects.equals(plan.releaseRef(), current.releaseRef())
                || plan.options().deadline().isAfter(current.deadline()))
            return Mono.error(new AdmissionException(AI_VERSION_CONFLICT));
        var fixed = new ExecutionContext(current.executionId(), current.traceId(), current.authorization(), plan.options().deadline(),
                null, plan.budgetRef(), plan.releaseRef(), current.idempotencyKey());
        var owner = ExecutionOwners.from(current);
        var snapshot = ticket.snapshot();
        if (snapshot == null || !prepareId.equals(snapshot.snapshotId())
                || !plan.contentDigest().equals(snapshot.contentDigest())
                || !plan.action().definitionRef().equals(snapshot.preparedAction()))
            return Mono.error(new AdmissionException(AI_INVALID_CONTEXT_SNAPSHOT));
        return coordinator.submitPreparedAction(submission(plan, snapshot, fixed), () -> {
            requireCurrentTarget.run();
            if (!plan.repeat()) configurations.requireActiveInCurrentTransaction(owner, plan.action());
            tickets.claim(owner, prepareId, fixed.idempotencyKey(), clock.instant());
        });
    }

    private static InvocationSubmission<GenerationRequest> submission(Plan plan, ContextSnapshot snapshot, ExecutionContext current) {
        var generation = new GenerationRequest(snapshot.messages(),
                new GenerationOptions(Math.toIntExact(snapshot.budget().reservedOutputTokens()), null, null, List.of()),
                List.of(), new GenerationRequest.TextOutput(), snapshot.sources(), plan.action().definitionRef());
        return new InvocationSubmission<>(new InvocationRequest<>(plan.capability(), plan.binding(), generation.kind(), generation,
                plan.options(), current), snapshot, null, null, null);
    }

    @Override
    public Mono<Result> result(String invocationId, ExecutionContext context) {
        return control.status(invocationId, context).flatMap(invocation -> {
            if (!(invocation.request().input() instanceof GenerationRequest generation) || generation.action() == null)
                return Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND));
            var owner = ExecutionOwners.from(invocation.request().context());
            return ticket(owner, invocation.contextSnapshotId()).switchIfEmpty(Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND)))
                    .flatMap(ticket -> result(invocationId, invocation, generation, owner, ticket));
        });
    }

    private Mono<Result> result(String id, Invocation invocation, GenerationRequest generation, ExecutionOwner owner, Ticket ticket) {
        var plan = ticket.plan();
        if (ticket.operationHash() == null || !plan.action().definitionRef().equals(generation.action()))
            return Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND));
        var ref = invocation.result();
        if (ref == null) return Mono.just(new Result(id, generation.action(), plan.schema(), null, generation.sources(),
                invocation.state().terminal() ? Status.NO_RESULT : Status.PENDING, null, null));
        return results.find(owner, id, ref)
                .switchIfEmpty(Mono.error(new AdmissionException(AI_NOT_FOUND)))
                .map(value -> {
                    if (!(value instanceof InvocationResult.Generation output))
                        throw new AdmissionException(AI_INVALID_CONTEXT_SNAPSHOT);
                    var checked = PreparedActionResults.validate(output.value(), ref.partial(), plan.schema(), plan.maxCharacters(), plan.candidateCount());
                    return new Result(id, generation.action(), plan.schema(), ref.contentDigest(), generation.sources(),
                            checked.reason() == null ? Status.VALID : Status.INVALID_OUTPUT, checked.value(), checked.reason());
                });
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }
}
