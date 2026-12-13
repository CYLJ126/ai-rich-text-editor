package com.arte.ai.api.entry;

import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.reference.ResourceVersionRef;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 可信业务入口使用固定资料准备并受理 Action。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public interface PreparedActionService {

    Mono<ActiveTask> activeTask(String entryId, ExecutionContext context);

    /** Entries with an unavailable active version are omitted. */
    Mono<Map<String, ActiveTask>> activeTasks(List<String> entryIds, ExecutionContext context);

    Mono<Void> requireEnabled(String entryId, ExecutionContext context);

    Mono<Preview> prepare(Intent intent, ExecutionContext context);

    /** Preview using the configuration prepared by the trusted entry for this exact context. */
    default Mono<Preview> prepareInEntryContext(Intent intent, ExecutionContext context) {
        return prepare(intent, context);
    }

    Mono<ActionTemplateTrial.Comparison> prepareTemplateTrial(Intent intent, ActionTemplateTrial.Variant variant,
                                                             boolean compareWithDefault, Instant sourceExpiry,
                                                             ExecutionContext context);

    Mono<AcceptedExecution> submitTemplateTrial(String prepareId, ExecutionContext context);

    Mono<AcceptedExecution> templateTrialReceipt(String prepareId, ExecutionContext context);

    Mono<ActionTemplateTrial.Result> templateTrialResult(String invocationId, ExecutionContext context);

    Mono<Preview> prepareRepeat(String invocationId, ExecutionContext context);

    default Mono<AcceptedExecution> submitPrepared(String prepareId, ExecutionContext context) {
        return submitPrepared(prepareId, context, () -> {
        });
    }

    /**
     * 业务门控在首次受理的同一个物理事务内复核固定目标。
     */
    Mono<AcceptedExecution> submitPrepared(String prepareId, ExecutionContext context, Runnable requireCurrentTarget);

    Mono<AcceptedExecution> submitPreparedReactive(String prepareId, ExecutionContext context, Supplier<Mono<Void>> requireCurrentTarget);

    default boolean supportsLinkedAcceptance() {
        return false;
    }

    /** 在受理事务内用最终执行上下文复核目标并关联记录，历史回执由业务方补齐关联。 */
    default Mono<AcceptedExecution> submitLinkedPrepared(String prepareId, ExecutionContext context,
            Function<ExecutionContext, Mono<Void>> requireCurrentTarget, Function<AcceptedExecution, Mono<Void>> link,
            Function<AcceptedExecution, Mono<Void>> recoverLink) {
        return Mono.error(new UnsupportedOperationException("Linked prepared action admission unavailable"));
    }

    Mono<AcceptedExecution> receipt(String prepareId, ExecutionContext context);

    Mono<Result> result(String invocationId, ExecutionContext context);

    record ActiveTask(ActionConfigurations.Active action, Map<String, JsonNode> values) {
    }

    record Intent(String entryId, ResourceVersionRef target, ResourceVersionRef before, ResourceVersionRef after,
                  List<ResourceVersionRef> references, Map<String, JsonNode> overrides, String instruction,
                  DefinitionRef capability, DefinitionRef binding, long maxInputTokens, int maxOutputTokens) {
        public Intent {
            ContractChecks.id(entryId, "entryId");
            Objects.requireNonNull(target);
            references = ContractChecks.list(references, "references", 0, 8);
            ContractChecks.unique(references, "references");
            overrides = Map.copyOf(overrides);
            ContractChecks.require(overrides.size() <= 16, "Too many overrides");
            instruction = instruction == null ? "" : instruction;
            ContractChecks.require(instruction.length() <= 4096, "Task instruction exceeds limit");
            Objects.requireNonNull(capability).requireType("capability");
            Objects.requireNonNull(binding).requireType("binding");
            ContractChecks.range(maxInputTokens, "maxInputTokens", 1, 10_000_000);
            ContractChecks.range(maxOutputTokens, "maxOutputTokens", 1, 1_000_000);
            ContractChecks.require((before == null || before.rangeRef() != null)
                    && (after == null || after.rangeRef() != null), "Adjacent material requires a fixed range");
        }
    }

    record Material(ContextSnapshot.Origin role, SourceRef source, long includedCharacters, String excerpt) {
    }

    record Preview(String prepareId, Instant expiresAt, ActionConfigurations.Active action,
                   String contentDigest, List<Material> materials, List<ContextSnapshot.Truncation> truncations,
                   long estimatedInputTokens, Money maximumFee) {
    }

    enum Status {PENDING, VALID, INVALID_OUTPUT, NO_RESULT}

    enum InvalidReason {INCOMPLETE, INVALID_JSON, SCHEMA_MISMATCH, LIMIT_EXCEEDED}

    sealed interface Output permits WritingText, WritingTitles, WritingOutline, StructuredData {
    }

    record StructuredData(JsonNode data) implements Output {
        public StructuredData {
            data = Objects.requireNonNull(data).deepCopy();
        }

        @Override
        public JsonNode data() {
            return data.deepCopy();
        }
    }

    record WritingText(String text) implements Output {
    }

    record WritingTitles(List<String> titles) implements Output {
        public WritingTitles {
            titles = List.copyOf(titles);
        }
    }

    record OutlineSection(String title, List<String> points) {
        public OutlineSection {
            points = List.copyOf(points);
        }
    }

    record WritingOutline(List<OutlineSection> sections) implements Output {
        public WritingOutline {
            sections = List.copyOf(sections);
        }
    }

    record Result(String invocationId, DefinitionRef definitionRef, DefinitionRef schemaRef, String resultDigest,
                  List<SourceRef> sources, Status status, Output value, InvalidReason reason) {
    }
}
