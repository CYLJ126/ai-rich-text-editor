package com.arte.ainew.pojo.thinking;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.generation.GenerationOptions;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * 思考能力与可展示内容的内部契约
 * <p>
 * 供应商续传材料不属于此契约，也不能通过这些类型进入公开事件。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 14:53 ✾
 */
public final class ThinkingContracts {

    /**
     * 单次执行尝试的思考快照最多包含的内容块数量。
     */
    public static final int MAX_BLOCKS = 64;
    /**
     * 单次执行尝试的可展示思考文本总长度上限，按 UTF-16 代码单元计。
     */
    public static final int MAX_VISIBLE_CHARS = 262_144;
    /**
     * 单次执行尝试的可展示思考文本总大小上限，按 UTF-8 字节计。
     */
    public static final int MAX_VISIBLE_BYTES = 1_048_576;
    /**
     * 单条思考增量的文本长度上限，按 UTF-16 代码单元计。
     */
    public static final int MAX_DELTA_CHARS = 256;

    private ThinkingContracts() {
    }

    /**
     * 描述模型接口提供何种可展示的思考内容。
     */
    public enum Visibility {
        // 提供可展示的思考原文。
        TEXT,
        // 仅提供可展示的思考摘要。
        SUMMARY,
        // 不提供可展示的思考内容。
        HIDDEN,
        // 不保证每次调用都提供可展示的思考内容。
        NOT_GUARANTEED
    }

    /**
     * 区分实际收到的可展示思考内容块。
     */
    public enum BlockKind {
        // 内容块包含供应商返回的思考原文。
        TEXT,
        // 内容块包含供应商返回的思考摘要。
        SUMMARY
    }

    /**
     * 描述思考内容块或快照的完整性，独立于回答的执行状态。
     */
    public enum Completeness {
        // 思考内容仍在接收中。
        IN_PROGRESS,
        // 可展示的思考内容已完整记录。
        COMPLETE,
        // 可展示的思考内容因达到展示限额而截断。
        TRUNCATED,
        // 思考内容因执行中断、保存失败或其他缺口而不完整。
        INCOMPLETE
    }

    /**
     * 模型／协议审核后的可选值；value 由适配器解释，不能跨模型推断等价。
     */
    public record Option(String value, String label) implements Serializable {
        public Option {
            ContractChecks.id(value, "value");
            ContractChecks.text(label, "label", 128);
        }
    }

    /**
     * 不支持思考时不返回此能力；只读模式也必须给出唯一有效值。
     */
    public record Capability(boolean configurable, List<Option> options, String defaultValue,
                             Visibility visibility, boolean streaming, boolean tools,
                             int maxOutputTokens) implements Serializable {
        public boolean accepts(String value) {
            return options.stream().anyMatch(option -> option.value().equals(value));
        }

        /**
         * 默认组合约束，适配器可按具体模型提供更精确的判定。
         */
        public boolean allows(GenerationOptions options, boolean usesTools) {
            return streaming && (!usesTools || tools) && accepts(options.thinkingEffort())
                    && options.maxOutputTokens() <= maxOutputTokens && options.temperature() == null && options.topP() == null;
        }

        public Capability {
            options = ContractChecks.list(options, "options", 1, 64);
            ContractChecks.unique(options.stream().map(Option::value).toList(), "option values");
            ContractChecks.id(defaultValue, "defaultValue");
            ContractChecks.require(options.stream().anyMatch(option -> option.value().equals(defaultValue)),
                    "Default thinking option must be supported");
            ContractChecks.require(configurable || options.size() == 1,
                    "Fixed thinking capability requires exactly one option");
            Objects.requireNonNull(visibility, "visibility");
            ContractChecks.range(maxOutputTokens, "maxOutputTokens", 1, 1_000_000);
        }
    }

    /**
     * 用执行、attempt 和块身份隔离增量；offset 单位为 UTF-16。
     */
    public record Delta(String executionId, String attemptId, String blockId, BlockKind kind,
                        int blockIndex, int offset, String text) implements Serializable {
        public Delta {
            ContractChecks.id(executionId, "executionId");
            ContractChecks.id(attemptId, "attemptId");
            ContractChecks.id(blockId, "blockId");
            Objects.requireNonNull(kind, "kind");
            ContractChecks.range(blockIndex, "blockIndex", 0, MAX_BLOCKS - 1);
            ContractChecks.range(offset, "offset", 0, MAX_VISIBLE_CHARS - 1);
            Objects.requireNonNull(text, "text");
            ContractChecks.range(text.length(), "text.length", 1, MAX_DELTA_CHARS);
            ContractChecks.require((long) offset + text.length() <= MAX_VISIBLE_CHARS, "Thinking offset exceeds limit");
            ContractChecks.require(!Character.isLowSurrogate(text.charAt(0)) && !Character.isHighSurrogate(text.charAt(text.length() - 1)),
                    "Thinking delta must not split a surrogate pair");
        }
    }

    /**
     * 独立的展示快照，complete 只描述思考内容，不决定模型回答成功。
     */
    public record Block(String blockId, BlockKind kind, int blockIndex, String text,
                        Completeness completeness) implements Serializable {
        public Block {
            ContractChecks.id(blockId, "blockId");
            Objects.requireNonNull(kind, "kind");
            ContractChecks.range(blockIndex, "blockIndex", 0, MAX_BLOCKS - 1);
            Objects.requireNonNull(text, "text");
            ContractChecks.range(text.length(), "text.length", 0, MAX_VISIBLE_CHARS);
            ContractChecks.require(text.getBytes(StandardCharsets.UTF_8).length <= MAX_VISIBLE_BYTES,
                    "Thinking text exceeds byte limit");
            Objects.requireNonNull(completeness, "completeness");
        }
    }

    /**
     * 上限是每个 attempt 的可见文本总量，不以单块上限替代总量。
     */
    public record Snapshot(String executionId, String attemptId, List<Block> blocks,
                           Completeness completeness) implements Serializable {
        public Snapshot {
            ContractChecks.id(executionId, "executionId");
            ContractChecks.id(attemptId, "attemptId");
            blocks = ContractChecks.list(blocks, "blocks", 0, MAX_BLOCKS);
            ContractChecks.unique(blocks.stream().map(Block::blockId).toList(), "block IDs");
            ContractChecks.unique(blocks.stream().map(Block::blockIndex).toList(), "block indices");
            ContractChecks.require(blocks.stream().mapToLong(block -> block.text().length()).sum() <= MAX_VISIBLE_CHARS,
                    "Thinking snapshot exceeds character limit");
            ContractChecks.require(blocks.stream().mapToLong(block -> block.text().getBytes(StandardCharsets.UTF_8).length).sum() <= MAX_VISIBLE_BYTES,
                    "Thinking snapshot exceeds byte limit");
            Objects.requireNonNull(completeness, "completeness");
        }
    }
}
