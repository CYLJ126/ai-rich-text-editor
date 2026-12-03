package com.arte.ai.pojo.context;

import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.execution.ResultRef;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.io.Serializable;
import java.util.List;
import java.util.Objects;

/**
 * Fixed history candidates and inherited tool outcomes. Missing proof is represented explicitly.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 20:12 ✾
 */
public record ChatLineage(List<Candidate> candidates, int excluded, boolean unknown,
                          List<ToolOutcome> tools, boolean truncated,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          ResultSelection rewriteSource, boolean toolRestricted,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY)
                          List<com.arte.core.pojo.reference.ArtifactRef> images) implements Serializable {

    public ChatLineage(List<Candidate> candidates, int excluded, boolean unknown, List<ToolOutcome> tools,
                       boolean truncated, ResultSelection rewriteSource, boolean toolRestricted) {
        this(candidates, excluded, unknown, tools, truncated, rewriteSource, toolRestricted, List.of());
    }

    public ChatLineage(List<Candidate> candidates, int excluded, boolean unknown, List<ToolOutcome> tools) {
        this(candidates, excluded, unknown, tools, false, null, !tools.isEmpty());
    }

    public ChatLineage(List<Candidate> candidates, int excluded, boolean unknown, List<ToolOutcome> tools, boolean truncated) {
        this(candidates, excluded, unknown, tools, truncated, null, !tools.isEmpty());
    }

    public ChatLineage {
        candidates = List.copyOf(candidates);
        tools = List.copyOf(tools);
        images = images == null ? List.of() : images.stream().distinct().toList();
        if (!tools.isEmpty() && !toolRestricted)
            throw new IllegalArgumentException("Tool lineage requires restricted use");
        if (excluded < 0 || excluded > 10 || candidates.size() > 10 || tools.size() > 256)
            throw new IllegalArgumentException("Chat lineage out of bounds");
    }

    public record Candidate(String turnId, AnswerCandidate answer, ResultRef result) implements Serializable {
        public Candidate {
            Objects.requireNonNull(turnId);
            Objects.requireNonNull(answer);
            Objects.requireNonNull(result);
        }
    }

    /**
     * Tool outputs and anything derived from them stay restricted to supported read and chat uses.
     */
    public record ToolOutcome(String runId, String invocationId, ResultRef result) implements Serializable {
        public ToolOutcome {
            Objects.requireNonNull(runId);
            Objects.requireNonNull(invocationId);
            Objects.requireNonNull(result);
        }
    }
}
