package com.arte.ai.api.entry;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.context.AssistantSource;
import com.arte.ai.pojo.context.ChatLineage;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.execution.ResultRef;
import com.arte.core.pojo.reference.DefinitionRef;
import com.fasterxml.jackson.annotation.JsonInclude;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;

/**
 * Service for reading and verifying evidence for adopting results as answers.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 20:12 ✾
 */
public interface ChatResultEvidenceService {

    record Query(String conversationId, String turnId, AnswerCandidate candidate) implements java.io.Serializable {
        public Query {
            ContractChecks.id(conversationId, "conversationId");
            ContractChecks.id(turnId, "turnId");
            Objects.requireNonNull(candidate, "candidate");
        }
    }

    enum Adoption {ELIGIBLE, TOOL_RESTRICTED, INCOMPLETE_LINEAGE, TRUNCATED}

    record Evidence(Query query, ResultRef result, long executionVersion, String text, List<SourceRef> sources,
                    List<ContextSnapshot.Truncation> truncations, ChatLineage lineage, Adoption adoption,
                    AssistantSource assistant, List<DefinitionRef> tools,
                    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SourceRef> historySources) {
        public Evidence(Query query, ResultRef result, long executionVersion, String text, List<SourceRef> sources,
                        List<ContextSnapshot.Truncation> truncations, ChatLineage lineage, Adoption adoption,
                        AssistantSource assistant, List<DefinitionRef> tools) {
            this(query, result, executionVersion, text, sources, truncations, lineage, adoption, assistant, tools, null);
        }

        public Evidence(Query query, ResultRef result, long executionVersion, String text, List<SourceRef> sources,
                        List<ContextSnapshot.Truncation> truncations, ChatLineage lineage, Adoption adoption) {
            this(query, result, executionVersion, text, sources, truncations, lineage, adoption, null, List.of());
        }
    }

    /**
     * Read the exact committed candidate with current conversation and source permissions.
     */
    Mono<Evidence> find(Query query, ExecutionContext context);

    /**
     * 固定历史中已经保存的结果引用，后续显示仍通过原执行的读取授权。
     */
    default Mono<ResultRef> pinHistoryResult(Query query, ExecutionContext context) {
        return find(query, context).map(Evidence::result);
    }

    /**
     * Verify the same immutable evidence and current source access inside the article write transaction.
     */
    void requireForAdoption(Evidence evidence, ExecutionContext context);

    /** 在调用方的响应式写事务中重新核验会话候选和固定结果。 */
    default Mono<Void> requireForReactiveAdoption(Evidence evidence, ExecutionContext context) {
        return Mono.error(new UnsupportedOperationException("Reactive chat evidence verification is required"));
    }
}
