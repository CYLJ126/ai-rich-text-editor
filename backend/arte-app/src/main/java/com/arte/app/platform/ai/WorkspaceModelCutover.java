package com.arte.app.platform.ai;

import com.arte.ai.pojo.model.ModelSelection;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

public final class WorkspaceModelCutover {
    private WorkspaceModelCutover() {
    }

    public enum State { FROZEN, SWITCHED, ROLLED_BACK, RETIRED }

    public enum BudgetTreatment {
        CONTINUE_EXACT_RATE,
        APPROVED_NEW_PERIOD
    }

    public record Replacement(ModelSelection source, ModelSelection target, BudgetTreatment budgetTreatment) {
        public Replacement {
            Objects.requireNonNull(source);
            Objects.requireNonNull(target);
            Objects.requireNonNull(budgetTreatment);
            PlatformChecks.require(!source.equals(target), "Select distinct publication versions");
        }
    }

    public record Plan(Scope scope, long expectedVersion, long workspaceVersion, long configurationVersion, long ruleVersion, long capVersion,
                       String approvalReference, List<Replacement> replacements) {
        public Plan {
            Objects.requireNonNull(scope);
            PlatformChecks.version(expectedVersion, "expectedVersion");
            PlatformChecks.version(workspaceVersion, "workspaceVersion");
            PlatformChecks.version(configurationVersion, "configurationVersion");
            PlatformChecks.version(ruleVersion, "ruleVersion");
            PlatformChecks.version(capVersion, "capVersion");
            PlatformChecks.id(approvalReference, "approvalReference");
            replacements = List.copyOf(replacements);
            if (replacements.isEmpty() || replacements.size() > 100
                    || replacements.stream().map(Replacement::source).distinct().count() != replacements.size()) {
                throw new IllegalArgumentException("Invalid model replacement list");
            }
        }

        List<ModelSelection> replace(List<ModelSelection> selections) {
            var replacementsBySource = replacements.stream().collect(Collectors.toMap(Replacement::source, Replacement::target));
            if (!selections.containsAll(replacementsBySource.keySet())) {
                throw new IllegalArgumentException("Source publications are not the current workspace selection");
            }
            return selections.stream().map(model -> replacementsBySource.getOrDefault(model, model)).toList();
        }

        Set<DefinitionRef> sources() {
            return replacements.stream().map(item -> item.source().binding()).collect(Collectors.toUnmodifiableSet());
        }

        Set<DefinitionRef> targets() {
            return replacements.stream().map(item -> item.target().binding()).collect(Collectors.toUnmodifiableSet());
        }
    }

    public record View(Plan plan, State state, long version, List<ModelSelection> before, List<ModelSelection> after,
                       long workspaceVersion, long configurationVersion) {
        public View {
            Objects.requireNonNull(plan);
            Objects.requireNonNull(state);
            before = List.copyOf(before);
            after = List.copyOf(after);
            PlatformChecks.require(plan.replace(before).equals(after), "Invalid cutover selection snapshot");
            PlatformChecks.require(version > 0, "Invalid cutover version");
        }

        public boolean denies(DefinitionRef binding) {
            return state != State.ROLLED_BACK && plan.sources().contains(binding);
        }

        public boolean deniesLegacy(DefinitionRef binding) {
            return state == State.RETIRED || denies(binding);
        }
    }

    public record AccessDelta(ModelSelection source, ModelSelection target, List<String> lostSubjects, List<String> addedSubjects) {
        boolean differs() {
            return !lostSubjects.isEmpty() || !addedSubjects.isEmpty();
        }
    }

    public record Preview(Plan plan, List<ModelSelection> before, List<ModelSelection> after, boolean inFlight,
                          List<AccessDelta> accessChanges) {
    }
}
