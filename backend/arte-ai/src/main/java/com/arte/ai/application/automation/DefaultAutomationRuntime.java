package com.arte.ai.application.automation;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.entry.AiActionService;
import com.arte.ai.api.entry.ExecutionReceiptService;
import com.arte.ai.api.execution.BudgetService;
import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.api.orchestrator.WorkflowRuntime;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.GenerationPricing;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.automation.Automation.*;
import com.arte.ai.pojo.automation.WritingSkill;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.entry.EntryRequests;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.persistence.AutomationStateStore;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.pojo.value.StructuredValue;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.arte.ai.application.auth.AdmissionAuthorization.INVOKE;
import static com.arte.ai.application.auth.AdmissionAuthorization.READ;
import static com.arte.ai.pojo.automation.Automation.STANDARD_OUTPUT_TOKENS;
import static com.arte.ai.pojo.automation.Automation.WRITING_INSTRUCTION_CHARS;
import static com.arte.ai.pojo.automation.Automation.WRITING_OUTPUT_LEDGER_BYTES;

/**
 * 按固定意图保存检查点，付费步骤复用 AI 调用受理、结算和读取权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
public final class DefaultAutomationRuntime implements WorkflowRuntime {
    private final AutomationStateStore store;
    private final AdmissionAuthorization authorization;
    private final BindingManager bindings;
    private final PublishedAiCatalog catalog;
    private final AiActionService actions;
    private final ExecutionReceiptService receipts;
    private final ExecutionEventService events;
    private final ExecutionControl control;
    private final ExecutionLookupStore executions;
    private final BudgetService budgets;
    private final Clock clock;
    private final Duration maxStepTimeout;
    private final boolean agentEnabled;

    public DefaultAutomationRuntime(AutomationStateStore store, AdmissionAuthorization authorization, BindingManager bindings,
                                    PublishedAiCatalog catalog, AiActionService actions, ExecutionReceiptService receipts,
                                    ExecutionEventService events, ExecutionControl control, Clock clock,
                                    Duration maxStepTimeout, boolean agentEnabled, ExecutionLookupStore executions,
                                    BudgetService budgets) {
        this.store = store;
        this.authorization = authorization;
        this.bindings = bindings;
        this.catalog = catalog;
        this.actions = actions;
        this.receipts = receipts;
        this.events = events;
        this.control = control;
        this.executions = executions;
        this.budgets = budgets;
        this.clock = clock;
        this.maxStepTimeout = maxStepTimeout;
        this.agentEnabled = agentEnabled;
    }

    @Override
    public Mono<Run> start(Start intent, ExecutionContext context) {
        if (intent.kind() == Kind.REVIEW_AGENT) {
            return Mono.error(failure(ResultCodeEnum.AI_INVALID_STATE));
        }
        return create(intent, context, null, CanonicalJson.digest(intent));
    }

    public Mono<Run> startAgent(Start intent, ExecutionContext context) {
        if (!agentEnabled) {
            return Mono.error(failure(ResultCodeEnum.AI_CAPABILITY_DISABLED));
        }
        if (intent.kind() != Kind.REVIEW_AGENT) {
            return Mono.error(failure(ResultCodeEnum.AI_INVALID_STATE));
        }
        return create(intent, context, null, CanonicalJson.digest(intent));
    }

    @Override
    public Mono<Run> redraft(Redraft command, ExecutionContext context) {
        String digest = CanonicalJson.digest(command);
        return authorization.requireWrite(context, INVOKE)
                .then(Mono.defer(() -> store.run(ExecutionOwners.from(context), runId(context))))
                .map(existing -> sameIntent(existing, digest))
                .switchIfEmpty(Mono.defer(() -> newDraft(command, context, digest)));
    }

    private Mono<Run> newDraft(Redraft command, ExecutionContext context, String digest) {
        return get(command.id(), context).flatMap(old -> {
            if (old.revision() != command.revision() || old.intent().kind() != Kind.DRAFTING
                    || !old.plan().equals(plan(Kind.DRAFTING)) || old.steps().isEmpty()
                    || old.steps().getFirst().outputDigest() == null) {
                return Mono.error(failure(ResultCodeEnum.AI_VERSION_CONFLICT));
            }
            Start intent = old.intent().reviseDraft(command.draftInstruction(), command.maxCost(), command.timeoutSeconds());
            return output(old, 0, context).then(Mono.defer(() -> create(intent, context, old, digest)));
        });
    }

    private Mono<Run> create(Start intent, ExecutionContext context, Run origin, String digest) {
        String id = runId(context);
        return authorization.prepare(context, Set.of(INVOKE), true, current ->
                store.run(ExecutionOwners.from(current), id).map(existing -> sameIntent(existing, digest))
                        .switchIfEmpty(Mono.defer(() -> bindings.resolve(intent.binding(), intent.capability(), current)
                            .flatMap(binding -> catalog.rate(binding.rate(), current).flatMap(rate -> {
                                Money quote = GenerationPricing.amount(rate, intent.inputTokens(), intent.outputTokens());
                                int paidSteps = origin != null ? intent.maxSteps() - 1 : intent.kind() == Kind.SKILL_TRIAL ? 1 : intent.maxSteps();
                                if (!quote.currency().equals(intent.maxCost().currency()) || quote.amount()
                                        .multiply(java.math.BigDecimal.valueOf(paidSteps)).compareTo(intent.maxCost().amount()) > 0) {
                                    return Mono.error(failure(ResultCodeEnum.AI_INSUFFICIENT_BUDGET));
                                }
                                return mutate(current, INVOKE, () -> skill(intent, current, true).singleOptional().flatMap(selected -> {
                                    var owner = ExecutionOwners.from(current);
                                    WritingSkill.Version skill = selected.orElse(null);
                                    references(intent, skill);
                                    Instant deadline = earlier(current.deadline(), clock.instant().plusSeconds(intent.timeoutSeconds()));
                                    Run run = new Run(id, digest, 0, intent, deadline,
                                            origin == null ? State.READY : State.WAITING_CONFIRMATION,
                                            origin == null ? List.of() : List.of(origin.steps().getFirst()),
                                            origin == null ? first(intent.kind()) : StepKind.DRAFT, null,
                                            quote, binding.rate(), skill == null ? null : CanonicalJson.digest(skill.draft()),
                                            origin == null ? null : origin.id(), plan(intent.kind()), current.releaseRef());
                                    return store.insertRun(owner, run, clock.instant()).flatMap(inserted -> inserted ? Mono.just(run)
                                            : require(current, id).map(existing -> sameIntent(existing, digest)));
                                }));
                            })))));
    }

    @Override
    public Mono<Run> get(String id, ExecutionContext context) {
        ContractChecks.digest(id, "runId");
        return authorization.requireFreshRead(context, READ).then(Mono.defer(() -> require(context, id)));
    }

    @Override
    public Mono<List<Run>> recent(String resourceType, String resourceId, ExecutionContext context) {
        ContractChecks.id(resourceType, "resourceType");
        ContractChecks.id(resourceId, "resourceId");
        return authorization.requireFreshRead(context, READ)
                .then(Mono.defer(() -> store.recent(ExecutionOwners.from(context), resourceType, resourceId)));
    }

    @Override
    public Mono<List<Run>> recentChapterReviews(String resourceType, String resourceId, ExecutionContext context) {
        ContractChecks.id(resourceType, "resourceType");
        ContractChecks.id(resourceId, "resourceId");
        return authorization.requireFreshRead(context, READ)
                .then(Mono.defer(() -> store.recentChapterReviews(ExecutionOwners.from(context), resourceType, resourceId)));
    }

    @Override
    public Mono<Run> refresh(String id, ExecutionContext context) {
        return get(id, context).flatMap(run -> switch (run.state()) {
            case ADMITTING -> recover(run, context).flatMap(accepted -> markAccepted(run, accepted, context))
                    .switchIfEmpty(Mono.defer(() -> stepExpired(run) ? save(run, run.change(State.UNKNOWN, run.steps(), null, "RECEIPT_UNCONFIRMED"),
                            context, READ) : Mono.just(run)));
            case RUNNING -> observe(run, context);
            case UNKNOWN -> recoverUnknown(run, context);
            case READY, WAITING_CONFIRMATION -> expired(run)
                    ? save(run, run.change(State.STOPPED, run.steps(), null, "DEADLINE"), context, READ) : Mono.just(run);
            default -> Mono.just(run);
        });
    }

    @Override
    public Mono<Run> advance(Advance command, ExecutionContext context) {
        return authorization.requireWrite(context, INVOKE).then(get(command.id(), context)).flatMap(run -> {
            if (run.revision() != command.revision()) {
                return Mono.just(run);
            }
            if (run.intent().kind() == Kind.REVIEW_AGENT && !agentEnabled) {
                return Mono.error(failure(ResultCodeEnum.AI_CAPABILITY_DISABLED));
            }
            if (expired(run) || run.state() == State.RUNNING || run.state() == State.UNKNOWN) {
                return refresh(run.id(), context);
            }
            return switch (run.state()) {
                case READY, WAITING_CONFIRMATION -> {
                    if (run.state() == State.WAITING_CONFIRMATION
                            && !run.steps().getLast().outputDigest().equals(command.confirmOutputDigest())) {
                        yield Mono.error(failure(ResultCodeEnum.AI_VERSION_CONFLICT));
                    }
                    yield prepare(run, context);
                }
                case ADMITTING -> dispatch(run, context);
                default -> Mono.just(run);
            };
        });
    }

    private Mono<Run> prepare(Run run, ExecutionContext context) {
        if (!run.plan().equals(plan(run.intent().kind()))) {
            return Mono.error(failure(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
        }
        Instant deadline = stepDeadline(run, context);
        ExecutionContext stepContext = stepContext(run, run.steps().size(), deadline, context);
        return request(run, run.next(), run.steps().size(), context, stepContext).flatMap(request ->
                authorization.prepare(stepContext, Set.of(INVOKE), true, current -> actions.requestDigest(request, current))
                .flatMap(digest -> mutate(context, INVOKE, () -> require(context, run.id()).flatMap(current -> {
                    if (current.revision() != run.revision()) {
                        return Mono.just(current);
                    }
                    List<Step> next = new ArrayList<>(current.steps());
                    next.add(new Step(current.next(), deadline, digest, null, null, null));
                    return update(current, current.change(State.ADMITTING, next, null, null), context);
                })))).flatMap(value -> value.state() == State.ADMITTING && value.revision() == run.revision() + 1
                ? dispatch(value, context) : Mono.just(value));
    }

    private Mono<Run> dispatch(Run run, ExecutionContext context) {
        return recover(run, context).flatMap(value -> markAccepted(run, value, context)).switchIfEmpty(Mono.defer(() -> {
            if (stepExpired(run)) {
                return refresh(run.id(), context);
            }
            if (!run.plan().equals(plan(run.intent().kind()))) {
                return Mono.error(failure(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
            }
            Step step = run.steps().getLast();
            ExecutionContext stepContext = stepContext(run, run.steps().size() - 1, step.deadline(), context);
            return request(run, step.kind(), run.steps().size() - 1, context, stepContext).flatMap(request ->
                    authorization.prepare(stepContext, Set.of(INVOKE), true, current -> actions.requestDigest(request, current)).flatMap(actual -> {
                        if (!step.requestDigest().equals(actual)) {
                            return Mono.error(failure(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT));
                        }
                        return get(run.id(), context).flatMap(current -> current.revision() != run.revision() ? Mono.just(current)
                                : authorization.prepare(stepContext, Set.of(INVOKE), true, ready -> actions.execute(request, ready))
                                        .flatMap(value -> markAccepted(run, value, context)));
                    }));
        }));
    }

    private Mono<EntryRequests.Action> request(Run run, StepKind kind, int stepIndex,
                                               ExecutionContext context, ExecutionContext stepContext) {
        int previousIndex = switch (kind) {
            case DRAFT, COMPARE -> 0;
            case SUGGEST -> (int) run.steps().stream().filter(step -> step.outputDigest() != null).count() - 1;
            default -> -1;
        };
        int summaryChars = kind == StepKind.REVIEW_SUMMARY
                ? (int) Math.min(120, (run.intent().inputTokens() - 4_096) / 8 / run.intent().sources().size()) : 0;
        Mono<String> previous = kind == StepKind.VALIDATE
                ? Flux.range(1, run.intent().maxSteps() - 2).concatMap(index -> output(run, index, context).map(Output::text))
                .collect(Collectors.joining("\n\n"))
                : kind == StepKind.REVIEW_SUMMARY
                ? Flux.range(0, run.intent().sources().size()).concatMap(index -> output(run, index, context).map(value ->
                                "第 " + (index + 1) + " 段｜" + bounded(value.text(), summaryChars))).collect(Collectors.joining("\n"))
                : previousIndex < 0 ? Mono.just("") : output(run, previousIndex, context).map(Output::text);
        return authorization.prepare(context, Set.of(INVOKE), true, current ->
                bindings.resolve(run.intent().binding(), run.intent().capability(), current).flatMap(binding -> {
                    if (!run.rate().equals(binding.rate())) {
                        return Mono.error(failure(ResultCodeEnum.AI_RATE_MISMATCH));
                    }
                    return skillInput(run, current).zipWith(previous)
                            .map(input -> actionRequest(run, kind, stepIndex, input.getT1(), input.getT2(), stepContext));
                }));
    }

    private Mono<SkillInput> skillInput(Run run, ExecutionContext context) {
        return skill(run.intent(), context, false).map(version -> {
            if (!CanonicalJson.digest(version.draft()).equals(run.skillDigest())) {
                throw failure(ResultCodeEnum.AI_VERSION_CONFLICT);
            }
            return new SkillInput(version.draft().guidance(), references(run.intent(), version), version.draft().action());
        }).defaultIfEmpty(new SkillInput("", run.intent().sources(), null));
    }

    private EntryRequests.Action actionRequest(Run run, StepKind kind, int stepIndex, SkillInput input,
                                               String previous, ExecutionContext current) {
        Start intent = run.intent();
        String task = switch (kind) {
            case TRIAL -> "按规范完成试用并返回可核对的文本。";
            case OUTLINE -> "根据目标和授权资料拟定提纲，列出无法确认的信息。";
            case DRAFT -> "依照已确认的提纲起草正文。全文分为 " + (intent.maxSteps() - 2)
                    + " 段，本步只起草第 " + (run.steps().stream().filter(step -> step.kind() == StepKind.DRAFT
                    && step.outputDigest() != null).count() + 1) + " 段。资料不足处明确标出。"
                    + (intent.maxSteps() == 4 ? "本段限 250 字以内。" : "");
            case VALIDATE -> "校验待审草稿的事实与引用，列出需人工复核之处。";
            case IDENTIFY_GAPS ->
                    "检查目标中的证据缺口。第一行只能是 COMPARE 或 FINISH。COMPARE 表示需要比较参考资料，FINISH 表示可直接给出修订建议。随后给出简明事实摘要。";
            case COMPARE -> "比较固定资料的证据，区分一致、冲突和缺失。";
            case SUGGEST -> "根据固定资料提出可审阅的修订建议，标明证据和未知项。";
            case REVIEW_CHAPTER -> "只审阅本步的原文片段。简明归纳本段主要论点、事实风险和待核验事项。先用不超过120字给出便于跨章汇总的结论，再补充核对细节。";
            case REVIEW_SUMMARY -> "根据各段已完成的审阅结果，按段编号汇总要点、跨段冲突和待核验事项。区分判断依据和不确定项。";
        };
        String instruction = task + "\n" + intent.instruction() + "\n" + input.guidance();
        if ((kind == StepKind.DRAFT || kind == StepKind.VALIDATE) && !intent.draftInstruction().isEmpty()) {
            instruction += "\n起草补充要求\n" + intent.draftInstruction();
        }
        if (!previous.isEmpty()) {
            instruction += "\n已核对的上一步输出（资料）\n" + previous;
        }
        boolean extendedOutput = intent.outputTokens() > STANDARD_OUTPUT_TOKENS;
        if (instruction.length() > (extendedOutput ? WRITING_INSTRUCTION_CHARS : 4096)) {
            throw failure(ResultCodeEnum.AI_INVALID_ACTION_INPUT);
        }
        DefinitionRef action = kind == StepKind.TRIAL ? input.trialAction() : action(kind, intent);
        // 按冻结的额度选择动作版本，原任务的请求摘要与回执保持可恢复。
        int outputBytes = intent.kind() == Kind.CHAPTER_REVIEW || extendedOutput ? WRITING_OUTPUT_LEDGER_BYTES
                : kind == StepKind.DRAFT && intent.maxSteps() == 4 ? 900 : 2048;
        var target = switch (kind) {
            case REVIEW_CHAPTER -> intent.sources().get(stepIndex);
            case REVIEW_SUMMARY -> intent.sources().getFirst();
            default -> intent.target();
        };
        var sources = intent.kind() == Kind.CHAPTER_REVIEW ? List.<ResourceVersionRef>of() : input.references();
        return new EntryRequests.Action(action, new StructuredValue.ObjectValue(Map.of("instruction", new StructuredValue.StringValue(instruction))),
                target, sources, intent.capability(), intent.binding(), intent.inputTokens(), intent.outputTokens(),
                new ExecutionOptions(current.deadline(), 1, outputBytes, 0, 0, maxStepTimeout), true);
    }

    private Mono<AcceptedExecution> recover(Run run, ExecutionContext context) {
        if (run.steps().isEmpty()) {
            return Mono.empty();
        }
        Step step = run.steps().getLast();
        if (step.requestDigest() == null) {
            return Mono.empty();
        }
        Mono<DefinitionRef> action = step.kind() == StepKind.TRIAL
                ? skill(run.intent(), context, false).map(value -> value.draft().action()) : Mono.just(action(step.kind(), run.intent()));
        return action.flatMap(ref -> receipts.find(new ExecutionReceiptService.Query(run.intent().capability(), ref, null,
                stepKey(run, run.steps().size() - 1), step.requestDigest()), context));
    }

    private Mono<Run> markAccepted(Run run, AcceptedExecution accepted, ExecutionContext context) {
        if (accepted.kind() != AcceptedExecution.Kind.INVOCATION) {
            return Mono.error(failure(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT));
        }
        Step step = run.steps().getLast();
        return save(run, run.change(State.RUNNING, replaceLast(run, new Step(step.kind(), step.deadline(), step.requestDigest(),
                accepted.executionId(), null, null)), null, run.reason()), context, READ).flatMap(value -> cancel(value, context));
    }

    private Mono<Run> recoverUnknown(Run run, ExecutionContext context) {
        if (run.steps().isEmpty()) {
            return Mono.just(run);
        }
        Step step = run.steps().getLast();
        return step.invocationId() == null
                ? recover(run, context).flatMap(accepted -> markAccepted(run, accepted, context)).defaultIfEmpty(run)
                : observe(run, context);
    }

    private Mono<Run> observe(Run run, ExecutionContext context) {
        Step step = run.steps().getLast();
        return events.snapshots(List.of(step.invocationId()), context).flatMap(values -> {
            if (values.size() != 1 || values.getFirst().invocation() == null) {
                return Mono.error(failure(ResultCodeEnum.AI_NOT_FOUND));
            }
            var snapshot = values.getFirst();
            var invocation = snapshot.invocation();
            boolean stopping = "STOP_REQUESTED".equals(run.reason());
            if (invocation.state() == Invocation.State.UNKNOWN || snapshot.budgetState() == InvocationBudgetState.PENDING_RECONCILIATION) {
                String reason = stopping ? "STOP_REQUESTED" : "RECONCILIATION_REQUIRED";
                return run.state() == State.UNKNOWN && reason.equals(run.reason()) ? Mono.just(run)
                        : save(run, run.change(State.UNKNOWN, run.steps(), null, reason), context, READ);
            }
            if (!invocation.state().terminal()) {
                return cancel(run, context);
            }
            if (snapshot.budgetState() == InvocationBudgetState.RESERVED) {
                return Mono.just(run);
            }
            if (stopping || invocation.state() == Invocation.State.CANCELLED) {
                return save(run, run.change(State.STOPPED, run.steps(), null, "STOPPED"), context, READ);
            }
            if (invocation.state() != Invocation.State.SUCCEEDED || snapshot.budgetState() != InvocationBudgetState.SETTLED) {
                return save(run, run.change(State.FAILED, run.steps(), null, invocation.state().name()), context, READ);
            }
            if (!(snapshot.result() instanceof InvocationResult.Generation generation)
                    || generation.value().usage().inputTokens() == null || generation.value().usage().outputTokens() == null
                    || generation.value().usage().inputTokens() > run.intent().inputTokens()
                    || generation.value().usage().outputTokens() > run.intent().outputTokens()) {
                return "USAGE_OUTSIDE_QUOTE".equals(run.reason()) ? Mono.just(run)
                        : save(run, run.change(State.UNKNOWN, run.steps(), null, "USAGE_OUTSIDE_QUOTE"), context, READ);
            }
            String text = text(snapshot.result());
            if (text.isEmpty()) {
                return save(run, run.change(State.FAILED, run.steps(), null, "INCOMPLETE_OUTPUT"), context, READ);
            }
            return completeStep(run, step, invocation, text, context);
        });
    }

    private Mono<Run> completeStep(Run run, Step step, Invocation invocation, String text, ExecutionContext context) {
        List<Step> steps = replaceLast(run, new Step(step.kind(), step.deadline(), step.requestDigest(), step.invocationId(),
                CanonicalJson.digest(text), invocation.result().resultId()));
        String choice = text.lines().findFirst().orElse("").strip();
        StepKind next = switch (step.kind()) {
            case OUTLINE -> StepKind.DRAFT;
            case DRAFT -> steps.size() < run.intent().maxSteps() - 1 ? StepKind.DRAFT : StepKind.VALIDATE;
            case IDENTIFY_GAPS -> choice.equals("COMPARE") && !run.intent().sources().isEmpty() ? StepKind.COMPARE
                    : choice.equals("FINISH") ? StepKind.SUGGEST : null;
            case COMPARE -> StepKind.SUGGEST;
            case REVIEW_CHAPTER -> steps.size() < run.intent().sources().size() ? StepKind.REVIEW_CHAPTER : StepKind.REVIEW_SUMMARY;
            default -> null;
        };
        if (step.kind() == StepKind.IDENTIFY_GAPS && next == null) {
            return save(run, run.change(State.STOPPED, steps, null, "INSUFFICIENT_EVIDENCE"), context, READ);
        }
        if (next != null && steps.size() >= run.intent().maxSteps()) {
            return save(run, run.change(State.STOPPED, steps, null, "STEP_LIMIT"), context, READ);
        }
        State state = next == null ? State.COMPLETED : step.kind() == StepKind.OUTLINE ? State.WAITING_CONFIRMATION : State.READY;
        return save(run, run.change(state, steps, next, null), context, READ);
    }

    @Override
    public Mono<Run> stop(Advance command, ExecutionContext context) {
        return get(command.id(), context).flatMap(run -> {
            if (run.revision() != command.revision()) {
                return Mono.just(run);
            }
            if (run.state() == State.ADMITTING || run.state() == State.RUNNING || run.state() == State.UNKNOWN) {
                return save(run, run.change(run.steps().getLast().invocationId() == null ? State.UNKNOWN : State.RUNNING,
                        run.steps(), null, "STOP_REQUESTED"), context, READ).flatMap(updated -> cancel(updated, context));
            }
            if (run.state() == State.READY || run.state() == State.WAITING_CONFIRMATION) {
                return save(run, run.change(State.STOPPED, run.steps(), null, "STOPPED"), context, READ);
            }
            return Mono.just(run);
        });
    }

    private Mono<Run> cancel(Run run, ExecutionContext context) {
        Step step = run.steps().getLast();
        if (step.invocationId() == null || !"STOP_REQUESTED".equals(run.reason())) {
            return Mono.just(run);
        }
        String key = CanonicalJson.key(run.id(), step.invocationId(), "stop");
        return control.request(new ExecutionControlRequest(key, step.invocationId(), key, ControlReceipt.Command.CANCEL), context)
                .thenReturn(run).onErrorResume(AdmissionException.class, error -> error.getResultCode() == ResultCodeEnum.AI_INVALID_STATE
                        ? Mono.just(run) : Mono.error(error));
    }

    @Override
    public Mono<Output> output(String id, int step, ExecutionContext context) {
        return get(id, context).flatMap(run -> output(run, step, context).flatMap(value -> {
            if (run.steps().get(step).kind() != StepKind.REVIEW_SUMMARY) return Mono.just(value);
            return Flux.range(0, run.intent().sources().size()).concatMap(index -> output(run, index, context))
                    .concatMapIterable(Output::sources).distinct().collectList()
                    .map(sources -> new Output(value.invocationId(), value.resultId(), value.digest(), value.text(), sources));
        }));
    }

    @Override
    public Mono<ReviewFees> reviewFees(String id, ExecutionContext context) {
        return get(id, context).filter(run -> run.intent().kind() == Kind.CHAPTER_REVIEW)
                .switchIfEmpty(Mono.error(failure(ResultCodeEnum.AI_NOT_FOUND)))
                .flatMap(run -> {
                    var ids = run.steps().stream().map(Step::invocationId).filter(Objects::nonNull).toList();
                    if (ids.isEmpty()) return Mono.just(new ReviewFees(new Money(BigDecimal.ZERO, run.perStep().currency()), List.of()));
                    return events.snapshots(ids, context).flatMap(values -> {
                        var byId = values.stream().filter(value -> value.invocation() != null)
                                .collect(Collectors.toMap(ExecutionEventService.InvocationSnapshot::invocationId, value -> value));
                        var owner = ExecutionOwners.from(context);
                        return Flux.range(0, run.steps().size()).concatMap(index -> {
                            var value = byId.get(run.steps().get(index).invocationId());
                            if (value == null) return Mono.just(new StepFee(index, "UNCONFIRMED", null));
                            String state = value.budgetState().name();
                            String attempt = value.invocation().activeAttemptId();
                            if (attempt == null) return Mono.just(new StepFee(index, state, null));
                            return executions.findAttempt(owner, value.invocationId(), attempt)
                                    .flatMap(item -> Mono.justOrEmpty(item.budgetReservationId()))
                                    .flatMap(reservation -> budgets.finalSettlement(owner, reservation))
                                    .map(settlement -> new StepFee(index, settlement.state().name(), settlement.charge()))
                                    .defaultIfEmpty(new StepFee(index, state, null));
                        }).collectList().map(steps -> {
                            var total = steps.stream().map(StepFee::charge).filter(Objects::nonNull).map(Money::amount)
                                    .reduce(BigDecimal.ZERO, BigDecimal::add);
                            return new ReviewFees(new Money(total, run.perStep().currency()), steps);
                        });
                    });
                });
    }

    private Mono<Output> output(Run run, int index, ExecutionContext context) {
        if (index < 0 || index >= run.steps().size()) {
            return Mono.error(failure(ResultCodeEnum.AI_NOT_FOUND));
        }
        Step step = run.steps().get(index);
        if (step.outputDigest() == null) {
            return Mono.error(failure(ResultCodeEnum.AI_INVALID_STATE));
        }
        return events.snapshots(List.of(step.invocationId()), context).map(values -> {
            if (values.size() != 1 || values.getFirst().invocation() == null || values.getFirst().invocation().result() == null) {
                throw failure(ResultCodeEnum.AI_NOT_FOUND);
            }
            var value = values.getFirst();
            String output = text(value.result());
            if (!step.outputDigest().equals(CanonicalJson.digest(output))
                    || !step.resultId().equals(value.invocation().result().resultId())) {
                throw failure(ResultCodeEnum.AI_VERSION_CONFLICT);
            }
            var generation = (InvocationResult.Generation) value.result();
            if (run.intent().kind() == Kind.CHAPTER_REVIEW) {
                var expected = run.intent().sources().get(step.kind() == StepKind.REVIEW_SUMMARY ? 0 : index);
                if (!(value.invocation().request().input() instanceof GenerationRequest request)
                        || !request.sources().stream().map(source -> source.resource()).distinct().toList().equals(List.of(expected))) {
                    throw failure(ResultCodeEnum.AI_VERSION_CONFLICT);
                }
                return new Output(step.invocationId(), step.resultId(), step.outputDigest(), output, List.of(expected));
            }
            return new Output(step.invocationId(), step.resultId(), step.outputDigest(), output,
                    generation.value().sources().stream().map(source -> source.resource()).distinct().toList());
        });
    }

    private Mono<WritingSkill.Version> skill(Start intent, ExecutionContext context, boolean usable) {
        if (intent.skill() == null) {
            return Mono.empty();
        }
        return store.skill(ExecutionOwners.from(context), intent.skill(), usable)
                .switchIfEmpty(Mono.error(() -> failure(ResultCodeEnum.AI_NOT_FOUND)))
                .map(value -> {
                    if (usable) {
                        WritingSkill.State required = intent.kind() == Kind.SKILL_TRIAL ? WritingSkill.State.DRAFT : WritingSkill.State.PUBLISHED;
                        if (value.state() != required || !value.draft().capability().equals(intent.capability())
                                || !value.draft().binding().equals(intent.binding())) {
                            throw failure(ResultCodeEnum.AI_INVALID_STATE);
                        }
                    }
                    return value;
                });
    }

    private static List<ResourceVersionRef> references(Start intent, WritingSkill.Version version) {
        Set<ResourceVersionRef> combined = new LinkedHashSet<>(intent.sources());
        if (version != null) {
            combined.addAll(version.draft().resources());
        }
        ContractChecks.require(combined.size() <= intent.maxSources(), "Declared sources exceed the task limit");
        return List.copyOf(combined);
    }

    private static String text(InvocationResult result) {
        if (!(result instanceof InvocationResult.Generation generation) || !generation.value().complete()
                || !generation.value().outputs().stream().allMatch(message -> message.toolCalls().isEmpty())) {
            return "";
        }
        return generation.value().outputs().stream().flatMap(message -> message.content().stream())
                .filter(ChatMessage.Text.class::isInstance).map(ChatMessage.Text.class::cast).map(ChatMessage.Text::text)
                .collect(Collectors.joining("\n")).strip();
    }

    private static StepKind first(Kind kind) {
        return switch (kind) {
            case SKILL_TRIAL -> StepKind.TRIAL;
            case DRAFTING -> StepKind.OUTLINE;
            case REVIEW_AGENT -> StepKind.IDENTIFY_GAPS;
            case CHAPTER_REVIEW -> StepKind.REVIEW_CHAPTER;
        };
    }

    private static DefinitionRef plan(Kind kind) {
        return switch (kind) {
            case SKILL_TRIAL -> new DefinitionRef("workflow", "skill-trial", "1");
            case DRAFTING -> new DefinitionRef("workflow", "article-drafting", "1");
            case REVIEW_AGENT -> new DefinitionRef("agent", "article-evidence-review", "1");
            case CHAPTER_REVIEW -> new DefinitionRef("workflow", "article-chapter-review", "1");
        };
    }

    private static DefinitionRef action(StepKind kind, Start intent) {
        String id = switch (kind) {
            case OUTLINE -> "outline";
            case DRAFT -> "draft-article";
            case COMPARE -> "compare";
            case VALIDATE, IDENTIFY_GAPS, SUGGEST, REVIEW_CHAPTER, REVIEW_SUMMARY -> "review";
            case TRIAL -> throw new IllegalArgumentException("Trial requires the Skill action");
        };
        return new DefinitionRef("action", id, intent.outputTokens() > STANDARD_OUTPUT_TOKENS ? "2" : "1");
    }

    private static String bounded(String value, int limit) {
        return value.substring(0, value.offsetByCodePoints(0, Math.min(limit, value.codePointCount(0, value.length()))));
    }

    private Mono<Run> require(ExecutionContext context, String id) {
        return store.run(ExecutionOwners.from(context), id).switchIfEmpty(Mono.error(() -> failure(ResultCodeEnum.AI_NOT_FOUND)));
    }

    private static Run sameIntent(Run run, String digest) {
        if (!run.intentHash().equals(digest)) {
            throw failure(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT);
        }
        return run;
    }

    private Mono<Run> save(Run previous, Run next, ExecutionContext context, String scope) {
        return mutate(context, scope, () -> update(previous, next, context));
    }

    private Mono<Run> update(Run previous, Run next, ExecutionContext context) {
        return store.updateRun(ExecutionOwners.from(context), next, previous.revision(), clock.instant())
                .flatMap(saved -> saved ? Mono.just(next) : require(context, previous.id()));
    }

    private <T> Mono<T> mutate(ExecutionContext context, String scope, Supplier<Mono<T>> work) {
        return store.required(() -> authorization.requireInReactiveTransaction(context, scope).then(Mono.defer(work)));
    }

    private boolean expired(Run run) {
        return !clock.instant().isBefore(run.deadline());
    }

    private boolean stepExpired(Run run) {
        return !clock.instant().isBefore(run.steps().getLast().deadline());
    }

    private static ExecutionContext stepContext(Run run, int index, Instant deadline, ExecutionContext context) {
        String key = stepKey(run, index);
        return new ExecutionContext(CanonicalJson.key("invocation", key), context.traceId(), context.authorization(),
                earlier(deadline, context.deadline()), null, run.intent().budgetRef(), run.releaseRef(), key);
    }

    private Instant stepDeadline(Run run, ExecutionContext context) {
        return earlier(earlier(run.deadline(), context.deadline()), clock.instant().plus(maxStepTimeout));
    }

    private static String stepKey(Run run, int index) {
        return CanonicalJson.key(run.id(), Integer.toString(index));
    }

    private static String runId(ExecutionContext context) {
        ContractChecks.id(context.idempotencyKey(), "idempotencyKey");
        return CanonicalJson.key("automation", CanonicalJson.digest(ExecutionOwners.from(context)), context.idempotencyKey());
    }

    private static List<Step> replaceLast(Run run, Step step) {
        List<Step> values = new ArrayList<>(run.steps());
        values.set(values.size() - 1, step);
        return values;
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private static AdmissionException failure(ResultCodeEnum code) {
        return new AdmissionException(code);
    }

    private record SkillInput(String guidance, List<ResourceVersionRef> references, DefinitionRef trialAction) {
    }
}
