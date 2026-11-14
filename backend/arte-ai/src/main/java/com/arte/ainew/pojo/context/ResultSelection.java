package com.arte.ainew.pojo.context;

import com.arte.ainew.api.entry.ChatResultEvidenceService.Query;
import com.arte.ainew.pojo.execution.ResultRef;

import java.io.Serializable;
import java.util.Objects;

/**
 * A previously read exact answer selected for rewriting in the same conversation.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 20:12 ✾
 */
public record ResultSelection(Query query, ResultRef expectedResult) implements Serializable {

    public ResultSelection {
        Objects.requireNonNull(query);
        Objects.requireNonNull(expectedResult);
        if (expectedResult.partial()) throw new IllegalArgumentException("Select a complete result");
    }
}
