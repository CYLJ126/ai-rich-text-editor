package com.arte.ai.application.execution;

import com.arte.ai.pojo.thinking.ThinkingContracts.Block;
import com.arte.ai.pojo.thinking.ThinkingContracts.BlockKind;
import com.arte.ai.pojo.thinking.ThinkingContracts.Completeness;
import com.arte.ai.pojo.thinking.ThinkingContracts.Snapshot;

import java.util.List;

import static com.arte.ai.pojo.thinking.ThinkingContracts.MAX_VISIBLE_BYTES;
import static com.arte.ai.pojo.thinking.ThinkingContracts.MAX_VISIBLE_CHARS;

/**
 * 单次模型调用的有界思考快照，采集与异步保存可运行在不同线程。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 15:52 ✾
 */
final class ThinkingCapture {

    private final String executionId;
    private final String attemptId;
    private final StringBuilder text = new StringBuilder();
    private BlockKind kind;
    private int bytes;
    private boolean truncated;
    private long revision;
    private long saved;

    ThinkingCapture(String executionId, String attemptId) {
        this.executionId = executionId;
        this.attemptId = attemptId;
    }

    void append(String fragment) {
        append(fragment, BlockKind.TEXT);
    }

    synchronized void append(String fragment, BlockKind incomingKind) {
        if (truncated || (kind != null && kind != incomingKind)) return;
        kind = incomingKind;
        revision++;
        for (int start = 0; start < fragment.length(); ) {
            int point = fragment.codePointAt(start);
            int chars = Character.charCount(point);
            int size = point <= 0x7f ? 1 : point <= 0x7ff ? 2 : point <= 0xffff ? 3 : 4;
            if (text.length() + chars > MAX_VISIBLE_CHARS || bytes + size > MAX_VISIBLE_BYTES) {
                truncated = true;
                break;
            }
            text.appendCodePoint(point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE ? 0xfffd : point);
            bytes += size;
            start += chars;
        }
    }

    synchronized boolean received() {
        return !text.isEmpty();
    }

    synchronized Write checkpoint(Completeness ending) {
        if (ending == null && revision <= saved) return null;
        if (ending != null) revision++;
        var completeness = truncated ? Completeness.TRUNCATED : ending == null ? Completeness.IN_PROGRESS : ending;
        var blocks = text.isEmpty() ? List.<Block>of() : List.of(new Block("reasoning", kind, 0, text.toString(), completeness));
        return new Write(revision, new Snapshot(executionId, attemptId, blocks, completeness));
    }

    synchronized void saved(long value) {
        saved = Math.max(saved, value);
    }

    record Write(long version, Snapshot snapshot) {
    }
}
