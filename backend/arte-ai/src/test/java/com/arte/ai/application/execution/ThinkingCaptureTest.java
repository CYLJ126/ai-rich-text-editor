package com.arte.ai.application.execution;

import com.arte.ai.pojo.thinking.ThinkingContracts;
import com.arte.ai.pojo.thinking.ThinkingContracts.Completeness;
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
    void providerSummaryKeepsItsKindInTheCheckpoint() {
        var capture = new ThinkingCapture("invocation", "attempt");
        capture.append("摘要", ThinkingContracts.BlockKind.SUMMARY);
        var block = capture.checkpoint(Completeness.COMPLETE).snapshot().blocks().getFirst();
        assertEquals(ThinkingContracts.BlockKind.SUMMARY, block.kind());
        assertEquals("摘要", block.text());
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
