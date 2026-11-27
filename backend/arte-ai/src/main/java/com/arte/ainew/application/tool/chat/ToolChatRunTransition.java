package com.arte.ainew.application.tool.chat;

import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.generation.ProviderContinuationRef;
import com.arte.ainew.pojo.tool.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.IDEMPOTENCY_CONFLICT;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.INVALID_STATE;
import static com.arte.ainew.pojo.tool.ToolChatRun.Phase.*;

/**
 * 校验工具 Run 轮次、检查点和子操作计划，并生成下一版状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 06:28 ✾
 */
public final class ToolChatRunTransition {

    private ToolChatRunTransition() {
    }

    public static StoreOutcome<ToolChatCommands.Receipt> plan(ToolChatCommands.Advance command, ToolChatRunSnapshot snapshot,
                                                              ToolChatRun run, List<ToolChatStep> previousSteps, Instant now,
                                                              ToolSchemaValidator schemas) {
        try {
            return StoreOutcome.applied(transition(command, snapshot, run, previousSteps, now, schemas));
        } catch (Rejected rejected) {
            return StoreOutcome.rejected(rejected.code);
        }
    }

    private static ToolChatCommands.Receipt transition(ToolChatCommands.Advance command, ToolChatRunSnapshot snapshot, ToolChatRun run,
                                                        List<ToolChatStep> previousSteps, Instant now, ToolSchemaValidator schemas) {
        var plans = prepareSteps(command, snapshot, run, previousSteps, now, schemas);
        var children = !plans.isEmpty() ? plans.stream().map(ToolChatStep::childExecutionId).toList()
                : command.phase() == READY_MODEL || command.phase() == FINISHED ? List.<String>of() : run.checkpoint().children();
        var checkpoint = new ToolChatRun.Checkpoint(command.roundIndex(), command.phase(), children);
        var active = new ArrayList<>(previousSteps);
        active.addAll(plans);
        for (var child : children) {
            var step = active.stream().filter(s -> s.childExecutionId().equals(child)).findFirst().orElseThrow(() -> new IllegalStateException("Checkpoint child is missing"));
            require(step.roundIndex() == checkpoint.roundIndex(), INVALID_STATE);
            require(command.phase() != WAITING_MODEL || step.input() instanceof ToolChatStep.Model, INVALID_STATE);
            require(command.phase() != WAITING_TOOLS && command.phase() != WAITING_APPROVAL || step.input() instanceof ToolChatStep.Tool, INVALID_STATE);
        }
        int models = run.modelSteps() + (int) plans.stream().filter(p -> p.input() instanceof ToolChatStep.Model).count();
        int tools = run.toolSteps() + (int) plans.stream().filter(p -> p.input() instanceof ToolChatStep.Tool).count();
        require(models <= snapshot.limits().maxModelRounds() && tools <= snapshot.limits().maxToolCalls(), INVALID_STATE);
        require(command.roundIndex() < snapshot.limits().maxModelRounds(), INVALID_STATE);
        var next = new ToolChatRun(run.runId(), run.owner(), command.state(), Math.incrementExact(run.version()), checkpoint, models, tools,
                command.result(), command.error(), run.acceptedAt(), now.isBefore(run.updatedAt()) ? run.updatedAt() : now);
        return new ToolChatCommands.Receipt(next, plans);
    }

    private static List<ToolChatStep> prepareSteps(ToolChatCommands.Advance command, ToolChatRunSnapshot snapshot, ToolChatRun run,
                                            List<ToolChatStep> previous, Instant time, ToolSchemaValidator schemas) {
        var phase = run.checkpoint().phase();
        int round = run.checkpoint().roundIndex();
        if (command.phase() == FINISHED) {
            require(command.plans().isEmpty() && command.roundIndex() == round, INVALID_STATE);
            require(command.state() != ToolChatRun.State.SUCCEEDED || phase == WAITING_MODEL, INVALID_STATE);
            return List.of();
        }
        if (command.phase() == READY_MODEL) {
            require((phase == WAITING_TOOLS || phase == RECONCILING) && command.roundIndex() == round + 1 && command.plans().isEmpty(), INVALID_STATE);
            return List.of();
        }
        if (command.plans().isEmpty()) {
            require(command.roundIndex() == round && (command.phase() == phase || command.phase() == RECONCILING
                    || phase == WAITING_TOOLS && command.phase() == WAITING_APPROVAL || phase == WAITING_APPROVAL && command.phase() == WAITING_TOOLS
                    || phase == RECONCILING && (command.phase() == WAITING_MODEL || command.phase() == WAITING_TOOLS)), INVALID_STATE);
            return List.of();
        }
        require(command.roundIndex() == round, INVALID_STATE);
        require(phase == READY_MODEL && command.phase() == WAITING_MODEL && command.plans().size() == 1
                && command.plans().getFirst().input() instanceof ToolChatStep.Model
                || phase == WAITING_MODEL && command.phase() == WAITING_TOOLS && command.plans().stream().allMatch(p -> p.input() instanceof ToolChatStep.Tool), INVALID_STATE);
        var added = new ArrayList<ToolChatStep>();
        boolean thinking = snapshot.generation().thinkingEffort() != null;
        var expectedContinuations = thinking && phase == READY_MODEL
                ? continuationHistory(previous, round) : List.<ProviderContinuationRef>of();
        ProviderContinuationRef currentContinuation = null;
        var ids = new HashSet<String>();
        var callIds = new HashSet<String>();
        previous.forEach(p -> {
            ids.add(p.childExecutionId());
            if (p.input() instanceof ToolChatStep.Tool t) callIds.add(t.call().callId());
        });
        for (var plan : command.plans()) {
            require(plan.roundIndex() == round, INVALID_STATE);
            var step = ToolChatStep.planned(run.runId(), plan, time);
            require(ids.add(step.childExecutionId()), IDEMPOTENCY_CONFLICT);
            if (plan.input() instanceof ToolChatStep.Model model) {
                require(model.context().modelBinding().equals(snapshot.model().definition()) && model.context().expiresAt().isAfter(time)
                        && (round != 0 || model.context().equals(snapshot.initialContext()))
                        && model.continuations().equals(expectedContinuations), INVALID_STATE);
            } else if (plan.input() instanceof ToolChatStep.Tool tool) {
                require(callIds.add(tool.call().callId()), IDEMPOTENCY_CONFLICT);
                var ref = tool.modelContinuation();
                require(thinking == (ref != null), INVALID_STATE);
                if (ref != null) {
                    require(ref.invocationId().equals(run.checkpoint().children().getFirst())
                            && ref.equals(ProviderContinuationRef.of(ref.route(), ref.invocationId(), ref.attemptId()))
                            && (currentContinuation == null || currentContinuation.equals(ref)), INVALID_STATE);
                    currentContinuation = ref;
                }
                ToolSetSnapshot.Entry entry;
                try {
                    entry = snapshot.tools().tool(tool.call().tool());
                } catch (IllegalArgumentException missing) {
                    throw new Rejected(INVALID_STATE);
                }
                require(schemas.compile(entry.inputSchema().definition(), entry.inputSchema().document(), ToolSchemaValidator.Purpose.INPUT)
                        .validate(tool.call().arguments(), entry.policy().maxInputBytes()).valid(), INVALID_STATE);
            }
            added.add(step);
        }
        return List.copyOf(added);
    }

    private static List<ProviderContinuationRef> continuationHistory(List<ToolChatStep> steps, int round) {
        var result = new ArrayList<ProviderContinuationRef>();
        for (int index = 0; index < round; index++) {
            int expected = index;
            var refs = steps.stream().filter(step -> step.roundIndex() == expected && step.input() instanceof ToolChatStep.Tool)
                    .map(step -> ((ToolChatStep.Tool) step.input()).modelContinuation()).distinct().toList();
            require(refs.size() == 1 && refs.getFirst() != null, INVALID_STATE);
            result.add(refs.getFirst());
        }
        return List.copyOf(result);
    }

    private static void require(boolean valid, StoreOutcome.Code code) {
        if (!valid) throw new Rejected(code);
    }

    /**
     * 检查点计划被领域规则拒绝的原因。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 06:28 ✾
     */
    private static final class Rejected extends RuntimeException {
        private final StoreOutcome.Code code;

        private Rejected(StoreOutcome.Code code) {
            super(code.name());
            this.code = code;
        }
    }
}
