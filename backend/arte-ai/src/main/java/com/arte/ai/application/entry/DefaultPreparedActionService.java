package com.arte.ai.application.entry;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.entry.ActionConfigurations;
import com.arte.ai.api.entry.ActionTemplateTrial;
import com.arte.ai.api.entry.PreparedActionService;
import com.arte.ai.api.entry.WritingActionDefinition;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.GenerationPricing;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.config.AiProperties;
import com.arte.ai.infrastructure.control.ExecutionPolicies;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.spi.persistence.PreparedActionTicketStore;
import com.arte.ai.spi.persistence.PreparedActionTicketStore.Pending;
import com.arte.ai.spi.persistence.PreparedActionTicketStore.Plan;
import com.arte.ai.spi.persistence.PreparedActionTicketStore.Purpose;
import com.arte.ai.spi.persistence.PreparedActionTicketStore.Ticket;
import com.arte.ai.pojo.budget.BudgetReservation;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.AiExecutionPolicy;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.ContextSnapshotStore;
import com.arte.ai.spi.persistence.ContextSnapshotReader;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.ai.spi.persistence.GenerationAdmissionStore;
import com.arte.ai.spi.persistence.ExecutionResultStore;
import com.arte.ai.spi.persistence.ExecutionStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * Action 默认受理准备服务
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public final class DefaultPreparedActionService implements PreparedActionService {

    public interface SynchronousTicketStore {
        void pruneExpired(Instant now);

        void insert(ExecutionOwner owner, ContextSnapshot snapshot, Instant expiry, Plan plan);

        Optional<Ticket> find(ExecutionOwner owner, String id);

        void claim(ExecutionOwner owner, String id, String operationKey, Instant now);
    }

    private static final Duration PREVIEW_TTL = Duration.ofMinutes(5);

    private final Map<DefinitionRef, WritingActionDefinition> definitions;
    private final Map<DefinitionRef, ActionOutputSchema> structuredSchemas;
    private final ActionConfigurationService configurations;
    private final SynchronousTicketStore tickets;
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
    private final ExecutionLookupStore executions;
    private final ExecutionStore legacyExecutions;
    private final GenerationAdmissionStore admissions;
    private final ExecutionResultStore results;
    private final ContextSnapshotReader snapshots;
    private final JdbcTransactionRunner transactions;
    private final Scheduler scheduler;
    private final Clock clock;
    private final PreparedActionTicketStore reactiveTickets;

    public DefaultPreparedActionService(List<WritingActionDefinition> definitions, ActionConfigurationService configurations,
                                        SynchronousTicketStore tickets, AdmissionAuthorization authorization, BindingManager bindings,
                                        AiExecutionPolicyProvider policies, AiProperties.Limits ceiling, PublishedAiCatalog catalog,
                                        HttpEgressPolicy egress, ModelGateway gateway, BudgetService budgets, AiAdmissionAuthorizationGuard guard,
                                        InvocationCoordinator coordinator, ExecutionControl control, ExecutionStore executions,
                                        ExecutionResultStore results, ContextSnapshotStore snapshots, JdbcTransactionRunner transactions, Scheduler scheduler, Clock clock) {
        this(definitions, configurations, tickets, authorization, bindings, policies, ceiling, catalog, egress, gateway,
                budgets, guard, coordinator, control, executions, results, snapshots, transactions, scheduler, clock, executions, null, null);
    }

    public DefaultPreparedActionService(List<WritingActionDefinition> definitions, ActionConfigurationService configurations,
                                        AdmissionAuthorization authorization, BindingManager bindings, AiExecutionPolicyProvider policies,
                                        AiProperties.Limits ceiling, PublishedAiCatalog catalog, HttpEgressPolicy egress, ModelGateway gateway,
                                        BudgetService budgets, AiAdmissionAuthorizationGuard guard, InvocationCoordinator coordinator, ExecutionControl control,
                                        ExecutionLookupStore executions, ExecutionResultStore results, ContextSnapshotReader snapshots,
                                        GenerationAdmissionStore admissions, PreparedActionTicketStore tickets, Scheduler scheduler, Clock clock) {
        this(definitions, configurations, null, authorization, bindings, policies, ceiling, catalog, egress, gateway, budgets, guard,
                coordinator, control, executions, results, snapshots, null, scheduler, clock, null,
                Objects.requireNonNull(admissions), Objects.requireNonNull(tickets));
    }

    private DefaultPreparedActionService(List<WritingActionDefinition> definitions, ActionConfigurationService configurations,
                                         SynchronousTicketStore tickets, AdmissionAuthorization authorization, BindingManager bindings,
                                         AiExecutionPolicyProvider policies, AiProperties.Limits ceiling, PublishedAiCatalog catalog,
                                         HttpEgressPolicy egress, ModelGateway gateway, BudgetService budgets, AiAdmissionAuthorizationGuard guard,
                                         InvocationCoordinator coordinator, ExecutionControl control, ExecutionLookupStore executions,
                                         ExecutionResultStore results, ContextSnapshotReader snapshots, JdbcTransactionRunner transactions, Scheduler scheduler,
                                         Clock clock, ExecutionStore legacyExecutions, GenerationAdmissionStore admissions, PreparedActionTicketStore reactiveTickets) {
        this.definitions = definitions.stream().collect(Collectors.toUnmodifiableMap(WritingActionDefinition::action, Function.identity()));
        this.structuredSchemas = definitions.stream().filter(definition -> definition.structuredOutput() != null)
                .collect(Collectors.toUnmodifiableMap(WritingActionDefinition::action, definition -> new ActionOutputSchema(definition.structuredOutput().document())));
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
        this.legacyExecutions = legacyExecutions;
        this.admissions = admissions;
        this.results = results;
        this.snapshots = snapshots;
        this.transactions = transactions;
        this.scheduler = scheduler;
        this.clock = clock;
        this.reactiveTickets = reactiveTickets;
    }

    @Override
    public Mono<ActiveTask> activeTask(String entryId, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(current ->
                configurations.effective(ExecutionOwners.from(current), entryId, Map.of())
                        .map(effective -> new ActiveTask(effective.active(), effective.values())));
    }

    @Override
    public Mono<Void> requireEnabled(String entryId, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.INVOKE).flatMap(current ->
                configurations.requireEnabled(ExecutionOwners.from(current), entryId));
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
                                            .flatMap(binding -> prepare(intent, current, effective, policy, binding, null).map(ActionTemplateTrial.Comparison::candidate).map(ActionTemplateTrial.Candidate::preview)))));
        });
    }

    private record Trial(ActionTemplateTrial.Variant variant, boolean compareWithDefault, Instant sourceExpiry) {
    }

    @Override
    public Mono<ActionTemplateTrial.Comparison> prepareTemplateTrial(Intent intent, ActionTemplateTrial.Variant variant,
                                                                     boolean compareWithDefault, Instant sourceExpiry,
                                                                     ExecutionContext context) {
        return Mono.defer(() -> {
            if (context.parentExecutionId() != null || context.budgetRef() == null)
                throw new AdmissionException(AI_INVALID_ACTION_INPUT);
            var preview = new ExecutionContext(context.executionId(), context.traceId(), context.authorization(), context.deadline(),
                    null, context.budgetRef(), context.releaseRef(), UUID.randomUUID().toString());
            return authorization.prepare(preview, Set.of(AdmissionAuthorization.INVOKE), true, current ->
                    configurations.trial(ExecutionOwners.from(current), intent.entryId(), variant, intent.overrides())
                            .flatMap(effective -> policies.current(current).map(policy -> policy.intersect(ceiling))
                                    .flatMap(policy -> bindings.resolve(intent.binding(), intent.capability(), current)
                                            .flatMap(binding -> prepare(intent, current, effective, policy, binding,
                                                    new Trial(variant, compareWithDefault, sourceExpiry))))));
        });
    }

    private Mono<ActionTemplateTrial.Comparison> prepare(Intent intent, ExecutionContext current,
                                                        ActionConfigurationService.Effective effective,
                                                        AiExecutionPolicy policy, ResolvedBinding binding, Trial trial) {
        if (!effective.active().enabledForUse()) {
            throw new AdmissionException(AI_CAPABILITY_DISABLED);
        }
        var definition = definitions.get(effective.active().definitionRef());
        if (definition == null) throw new AdmissionException(AI_ACTION_NOT_FOUND);
        if (definition.structuredOutput() != null) {
            if (!definition.structuredOutput().enabledForNew()) throw new AdmissionException(AI_CAPABILITY_DISABLED);
            String prefix = definition.structuredOutput().targetRangePrefix();
            if (prefix != null && (intent.target().rangeRef() == null || !intent.target().rangeRef().startsWith(prefix))) {
                throw new AdmissionException(AI_INVALID_ACTION_INPUT);
            }
        }
        var now = clock.instant();
        var deadline = current.deadline().truncatedTo(ChronoUnit.MILLIS);
        if (!deadline.isAfter(now)) throw new AdmissionException(AI_DEADLINE_EXCEEDED);
        if (intent.maxOutputTokens() > policy.maxOutputTokens() || deadline.isAfter(now.plus(policy.maximumTimeout())))
            throw new AdmissionException(AI_EXECUTION_LIMIT_EXCEEDED);
        long inputLimit = Math.min(Math.min(intent.maxInputTokens(), binding.contextWindowTokens() - intent.maxOutputTokens()),
                TextInputs.estimatedTokens(List.of()) + policy.maxInputBytes());
        if (inputLimit < 1) throw new AdmissionException(AI_CONTEXT_CAPACITY_EXCEEDED);

        var budget = new ContextBudget(binding.contextWindowTokens(), inputLimit, intent.maxOutputTokens(), 0);
        var ttl = earlier(deadline, now.plus(PREVIEW_TTL)).truncatedTo(ChronoUnit.MILLIS);
        var expiry = trial == null || trial.sourceExpiry() == null ? ttl : earlier(ttl, trial.sourceExpiry());
        boolean compare = trial != null && trial.compareWithDefault();
        var maxCharacters = effective.values().get("maxCharacters").asInt();
        var candidateCount = definition.candidateCount(effective.values());
        return quote(binding, current, policy, budget).flatMap(spend -> {
            var maximum = compare ? new Money(spend.maximum().amount().add(spend.maximum().amount()), spend.maximum().currency())
                    : spend.maximum();
            var total = new ExecutionOptions.SpendLimit(spend.destinationDigest(), spend.policyDigest(), spend.egressRevision(), spend.rate(), maximum);
            return requireBudget(current, total)
                    .then(contexts.assemble(intent, definition, effective, compare, budget, current, now, now.plus(policy.snapshotRetention())))
                    .flatMap(assembled -> {
                        var options = new ExecutionOptions(deadline, 1, policy.maxOutputBytes(), 0, 0, null, spend);
                        var purpose = trial == null ? null : Purpose.TEMPLATE_TRIAL;
                        var candidate = assembled.getFirst();
                        var plan = new Plan(effective.active(), intent.capability(), binding.definition(), current.budgetRef(),
                                current.releaseRef(), options, candidate.contentDigest(), definition.outputSchema(),
                                maxCharacters, false, candidateCount, purpose, trial == null ? null
                                        : variantDigest(trial.variant().kind(), effective.active(), candidate, effective));
                        var guarded = guardPreview(plan, candidate, current, binding);
                        if (!compare) return guarded.then(savePreview(current, expiry, candidate, plan))
                                .map(preview -> new ActionTemplateTrial.Comparison(candidate(preview, candidate, plan.variantDigest(), effective, intent), null, maximum));
                        var baseline = assembled.getLast();
                        var system = new ActionConfigurations.Active(ActionConfigurations.Selection.SYSTEM_DEFAULT, definition.action(), null, true);
                        var basePlan = new Plan(system, intent.capability(), binding.definition(), current.budgetRef(), current.releaseRef(),
                                options, baseline.contentDigest(), definition.outputSchema(), maxCharacters, false, candidateCount, purpose,
                                variantDigest(ActionTemplateTrial.Kind.SYSTEM_DEFAULT, system, baseline, effective));
                        return guarded.then(guardPreview(basePlan, baseline, current, binding)).then(Mono.defer(() -> {
                            var comparison = new ActionTemplateTrial.Comparison(
                                    candidate(preview(expiry, candidate, plan), candidate, plan.variantDigest(), effective, intent),
                                    candidate(preview(expiry, baseline, basePlan), baseline, basePlan.variantDigest(), effective, intent), maximum);
                            return persistPreviews(current, expiry, List.of(new Pending(candidate, plan), new Pending(baseline, basePlan)))
                                    .thenReturn(comparison);
                        }));
                    });
        });
    }

    private Mono<Void> guardPreview(Plan plan, ContextSnapshot snapshot, ExecutionContext context, ResolvedBinding binding) {
        return guard.authorize(new AiAdmissionAuthorizationGuard.Check(submission(plan, snapshot, context).request(), binding, snapshot, null,
                AiAdmissionAuthorizationGuard.Boundary.ADMISSION)).then();
    }

    private static ActionTemplateTrial.Candidate candidate(Preview preview, ContextSnapshot snapshot, String variantDigest,
                                                            ActionConfigurationService.Effective effective, Intent intent) {
        if (variantDigest == null) return new ActionTemplateTrial.Candidate(preview, null, List.of(), Map.of());
        var variables = PreparedWritingContext.variables(effective.values(), intent, snapshot.fragments());
        var messages = snapshot.messages().stream().map(message -> new ActionTemplateTrial.Message(message.role().name(),
                ((ChatMessage.Text) message.content().getFirst()).text())).toList();
        return new ActionTemplateTrial.Candidate(preview, variantDigest, messages, variables);
    }

    private static String variantDigest(ActionTemplateTrial.Kind kind, ActionConfigurations.Active action, ContextSnapshot snapshot,
                                        ActionConfigurationService.Effective effective) {
        return CanonicalJson.digest(CanonicalJson.fields("variant", kind, "action", action,
                "template", snapshot.actionTemplateDigest(), "values", effective.values()));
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
                    .flatMap(value -> ticket(owner, value.contextSnapshotId()).zipWith(snapshots.findSnapshot(owner, value.contextSnapshotId()))
                            .switchIfEmpty(Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND)))
                            .flatMap(pair -> {
                                TextInputs.requireActualSnapshot(value, pair.getT2());
                                var plan = pair.getT1().plan();
                                if (plan.trial() || pair.getT1().operationHash() == null || !Objects.equals(plan.budgetRef(), current.budgetRef())
                                        || !plan.action().definitionRef().equals(pair.getT2().preparedAction())) {
                                    throw new AdmissionException(AI_INVALID_ACTION_INPUT);
                                }
                                return configurations.requireEnabled(ExecutionOwners.from(current), plan.action().definitionRef().id())
                                        .then(policies.current(current)).map(policy -> policy.intersect(ceiling)).flatMap(policy ->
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
                previous.preparedAction(), previous.actionTemplateDigest());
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
                .flatMap(values -> {
                    var rate = values.getT1();
                    var connection = values.getT2();
                    if (gateway == null || !gateway.supportsTextChat(binding, connection)) {
                        return Mono.error(new AdmissionException(AI_UNSUPPORTED_CAPABILITY));
                    }
                    Supplier<AdmissionException> unavailable = () -> new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE);
                    var revision = egress == null ? Mono.just(0L) : egress.requireAllowedRevision(connection.endpoint(), scheduler, unavailable, unavailable);
                    return revision.map(egressRevision -> new ExecutionOptions.SpendLimit(ExecutionOptions.SpendLimit.destination(binding, connection),
                            CanonicalJson.digest(policy), egressRevision, rate.definition(),
                            GenerationPricing.amount(rate, budget.maxInputTokens(), budget.reservedOutputTokens())));
                })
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
        return Mono.defer(() -> {
            var preview = preview(expiry, snapshot, plan);
            return persistPreviews(context, expiry, List.of(new Pending(snapshot, plan))).thenReturn(preview);
        });
    }

    private Mono<Void> persistPreviews(ExecutionContext context, Instant expiry, List<Pending> pending) {
        var owner = ExecutionOwners.from(context);
        if (reactiveTickets != null) return reactiveTickets.save(owner, expiry, pending);
        return Mono.fromRunnable(() -> transactions.required(() -> {
            for (var item : pending) {
                var now = clock.instant();
                if (!expiry.isAfter(now)) throw new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID);
                tickets.pruneExpired(now);
                tickets.insert(owner, item.snapshot(), expiry, item.plan());
            }
            return null;
        })).subscribeOn(scheduler).then();
    }

    private static Preview preview(Instant expiry, ContextSnapshot snapshot, Plan plan) {
        return new Preview(snapshot.snapshotId(), expiry, plan.action(), plan.contentDigest(), PreparedWritingContext.preview(snapshot),
                snapshot.truncations(), snapshot.inputTokens(), plan.options().spendLimit().maximum());
    }

    @Override
    public Mono<AcceptedExecution> submitPrepared(String prepareId, ExecutionContext context, Runnable requireCurrentTarget) {
        return submitPrepared(prepareId, context, Objects.requireNonNull(requireCurrentTarget), null);
    }

    @Override
    public Mono<AcceptedExecution> submitPreparedReactive(String prepareId, ExecutionContext context, Supplier<Mono<Void>> requireCurrentTarget) {
        return submitPrepared(prepareId, context, null, Objects.requireNonNull(requireCurrentTarget));
    }

    private Mono<AcceptedExecution> submitPrepared(String prepareId, ExecutionContext context, Runnable legacyTarget,
                                                   Supplier<Mono<Void>> reactiveTarget) {
        return withTicket(prepareId, context, false, (current, ticket) -> accepted(prepareId, current, ticket)
                .switchIfEmpty(Mono.defer(() -> submitNew(prepareId, current, ticket, legacyTarget, reactiveTarget))
                        .onErrorResume(AdmissionException.class, error -> accepted(prepareId, current, ticket).switchIfEmpty(Mono.error(error)))));
    }

    @Override
    public Mono<AcceptedExecution> receipt(String prepareId, ExecutionContext context) {
        return withTicket(prepareId, context, false, (current, ticket) -> accepted(prepareId, current, ticket));
    }

    @Override
    public Mono<AcceptedExecution> submitTemplateTrial(String prepareId, ExecutionContext context) {
        return withTicket(prepareId, context, true, (current, ticket) -> accepted(prepareId, current, ticket)
                .switchIfEmpty(Mono.defer(() -> {
                    var plan = ticket.plan();
                    var fixed = new ExecutionContext(current.executionId(), current.traceId(), current.authorization(), plan.options().deadline(),
                            null, plan.budgetRef(), current.releaseRef(), current.idempotencyKey());
                    return submitNew(prepareId, fixed, ticket, () -> {}, null)
                            .onErrorResume(AdmissionException.class, error -> accepted(prepareId, current, ticket).switchIfEmpty(Mono.error(error)));
                })));
    }

    @Override
    public Mono<AcceptedExecution> templateTrialReceipt(String prepareId, ExecutionContext context) {
        return withTicket(prepareId, context, true, (current, ticket) -> accepted(prepareId, current, ticket)
                .switchIfEmpty(Mono.defer(() -> ticket.operationHash() == null && ticket.expiry().isAfter(clock.instant())
                        ? Mono.empty() : Mono.error(new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID)))));
    }

    private Mono<AcceptedExecution> withTicket(String prepareId, ExecutionContext context, boolean trial,
                                               BiFunction<ExecutionContext, Ticket, Mono<AcceptedExecution>> work) {
        return Mono.defer(() -> {
            ContractChecks.id(prepareId, "prepareId");
            ContractChecks.id(context.idempotencyKey(), "operationKey");
            if (context.parentExecutionId() != null) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
            return authorization.requireFreshRead(context, AdmissionAuthorization.INVOKE)
                    .flatMap(current -> ticket(ExecutionOwners.from(current), prepareId)
                            .switchIfEmpty(Mono.error(new AdmissionException(AI_CONTEXT_EXPIRED_OR_INVALID)))
                            .flatMap(ticket -> ticket.plan().trial() == trial ? work.apply(current, ticket)
                                    : Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND))));
        });
    }

    private Mono<Ticket> ticket(ExecutionOwner owner, String prepareId) {
        return reactiveTickets == null ? Mono.fromCallable(() -> tickets.find(owner, prepareId).orElse(null)).subscribeOn(scheduler)
                : reactiveTickets.find(owner, prepareId);
    }

    private Mono<AcceptedExecution> accepted(String prepareId, ExecutionContext context, Ticket ticket) {
        String key = context.idempotencyKey();
        if (ticket.operationHash() != null && !ticket.operationHash().equals(PreparedActionTicketStore.operationHash(key)))
            return Mono.error(new AdmissionException(AI_IDEMPOTENCY_CONFLICT));
        var owner = ExecutionOwners.from(context);
        var capability = ticket.plan().capability().id();
        var accepted = admissions == null ? legacyExecutions.findAccepted(owner, capability, key) : admissions.findAccepted(owner, capability, key);
        return accepted.flatMap(invocation -> {
            if (!prepareId.equals(invocation.contextSnapshotId())
                    || !(invocation.request().input() instanceof GenerationRequest generation)
                    || !ticket.plan().action().definitionRef().equals(generation.action()))
                return Mono.error(new AdmissionException(AI_IDEMPOTENCY_CONFLICT));
            var receipt = new AcceptedExecution(invocation.request().context().executionId(),
                    AcceptedExecution.Kind.INVOCATION, invocation.acceptedAt());
            return ticket.plan().trial() ? Mono.just(receipt) : authorization.readInvocation(invocation, context).thenReturn(receipt);
        });
    }

    private Mono<AcceptedExecution> submitNew(String prepareId, ExecutionContext current, Ticket ticket, Runnable legacyTarget,
                                             Supplier<Mono<Void>> reactiveTarget) {
        var plan = ticket.plan();
        WritingActionDefinition currentDefinition = definitions.get(plan.action().definitionRef());
        if (currentDefinition == null || currentDefinition.structuredOutput() != null && !currentDefinition.structuredOutput().enabledForNew()) {
            return Mono.error(new AdmissionException(AI_CAPABILITY_DISABLED));
        }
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
        var submission = submission(plan, snapshot, fixed);
        boolean reactiveReady = reactiveTickets != null && configurations.hasReactiveLock();
        if (reactiveTarget != null || plan.trial() && reactiveReady) {
            if (!reactiveReady) return Mono.error(new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE));
            return coordinator.submitPreparedActionReactive(submission, () -> {
                Mono<Void> target = reactiveTarget == null ? Mono.empty() : Mono.defer(reactiveTarget);
                Mono<Void> configuration = plan.repeat() || plan.trial()
                        ? configurations.requireEnabledInReactiveTransaction(owner, plan.action().definitionRef().id())
                        : configurations.requireActiveInReactiveTransaction(owner, plan.action());
                return target.then(configuration).then(reactiveTickets.claim(owner, prepareId, fixed.idempotencyKey()));
            });
        }
        if (reactiveTickets != null) return Mono.error(new AdmissionException(AI_CONFIGURATION_NOT_AVAILABLE));
        return coordinator.submitPreparedAction(submission, () -> {
            legacyTarget.run();
            if (!plan.repeat() && !plan.trial()) {
                configurations.requireActiveInCurrentTransaction(owner, plan.action());
            } else {
                configurations.requireEnabledInCurrentTransaction(owner, plan.action().definitionRef().id());
            }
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
                    .flatMap(ticket -> ticket.plan().trial() ? Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND))
                            : result(invocationId, invocation, generation, owner, ticket));
        });
    }

    @Override
    public Mono<ActionTemplateTrial.Result> templateTrialResult(String invocationId, ExecutionContext context) {
        ContractChecks.id(invocationId, "invocationId");
        return authorization.requireFreshRead(context, AdmissionAuthorization.READ).flatMap(current -> {
            var owner = ExecutionOwners.from(current);
            return executions.find(owner, invocationId).switchIfEmpty(Mono.error(new AdmissionException(AI_NOT_FOUND)))
                    .flatMap(invocation -> {
                        if (!(invocation.request().input() instanceof GenerationRequest generation) || generation.action() == null)
                            return Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND));
                        return ticket(owner, invocation.contextSnapshotId()).filter(value -> value.plan().trial() && value.operationHash() != null)
                                .switchIfEmpty(Mono.error(new AdmissionException(AI_ACTION_NOT_FOUND)))
                                .flatMap(value -> trialOutput(invocationId, invocation, generation, owner, value, current)
                                        .zipWith(trialFee(invocationId, invocation, owner), (output, fee) ->
                                                new ActionTemplateTrial.Result(output.accessible(), output.result(), invocation.state(),
                                                        invocation.error(), value.plan().options().spendLimit().maximum(),
                                                        fee.charge(), fee.state(), output.raw(), output.originalText())));
                    });
        });
    }

    private Mono<TrialOutput> trialOutput(String id, Invocation invocation, GenerationRequest generation, ExecutionOwner owner,
                                          Ticket ticket, ExecutionContext context) {
        return authorization.readInvocation(invocation, context)
                .then(result(id, invocation, generation, owner, ticket)).flatMap(output -> {
                    if (output.status() == Status.VALID) {
                        return snapshots.findSnapshot(owner, invocation.contextSnapshotId())
                                .flatMap(snapshot -> Mono.justOrEmpty(snapshot.fragments().stream()
                                        .filter(fragment -> fragment.origin() == ContextSnapshot.Origin.TARGET).findFirst()))
                                .map(target -> new TrialOutput(true, output, null, target.text()))
                                .defaultIfEmpty(new TrialOutput(true, output, null, null));
                    }
                    if (output.status() != Status.INVALID_OUTPUT || invocation.result() == null)
                        return Mono.just(new TrialOutput(true, output, null, null));
                    return results.find(owner, id, invocation.result()).ofType(InvocationResult.Generation.class)
                            .map(value -> value.value().outputs().stream().flatMap(message -> message.content().stream())
                                    .filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast)
                                    .map(ChatMessage.Text::text).collect(Collectors.joining("\n")))
                            .map(raw -> new TrialOutput(true, output, raw.isEmpty() ? null : raw, null))
                            .defaultIfEmpty(new TrialOutput(true, output, null, null));
                })
                .onErrorResume(AccessDeniedException.class, denied -> Mono.just(new TrialOutput(false, null, null, null)));
    }

    private Mono<TrialFee> trialFee(String id, Invocation invocation, ExecutionOwner owner) {
        if (invocation.activeAttemptId() == null) return Mono.just(new TrialFee("NOT_RESERVED", null));
        return executions.findAttempt(owner, id, invocation.activeAttemptId())
                .flatMap(attempt -> attempt.budgetReservationId() == null ? Mono.<BudgetReservation>empty()
                        : budgets.reservation(owner, attempt.budgetReservationId()))
                .flatMap(found -> budgets.finalSettlement(owner, found.reservationId())
                        .map(settlement -> new TrialFee(settlement.state().name(), settlement.charge()))
                        .defaultIfEmpty(new TrialFee(found.state().name(), null)))
                .defaultIfEmpty(new TrialFee("NOT_RESERVED", null));
    }

    private record TrialOutput(boolean accessible, Result result, String raw, String originalText) {
    }

    private record TrialFee(String state, Money charge) {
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
                    var checked = PreparedActionResults.validate(output.value(), ref.partial(), plan.schema(), plan.maxCharacters(), plan.candidateCount(), structuredSchemas.get(generation.action()));
                    return new Result(id, generation.action(), plan.schema(), ref.contentDigest(), generation.sources(),
                            checked.reason() == null ? Status.VALID : Status.INVALID_OUTPUT, checked.value(), checked.reason());
                });
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }
}
