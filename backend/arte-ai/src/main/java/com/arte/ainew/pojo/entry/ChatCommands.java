package com.arte.ainew.pojo.entry;

import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.reference.SourceRef;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.context.ContextRequest.HistoryMode;
import com.arte.ainew.pojo.context.ContextSnapshot;
import com.arte.ainew.pojo.context.ResourceSelection;
import com.arte.ainew.pojo.context.ResultSelection;
import com.arte.ainew.pojo.generation.GenerationOptions;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Public chat intent and receipts. Execution identities and effective settings are allocated on the server.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 19:12 ✾
 */
public final class ChatCommands {

    private ChatCommands() {
    }

    public enum Mode {INHERIT, NONE, OVERRIDE}

    public record Selection(Mode mode, List<DefinitionRef> values) {
        public Selection {
            Objects.requireNonNull(mode, "mode");
            values = ContractChecks.list(values == null ? List.of() : values, "selection", 0, ContractChecks.MAX_TOOLS);
            ContractChecks.require((mode == Mode.OVERRIDE) == !values.isEmpty(), "Selection does not match mode");
        }
    }

    public record Settings(DefinitionRef assistant, List<DefinitionRef> tools) {
        public Settings {
            if (assistant != null) assistant.requireType("chat-profile");
            tools = ContractChecks.list(tools == null ? List.of() : tools, "tools", 0, ContractChecks.MAX_TOOLS);
            tools.forEach(ref -> ref.requireType("binding"));
            ContractChecks.unique(tools.stream().map(DefinitionRef::id).toList(), "tool binding IDs");
        }

        private static Selection inheritIfAbsent(Selection selection) {
            return selection == null ? new Selection(Mode.INHERIT, List.of()) : selection;
        }

        public Settings apply(Selection assistantSelection, Selection toolSelection) {
            var a = inheritIfAbsent(assistantSelection);
            var t = inheritIfAbsent(toolSelection);
            ContractChecks.require(a.values().size() <= 1, "Select at most one assistant");
            return new Settings(switch (a.mode()) {
                case INHERIT -> assistant;
                case NONE -> null;
                case OVERRIDE -> a.values().getFirst();
            }, switch (t.mode()) {
                case INHERIT -> tools;
                case NONE -> List.of();
                case OVERRIDE -> t.values();
            });
        }
    }

    public record Defaults(long version, Settings settings) {
    }

    public record ApplyDefaults(long expectedVersion, Settings settings) {
        public ApplyDefaults {
            ContractChecks.range(expectedVersion, "defaults version", 0, Long.MAX_VALUE - 1);
            Objects.requireNonNull(settings, "settings");
        }
    }

    public record Intent(String conversationId, long conversationVersion, long defaultsVersion, String text,
                         DefinitionRef binding, DefinitionRef capability, String modelBudgetRef, long maxInputTokens,
                         GenerationOptions generation, int timeoutSeconds, Selection assistant, Selection tools,
                         ToolChatRunSnapshot.Limits toolLimits, List<Money> runBudgets,
                         Map<String, String> toolBudgetRefs,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ResourceSelection> resources,
                         @JsonInclude(JsonInclude.Include.NON_NULL) HistoryMode historyMode,
                         @JsonInclude(JsonInclude.Include.NON_NULL) ResultSelection rewriteSource,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean readOnlyTools) {
        public Intent(String conversationId, long conversationVersion, long defaultsVersion, String text,
                      DefinitionRef binding, DefinitionRef capability, String modelBudgetRef, long maxInputTokens,
                      GenerationOptions generation, int timeoutSeconds, Selection assistant, Selection tools,
                      ToolChatRunSnapshot.Limits toolLimits, List<Money> runBudgets, Map<String, String> toolBudgetRefs) {
            this(conversationId, conversationVersion, defaultsVersion, text, binding, capability, modelBudgetRef,
                    maxInputTokens, generation, timeoutSeconds, assistant, tools, toolLimits, runBudgets, toolBudgetRefs, List.of(), null, null, null);
        }

        public Intent(String conversationId, long conversationVersion, long defaultsVersion, String text,
                      DefinitionRef binding, DefinitionRef capability, String modelBudgetRef, long maxInputTokens,
                      GenerationOptions generation, int timeoutSeconds, Selection assistant, Selection tools,
                      ToolChatRunSnapshot.Limits toolLimits, List<Money> runBudgets, Map<String, String> toolBudgetRefs,
                      List<ResourceSelection> resources, HistoryMode historyMode, ResultSelection rewriteSource) {
            this(conversationId, conversationVersion, defaultsVersion, text, binding, capability, modelBudgetRef,
                    maxInputTokens, generation, timeoutSeconds, assistant, tools, toolLimits, runBudgets,
                    toolBudgetRefs, resources, historyMode, rewriteSource, null);
        }

        public Intent {
            ContractChecks.id(conversationId, "conversationId");
            ContractChecks.range(conversationVersion, "conversation version", 0, Long.MAX_VALUE - 1);
            ContractChecks.range(defaultsVersion, "defaults version", 0, Long.MAX_VALUE - 1);
            ContractChecks.text(text, "text", ContractChecks.MAX_TEXT_CHARS);
            Objects.requireNonNull(binding, "binding").requireType("binding");
            Objects.requireNonNull(capability, "capability").requireType("capability");
            ContractChecks.id(modelBudgetRef, "modelBudgetRef");
            ContractChecks.range(maxInputTokens, "maxInputTokens", 1, 10_000_000);
            ContractChecks.range(timeoutSeconds, "timeoutSeconds", 1, 3600);
            Objects.requireNonNull(generation, "generation");
            readOnlyTools = Boolean.TRUE.equals(readOnlyTools) ? Boolean.TRUE : null;
            runBudgets = ContractChecks.list(runBudgets == null ? List.of() : runBudgets, "runBudgets", 0, 8);
            ContractChecks.require(rewriteSource == null || rewriteSource.query().conversationId().equals(conversationId),
                    "Rewrite source must belong to the same conversation");
            resources = ContractChecks.list(resources == null ? List.of() : resources, "resources", 0, 16);
            ContractChecks.unique(resources, "resources");
            toolBudgetRefs = toolBudgetRefs == null ? Map.of() : Map.copyOf(toolBudgetRefs);
            ContractChecks.require(toolBudgetRefs.size() <= ContractChecks.MAX_TOOLS, "Too many tool budgets");
            toolBudgetRefs.forEach((id, ref) -> {
                ContractChecks.id(id, "tool binding");
                ContractChecks.id(ref, "tool budget");
            });
        }
    }

    public record Plan(Intent intent, Settings settings, AcceptedExecution.Kind kind, String inputDigest,
                       String configurationDigest, List<Money> fees, List<String> accountRefs, long inputTokens,
                       String reusableScopeDigest, List<String> historyTurnIds, Materials materials) {
    }

    public record Materials(List<ResourceVersionRef> resolved, List<SourceRef> included,
                            List<ContextSnapshot.Truncation> truncations,
                            List<MaterialCoverage> coverage,
                            HistoryMode historyMode, int excludedHistory, boolean historyEvidenceIncomplete,
                            ResultSelection rewriteSource) {
    }

    public record MaterialCoverage(ResourceVersionRef reference, String citationId, long includedCharacters,
                                   long omittedCharacters, String previewText) {
    }

    public enum Confirmation {ONCE, REMEMBER, REUSE}

    public record ConfirmedScope(long version, String scopeDigest, Settings effective, DefinitionRef binding,
                                 List<Money> fees, List<String> accountRefs, Instant grantedAt) {
        public boolean matches(Plan plan) {
            return scopeDigest.equals(plan.reusableScopeDigest())
                    && plan.fees().stream().allMatch(fee -> fees.stream().anyMatch(allowed ->
                    allowed.currency().equals(fee.currency()) && allowed.amount().compareTo(fee.amount()) >= 0));
        }
    }

    public record Ticket(String ownerKey, Plan plan, Instant expiresAt, long scopeVersion) {
    }

    public record Preview(String confirmation, Settings effective, AcceptedExecution.Kind kind, List<Money> fees,
                          List<String> accountRefs, long inputTokens, long maxInputTokens, int maxOutputTokens,
                          Instant expiresAt, boolean canRemember, boolean canReuse, List<String> historyTurnIds,
                          Materials materials) {
    }

    /** 服务端在准备输入前分配，只有发送登记成功后才作为耐久调用的身份。 */
    public record RegistrationIds(String executionId, String turnId, String downstreamKey) {
        public static RegistrationIds fresh() {
            return new RegistrationIds(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    CanonicalJson.key("public-chat-admission-v1", UUID.randomUUID().toString()));
        }

        public boolean matches(Registered registered) {
            return executionId.equals(registered.executionId()) && turnId.equals(registered.turnId())
                    && downstreamKey.equals(registered.downstreamKey());
        }
    }

    public record Registered(String conversationId, AcceptedExecution.Kind kind, Plan plan, String requestDigest,
                             String executionId, String turnId, String downstreamKey, String releaseRef,
                             Instant deadline) {
        public Registered withoutInput() {
            return new Registered(conversationId, kind, null, requestDigest, executionId, turnId, downstreamKey, releaseRef, deadline);
        }
    }

    public enum State {PENDING, ACCEPTED, NOT_ACCEPTED}

    public record Status(String conversationId, String operationKey, State state, Instant deadline,
                         AcceptedExecution.Kind kind, String executionId, String turnId, Instant acceptedAt,
                         String reason) {
    }

    /**
     * 聊天发送的固定登记和当前回执，供事务受理与重放读取。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 04:50 ✾
     */
    public record CommandRecord(Registered command, Status status) {
        public static CommandRecord from(Registered command, String operation, State state, Long acceptedMillis, String reason) {
            return new CommandRecord(command, new Status(command.conversationId(), operation, state, command.deadline(), command.kind(),
                    acceptedMillis == null ? null : command.executionId(), acceptedMillis == null ? null : command.turnId(),
                    acceptedMillis == null ? null : Instant.ofEpochMilli(acceptedMillis), reason));
        }
    }
}
