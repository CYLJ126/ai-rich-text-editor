package com.arte.ai.pojo.automation;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.budget.Money;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 固定版本与运行检查点
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
public final class Automation {
    public static final int STANDARD_OUTPUT_TOKENS = 512;
    public static final int WRITING_OUTPUT_TOKENS = 4096;
    public static final int WRITING_OUTPUT_LEDGER_BYTES = 64 * 1024;
    // 校验步骤会接收最多两段已完成的起草输出和本步要求。
    public static final int WRITING_INSTRUCTION_CHARS = 2 * WRITING_OUTPUT_LEDGER_BYTES + 4096;

    private Automation() {
    }

    public enum Kind {SKILL_TRIAL, DRAFTING, REVIEW_AGENT, CHAPTER_REVIEW}

    public enum State {READY, ADMITTING, RUNNING, WAITING_CONFIRMATION, UNKNOWN, COMPLETED, STOPPED, FAILED}

    public enum StepKind {TRIAL, OUTLINE, DRAFT, VALIDATE, IDENTIFY_GAPS, COMPARE, SUGGEST, REVIEW_CHAPTER, REVIEW_SUMMARY}

    public record Start(Kind kind, DefinitionRef skill, ResourceVersionRef target, List<ResourceVersionRef> sources,
                        DefinitionRef capability, DefinitionRef binding, String budgetRef, Money maxCost,
                        long inputTokens, int outputTokens, int maxSteps, int maxSources, int timeoutSeconds,
                        String instruction, String draftInstruction) {
        public Start {
            Objects.requireNonNull(kind);
            if (skill != null) {
                skill.requireType("skill");
            }
            ContractChecks.require(kind != Kind.SKILL_TRIAL || skill != null, "Trial requires a fixed Skill version");
            WritingSkill.fixed(target);
            sources = ContractChecks.list(sources, "sources", 0, kind == Kind.CHAPTER_REVIEW ? 24 : 8);
            sources.forEach(WritingSkill::fixed);
            ContractChecks.unique(sources, "sources");
            Objects.requireNonNull(capability).requireType("capability");
            Objects.requireNonNull(binding).requireType("binding");
            ContractChecks.id(budgetRef, "budgetRef");
            Objects.requireNonNull(maxCost);
            ContractChecks.range(inputTokens, "inputTokens", 1, 1_000_000);
            ContractChecks.range(outputTokens, "outputTokens", 1,
                    kind == Kind.DRAFTING || kind == Kind.CHAPTER_REVIEW ? WRITING_OUTPUT_TOKENS : STANDARD_OUTPUT_TOKENS);
            int stepLimit = switch (kind) {
                case DRAFTING -> 4;
                case CHAPTER_REVIEW -> 25;
                default -> 3;
            };
            ContractChecks.range(maxSteps, "maxSteps", 1, stepLimit);
            ContractChecks.range(maxSources, "maxSources", 1, kind == Kind.CHAPTER_REVIEW ? 24 : 8);
            ContractChecks.range(timeoutSeconds, "timeoutSeconds", 15, 3600);
            instruction = instruction == null ? "" : instruction.strip();
            draftInstruction = draftInstruction == null ? "" : draftInstruction.strip();
            ContractChecks.require(instruction.length() <= 400 && sources.size() <= maxSources, "Task input exceeds its bounds");
            ContractChecks.require(draftInstruction.length() <= 200 && (kind == Kind.DRAFTING || draftInstruction.isEmpty()),
                    "Draft instruction is available only for drafting");
            ContractChecks.require(kind != Kind.DRAFTING || maxSteps >= 3, "Drafting requires an outline, a draft and validation");
            if (kind == Kind.CHAPTER_REVIEW) {
                ContractChecks.require(skill == null && target.draftId() == null && !sources.isEmpty() && maxSteps == sources.size() + 1
                        && sources.stream().allMatch(source -> source.resourceId().equals(target.resourceId())
                        && source.resourceType().equals(target.resourceType()) && source.version().equals(target.version())
                        && source.draftId() == null && source.contentDigest().equals(target.contentDigest()) && source.rangeRef() != null),
                        "Chapter review requires ordered ranges of one formal revision and a summary step");
            }
        }

        public Start reviseDraft(String instruction, Money newLimit, int timeout) {
            return new Start(kind, skill, target, sources, capability, binding, budgetRef, newLimit,
                    inputTokens, outputTokens, maxSteps, maxSources, timeout, this.instruction, instruction);
        }
    }

    public record Step(StepKind kind, Instant deadline, String requestDigest, String invocationId, String outputDigest,
                       String resultId) {
    }

    public record Run(String id, String intentHash, long revision, Start intent, Instant deadline, State state,
                      List<Step> steps, StepKind next, String reason, Money perStep, DefinitionRef rate,
                      String skillDigest,
                      String reusedOutlineFrom, DefinitionRef plan, String releaseRef) {
        public Run {
            steps = List.copyOf(steps);
            Objects.requireNonNull(plan);
        }

        public Run change(State nextState, List<Step> nextSteps, StepKind nextStep, String nextReason) {
            return new Run(id, intentHash, revision + 1, intent, deadline, nextState, nextSteps, nextStep, nextReason,
                    perStep, rate, skillDigest, reusedOutlineFrom, plan, releaseRef);
        }
    }

    public record Redraft(String id, long revision, String draftInstruction, Money maxCost, int timeoutSeconds) {
        public Redraft {
            ContractChecks.digest(id, "runId");
            ContractChecks.range(revision, "revision", 0, 1000);
            ContractChecks.range(timeoutSeconds, "timeoutSeconds", 15, 3600);
            Objects.requireNonNull(maxCost);
        }
    }

    public record Advance(String id, long revision, String confirmOutputDigest) {
        public Advance {
            ContractChecks.digest(id, "id");
            ContractChecks.range(revision, "revision", 0, 1000);
            if (confirmOutputDigest != null) {
                ContractChecks.digest(confirmOutputDigest, "confirmOutputDigest");
            }
        }
    }

    public record Output(String invocationId, String resultId, String digest, String text,
                         List<ResourceVersionRef> sources) {
        public Output {
            sources = List.copyOf(sources);
        }
    }

    public record StepFee(int step, String state, Money charge) {
    }

    public record ReviewFees(Money confirmedTotal, List<StepFee> steps) {
        public ReviewFees {
            steps = List.copyOf(steps);
        }
    }
}
