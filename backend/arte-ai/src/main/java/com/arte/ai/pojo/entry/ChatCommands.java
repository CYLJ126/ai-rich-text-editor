package com.arte.ai.pojo.entry;

import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.context.ContextRequest.HistoryMode;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.ai.pojo.context.ResultSelection;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.media.MediaRequest;
import com.arte.ai.pojo.tool.ToolChatRunSnapshot;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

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

    /**
     * 用户输入内容，图片只接受有版本的草稿标识。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 13:00 ✾
     */
    public record Content(String type, String text, ImageSource source) {
        public Content {
            if ("TEXT".equals(type) && source == null) {
                ContractChecks.text(text, "text", ContractChecks.MAX_TEXT_CHARS);
            } else if (!"IMAGE".equals(type) || text != null || source == null) {
                throw new IllegalArgumentException("Invalid chat content");
            }
        }
    }

    /**
     * 客户端选择的在本会话上传的图片版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 13:00 ✾
     */
    public record ImageSource(String kind, @JsonInclude(JsonInclude.Include.NON_NULL) String draftId, long version,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String artifactId,
                              @JsonInclude(JsonInclude.Include.NON_DEFAULT) @JsonSetter(nulls = Nulls.AS_EMPTY)
                              boolean allowConversion) {
        public ImageSource(String kind, String draftId, long version) {
            this(kind, draftId, version, null, false);
        }

        public String imageId() {
            return artifactId == null ? draftId : artifactId;
        }

        public ImageSource {
            if ("DRAFT".equals(kind)) {
                ContractChecks.require(artifactId == null && !allowConversion, "Draft cannot name a generated image");
                ContractChecks.id(draftId, "draftId");
            } else {
                ContractChecks.require("GENERATED".equals(kind) && draftId == null, "Invalid generated image source");
                ContractChecks.id(artifactId, "artifactId");
            }
            ContractChecks.range(version, "version", 1, Long.MAX_VALUE);
        }
    }

    public record Intent(String conversationId, long conversationVersion, long defaultsVersion, String text,
                         DefinitionRef binding, DefinitionRef capability, String modelBudgetRef,
                         @JsonSetter(nulls = Nulls.AS_EMPTY) long maxInputTokens,
                         GenerationOptions generation, @JsonSetter(nulls = Nulls.AS_EMPTY) int timeoutSeconds,
                         Selection assistant, Selection tools,
                         ToolChatRunSnapshot.Limits toolLimits, List<Money> runBudgets,
                         Map<String, String> toolBudgetRefs,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ResourceSelection> resources,
                         @JsonInclude(JsonInclude.Include.NON_NULL) HistoryMode historyMode,
                         @JsonInclude(JsonInclude.Include.NON_NULL) ResultSelection rewriteSource,
                         @JsonInclude(JsonInclude.Include.NON_NULL) Boolean readOnlyTools,
                         @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Content> content,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String mode,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String prompt,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String size,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String quality,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String outputFormat,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String originalInvocationId) {
        public Intent(String conversationId, long conversationVersion, long defaultsVersion, String text,
                      DefinitionRef binding, DefinitionRef capability, String modelBudgetRef, long maxInputTokens,
                      GenerationOptions generation, int timeoutSeconds, Selection assistant, Selection tools,
                      ToolChatRunSnapshot.Limits toolLimits, List<Money> runBudgets, Map<String, String> toolBudgetRefs,
                      List<ResourceSelection> resources, HistoryMode historyMode, ResultSelection rewriteSource, Boolean readOnlyTools,
                      List<Content> content, String mode, String prompt, String size, String quality, String outputFormat) {
            this(conversationId, conversationVersion, defaultsVersion, text, binding, capability, modelBudgetRef, maxInputTokens,
                    generation, timeoutSeconds, assistant, tools, toolLimits, runBudgets, toolBudgetRefs, resources, historyMode,
                    rewriteSource, readOnlyTools, content, mode, prompt, size, quality, outputFormat, null);
        }

        public Intent(String conversationId, long conversationVersion, long defaultsVersion, String text,
                      DefinitionRef binding, DefinitionRef capability, String modelBudgetRef, long maxInputTokens,
                      GenerationOptions generation, int timeoutSeconds, Selection assistant, Selection tools,
                      ToolChatRunSnapshot.Limits toolLimits, List<Money> runBudgets, Map<String, String> toolBudgetRefs,
                      List<ResourceSelection> resources, HistoryMode historyMode, ResultSelection rewriteSource, Boolean readOnlyTools,
                      List<Content> content) {
            this(conversationId, conversationVersion, defaultsVersion, text, binding, capability, modelBudgetRef, maxInputTokens,
                    generation, timeoutSeconds, assistant, tools, toolLimits, runBudgets, toolBudgetRefs, resources, historyMode,
                    rewriteSource, readOnlyTools, content, null, null, null, null, null);
        }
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

        public Intent(String conversationId, long conversationVersion, long defaultsVersion, String text,
                      DefinitionRef binding, DefinitionRef capability, String modelBudgetRef, long maxInputTokens,
                      GenerationOptions generation, int timeoutSeconds, Selection assistant, Selection tools,
                      ToolChatRunSnapshot.Limits toolLimits, List<Money> runBudgets, Map<String, String> toolBudgetRefs,
                      List<ResourceSelection> resources, HistoryMode historyMode, ResultSelection rewriteSource, Boolean readOnlyTools) {
            this(conversationId, conversationVersion, defaultsVersion, text, binding, capability, modelBudgetRef,
                    maxInputTokens, generation, timeoutSeconds, assistant, tools, toolLimits, runBudgets, toolBudgetRefs,
                    resources, historyMode, rewriteSource, readOnlyTools, List.of());
        }

        public boolean hasImages() {
            return content.stream().anyMatch(part -> part.source() != null);
        }

        public boolean imageGeneration() {
            return "IMAGE_GENERATION".equals(mode) || regeneratesImage();
        }

        public boolean regeneratesImage() {
            return "REGENERATE".equals(mode);
        }

        public MediaRequest mediaRequest() {
            return new MediaRequest(MediaRequest.MediaKind.IMAGE, prompt, List.of(), new MediaRequest.ImageOptions(size, quality, outputFormat));
        }

        public Intent {
            ContractChecks.id(conversationId, "conversationId");
            ContractChecks.range(conversationVersion, "conversation version", 0, Long.MAX_VALUE - 1);
            ContractChecks.range(defaultsVersion, "defaults version", 0, Long.MAX_VALUE - 1);
            content = ContractChecks.list(content == null ? List.of() : content, "content", 0, ContractChecks.MAX_PARTS);
            resources = ContractChecks.list(resources == null ? List.of() : resources, "resources", 0, 16);
            List<ResourceSelection> documents = resources.stream()
                    .filter(resource -> ResourceSelection.CHAT_DOCUMENT.equals(resource.resourceType())).toList();
            boolean regenerate = "REGENERATE".equals(mode);
            boolean media = "IMAGE_GENERATION".equals(mode) || regenerate;
            if (media) {
                if (regenerate) {
                    ContractChecks.id(originalInvocationId, "originalInvocationId");
                    ContractChecks.require(prompt == null && size == null && quality == null && outputFormat == null
                            && binding == null && capability == null && modelBudgetRef == null, "Regeneration uses the fixed original image request");
                } else {
                    ContractChecks.require(originalInvocationId == null, "Only regeneration accepts an original invocation");
                    new MediaRequest(MediaRequest.MediaKind.IMAGE, prompt, List.of(), new MediaRequest.ImageOptions(size, quality, outputFormat));
                }
                ContractChecks.require(text == null && content.isEmpty() && generation == null && maxInputTokens == 0 && timeoutSeconds == 0
                                && assistant == null && tools == null && toolLimits == null && historyMode == null && rewriteSource == null
                                && readOnlyTools == null && resources.isEmpty()
                                && (runBudgets == null || runBudgets.isEmpty()) && (toolBudgetRefs == null || toolBudgetRefs.isEmpty()),
                        "Image generation accepts only a prompt and approved image parameters");
            } else if (content.isEmpty()) {
                if ((text == null || text.isBlank()) && !documents.isEmpty()) {
                    text = "请简要概述本轮附件的内容。";
                }
                ContractChecks.text(text, "text", ContractChecks.MAX_TEXT_CHARS);
            } else {
                ContractChecks.require(text == null, "Specify either text or content");
                List<String> drafts = content.stream().filter(part -> part.source() != null).map(part -> part.source().imageId()).toList();
                ContractChecks.require(drafts.size() <= 4, "Too many uploaded images");
                ContractChecks.unique(drafts, "draftIds");
            }
            if (!regenerate) {
                Objects.requireNonNull(binding, "binding").requireType("binding");
                Objects.requireNonNull(capability, "capability").requireType("capability");
                ContractChecks.id(modelBudgetRef, "modelBudgetRef");
            }
            if (!media) {
                ContractChecks.require(mode == null && prompt == null && size == null && quality == null && outputFormat == null && originalInvocationId == null,
                        "Unknown image generation mode");
                ContractChecks.range(maxInputTokens, "maxInputTokens", 1, 10_000_000);
                ContractChecks.range(timeoutSeconds, "timeoutSeconds", 1, 3600);
                Objects.requireNonNull(generation, "generation");
            }
            readOnlyTools = Boolean.TRUE.equals(readOnlyTools) ? Boolean.TRUE : null;
            runBudgets = ContractChecks.list(runBudgets == null ? List.of() : runBudgets, "runBudgets", 0, 8);
            ContractChecks.require(rewriteSource == null || rewriteSource.query().conversationId().equals(conversationId),
                    "Rewrite source must belong to the same conversation");
            ContractChecks.require(documents.size() <= 2 && documents.stream().allMatch(resource ->
                    conversationId.equals(resource.rangeRef()) && resource.draftId() == null && resource.draftRevision() == null),
                    "Invalid conversation document selection");
            ContractChecks.unique(documents.stream().map(ResourceSelection::resourceId).toList(), "chatDocumentIds");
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
                          Materials materials, boolean requiresImageConfirmation,
                          @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean requiresDocumentConfirmation,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Integer mediaExecutionSeconds) {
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
                             Instant deadline,
                             @JsonInclude(JsonInclude.Include.NON_NULL) List<ResourceVersionRef> submittedArticles) {
        public Registered(String conversationId, AcceptedExecution.Kind kind, Plan plan, String requestDigest,
                          String executionId, String turnId, String downstreamKey, String releaseRef, Instant deadline) {
            this(conversationId, kind, plan, requestDigest, executionId, turnId, downstreamKey, releaseRef, deadline, null);
        }

        public Registered withoutInput() {
            return new Registered(conversationId, kind, null, requestDigest, executionId, turnId, downstreamKey, releaseRef, deadline);
        }

        public Registered acceptedWithoutInput() {
            var articles = plan == null || plan.materials() == null ? submittedArticles : plan.materials().resolved().stream()
                    .filter(ref -> "article".equals(ref.resourceType())).toList();
            return new Registered(conversationId, kind, null, requestDigest, executionId, turnId, downstreamKey, releaseRef, deadline, articles);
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
