package com.arte.ainew.application.execution;

import com.arte.ainew.pojo.thinking.ThinkingContracts;
import com.arte.ainew.pojo.thinking.ThinkingContracts.Completeness;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ThinkingCaptureTest {
    @Test
    void terminalCheckpointWithoutThinkingIsNotEvidenceOfProviderOutput() {
        var capture = new ThinkingCapture("invocation", "attempt");
        assertNull(capture.checkpoint(null));

        var terminal = capture.checkpoint(Completeness.INCOMPLETE);
        assertTrue(terminal.snapshot().blocks().isEmpty());
        assertFalse(capture.received());
    }

    @Test
    void truncationPreservesTheDisplayPrefixAndNeverSplitsASupplementaryCharacter() {
        var capture = new ThinkingCapture("invocation", "attempt");
        String prefix = "a".repeat(ThinkingContracts.MAX_VISIBLE_CHARS - 1);
        capture.append(prefix);
        var checkpoint = capture.checkpoint(null);
        capture.saved(checkpoint.version());
        assertNull(capture.checkpoint(null));

        capture.append("😀more");
        capture.append("later fragment");
        var finalSnapshot = capture.checkpoint(Completeness.COMPLETE).snapshot();
        assertTrue(capture.received());
        assertEquals(Completeness.TRUNCATED, finalSnapshot.completeness());
        assertEquals(prefix, finalSnapshot.blocks().getFirst().text());
    }
}
