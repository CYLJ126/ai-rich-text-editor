package com.arte.ainew.pojo.automation;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 无脚本 Skill 的固定版本、声明和试用凭据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
public final class WritingSkill {

    private WritingSkill() {
    }

    public enum State {DRAFT, VERIFIED, PUBLISHED, DISABLED}

    public record Draft(String skillId, long expectedVersion, String name, String purpose, String instructions,
                        List<String> examples, List<ResourceVersionRef> resources,
                        DefinitionRef action, DefinitionRef capability, DefinitionRef binding,
                        String trialExpectation) {
        public Draft {
            ContractChecks.id(skillId, "skillId");
            ContractChecks.range(expectedVersion, "expectedVersion", 0, 999_999);
            name = text(name, 100, "name");
            purpose = text(purpose, 200, "purpose");
            instructions = text(instructions, 800, "instructions");
            examples = ContractChecks.list(examples, "examples", 0, 3).stream()
                    .map(value -> text(value, 200, "example")).toList();
            resources = ContractChecks.list(resources, "resources", 0, 4);
            resources.forEach(WritingSkill::fixed);
            Objects.requireNonNull(action).requireType("action");
            Objects.requireNonNull(capability).requireType("capability");
            Objects.requireNonNull(binding).requireType("binding");
            trialExpectation = text(trialExpectation, 300, "trialExpectation");
        }

        public String guidance() {
            return "写作规范\n" + instructions + (examples.isEmpty() ? "" : "\n示例\n" + String.join("\n", examples));
        }
    }

    public record Version(DefinitionRef reference, Draft draft, State state, String trialRunId, Instant updatedAt) {
    }

    public record Transition(DefinitionRef reference, State expected, State next, String trialRunId) {
        public Transition {
            Objects.requireNonNull(reference).requireType("skill");
            Objects.requireNonNull(expected);
            Objects.requireNonNull(next);
            if (next == State.VERIFIED) {
                ContractChecks.id(trialRunId, "trialRunId");
            } else {
                ContractChecks.require(trialRunId == null, "Trial reference is only accepted during verification");
            }
        }
    }

    public static ResourceVersionRef fixed(ResourceVersionRef value) {
        ContractChecks.require(value.version() != null && value.draftId() == null && value.contentDigest() != null,
                "Resource requires an immutable version and content digest");
        return value;
    }

    public static long versionNumber(DefinitionRef reference) {
        reference.requireType("skill");
        if (!reference.version().matches("[1-9][0-9]{0,5}")) {
            throw new IllegalArgumentException("Invalid Skill version");
        }
        return Long.parseLong(reference.version());
    }

    private static String text(String value, int length, String name) {
        String cleaned = Objects.requireNonNull(value, name).strip();
        ContractChecks.require(!cleaned.isEmpty() && cleaned.length() <= length, "Invalid " + name);
        return cleaned;
    }
}
