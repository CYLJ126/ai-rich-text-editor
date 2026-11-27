package com.arte.ainew.thinking;

import com.arte.ainew.persistence.codec.JacksonExecutionRecordCodec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.arte.ainew.pojo.thinking.ThinkingContracts.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ThinkingContractsTest {
    @Test
    void capabilityMustDeclareAnActualDefaultAndFixedOption() {
        var on = new Option("on", "开启");
        var off = new Option("off", "关闭");
        assertEquals("on", new Capability(true, List.of(on, off), "on", Visibility.TEXT, true, false, 1000).defaultValue());
        assertThrows(IllegalArgumentException.class, () -> new Capability(true, List.of(on), "off", Visibility.TEXT, true, false, 1000));
        assertThrows(IllegalArgumentException.class, () -> new Capability(false, List.of(on, off), "on", Visibility.TEXT, true, false, 1000));
        assertThrows(IllegalArgumentException.class, () -> new Capability(true, List.of(on, on), "on", Visibility.TEXT, true, false, 1000));
    }

    @Test
    void deltasAreBoundedAndCannotSplitSurrogatePairs() {
        assertEquals(2, new Delta("execution", "attempt", "block", BlockKind.TEXT, 0, 0, "😀").text().length());
        assertThrows(IllegalArgumentException.class, () -> new Delta("execution", "attempt", "block", BlockKind.TEXT, 0, 0, "\uD83D"));
        assertThrows(IllegalArgumentException.class, () -> new Delta("execution", "attempt", "block", BlockKind.TEXT, 0, MAX_VISIBLE_CHARS - 1, "ab"));
    }

    @Test
    void displaySnapshotRoundTripsWithoutProviderContinuation() {
        var snapshot = new Snapshot("execution", "attempt", List.of(
                new Block("block", BlockKind.SUMMARY, 0, "思考😀", Completeness.COMPLETE)), Completeness.COMPLETE);
        var codec = new JacksonExecutionRecordCodec();
        assertEquals(snapshot, codec.decode(codec.encode(snapshot), Snapshot.class));
    }

    @Test
    void snapshotRejectsDuplicateBlocksAndAggregateOverflow() {
        var block = new Block("one", BlockKind.TEXT, 0, "a".repeat(MAX_VISIBLE_CHARS), Completeness.COMPLETE);
        var other = new Block("two", BlockKind.SUMMARY, 1, "x", Completeness.COMPLETE);
        assertThrows(IllegalArgumentException.class, () -> new Snapshot("execution", "attempt", List.of(block, block), Completeness.COMPLETE));
        assertThrows(IllegalArgumentException.class, () -> new Snapshot("execution", "attempt", List.of(block, other), Completeness.TRUNCATED));
        assertEquals(Completeness.TRUNCATED, new Snapshot("execution", "attempt", List.of(block), Completeness.TRUNCATED).completeness());
    }
}
