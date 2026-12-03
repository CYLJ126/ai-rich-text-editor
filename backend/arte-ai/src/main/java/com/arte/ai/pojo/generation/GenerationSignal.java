package com.arte.ai.pojo.generation;

import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.thinking.ThinkingContracts.BlockKind;

import java.util.Objects;

/**
 * 同一次订阅的增量与结束事实，不是平台耐久事件。增量和内部附属信号之后必须有且仅有一个 Result 或 Failure。
 * 结束信号之后不得再发信号；普通 onComplete 缺少结束信号时视为中断。协议约束由适配实现验证。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/5 13:09 ✾
 */
public sealed interface GenerationSignal permits GenerationSignal.Delta, GenerationSignal.ThinkingText,
        GenerationSignal.ContinuationCaptured, GenerationSignal.ContinuationIssue, GenerationSignal.Result, GenerationSignal.Failure {

    record Delta(GenerationEvent event) implements GenerationSignal {
        public Delta {
            Objects.requireNonNull(event, "event");
        }
    }

    /**
     * 供应商返回的可展示思考增量，独立于正文及耐久执行事件。
     */
    record ThinkingText(String text, BlockKind kind) implements GenerationSignal {
        public ThinkingText(String text) {
            this(text, BlockKind.TEXT);
        }

        public ThinkingText {
            Objects.requireNonNull(kind, "kind");
            if (Objects.requireNonNull(text, "text").isEmpty()) {
                throw new IllegalArgumentException("Empty thinking fragment");
            }
        }
    }

    /**
     * 已完成模型轮次的内部续传材料，执行器在提交该轮终态前另行保存。
     */
    record ContinuationCaptured(ProviderContinuationMaterial material) implements GenerationSignal {
        public ContinuationCaptured {
            Objects.requireNonNull(material, "material");
        }
    }

    /**
     * 完整响应已收到，但原始材料不能用于计划工具。
     */
    enum ContinuationIssue implements GenerationSignal {
        MISSING, LIMIT_EXCEEDED, STORAGE_UNAVAILABLE;

        public String code() {
            return "PROVIDER_CONTINUATION_" + name();
        }
    }

    /**
     * 即使 complete=false 也保留输出事实；是否成功由 Coordinator 输出校验和终态提交决定。
     */
    record Result(ModelResult result) implements GenerationSignal {
        public Result {
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * 已发生的调用失败保留安全错误、已知用量和可选部分输出；未知用量不能变成零。
     */
    record Failure(ExecutionError error, Usage usage, ModelResult partialResult) implements GenerationSignal {
        public Failure {
            Objects.requireNonNull(error, "error");
            Objects.requireNonNull(usage, "usage");
            if (partialResult != null && partialResult.complete()) {
                throw new IllegalArgumentException("Failure output must be partial");
            }
            if (partialResult != null && !partialResult.usage().equals(usage)) {
                throw new IllegalArgumentException("Failure and partial output usage disagree");
            }
        }
    }
}
