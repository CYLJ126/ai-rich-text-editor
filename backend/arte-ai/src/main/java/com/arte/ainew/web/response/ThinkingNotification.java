package com.arte.ainew.web.response;

import com.arte.ainew.api.execution.ExecutionEventService.ThinkingState;
import com.arte.ainew.api.execution.ExecutionEventService.ThinkingView;
import com.arte.ainew.pojo.thinking.ThinkingContracts;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 将当前已授权的完整快照转换为本连接需要的增量。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 15:52 ✾
 */
public final class ThinkingNotification {

    private ThinkingView previous;

    public record Frame(String event, Object data) {
    }

    public record State(String invocationId, String attemptId, boolean terminal, ThinkingState state, boolean reset) {
    }

    public List<Frame> frames(ThinkingView current) {
        if (current.equals(previous)) return List.of();
        var frames = new ArrayList<Frame>();
        boolean sameAttempt = previous != null && Objects.equals(previous.attemptId(), current.attemptId());
        var oldBlocks = sameAttempt && previous.snapshot() != null ? previous.snapshot().blocks() : List.<ThinkingContracts.Block>of();
        var blocks = current.snapshot() == null ? List.<ThinkingContracts.Block>of() : current.snapshot().blocks();
        boolean reset = previous == null || !sameAttempt || !oldBlocks.stream().allMatch(old ->
                blocks.stream().anyMatch(block -> old.blockId().equals(block.blockId()) && block.kind() == old.kind()
                        && block.blockIndex() == old.blockIndex() && block.text().startsWith(old.text())));
        if (reset) frames.add(new Frame("thinking-state", new State(current.invocationId(), current.attemptId(),
                false, current.state(), true)));

        for (var block : blocks) {
            int offset = reset ? 0 : oldBlocks.stream().filter(old -> old.blockId().equals(block.blockId()))
                    .findFirst().map(old -> old.text().length()).orElse(0);
            while (offset < block.text().length()) {
                int end = Math.min(block.text().length(), offset + ThinkingContracts.MAX_DELTA_CHARS);
                if (end < block.text().length() && Character.isHighSurrogate(block.text().charAt(end - 1))) end--;
                frames.add(new Frame("thinking-delta", new ThinkingContracts.Delta(current.invocationId(), current.attemptId(),
                        block.blockId(), block.kind(), block.blockIndex(), offset, block.text().substring(offset, end))));
                offset = end;
            }
        }
        if (!reset || current.terminal()) {
            frames.add(new Frame("thinking-state", new State(current.invocationId(), current.attemptId(),
                    current.terminal(), current.state(), false)));
        }
        previous = current;
        return frames;
    }
}
