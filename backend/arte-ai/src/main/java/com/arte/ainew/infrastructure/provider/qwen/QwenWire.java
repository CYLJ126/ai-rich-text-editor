package com.arte.ainew.infrastructure.provider.qwen;

import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsWire.Message;
import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsWire.StreamOptions;
import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsWire.Tool;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.List;

/**
 * 阿里云百炼千问请求结构。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:18 ✾
 */
public final class QwenWire {

    private QwenWire() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Request(List<Message> messages, String model, @JsonProperty("max_tokens") Integer maxTokens,
                          @JsonProperty("max_completion_tokens") Integer maxCompletionTokens,
                          BigDecimal temperature, @JsonProperty("top_p") BigDecimal topP, List<String> stop,
                          boolean stream, @JsonProperty("stream_options") StreamOptions streamOptions,
                          @JsonProperty("enable_thinking") boolean enableThinking,
                          @JsonProperty("thinking_budget") Integer thinkingBudget,
                          @JsonProperty("reasoning_effort") String reasoningEffort,
                          @JsonProperty("preserve_thinking") Boolean preserveThinking, List<Tool> tools) {
    }
}
