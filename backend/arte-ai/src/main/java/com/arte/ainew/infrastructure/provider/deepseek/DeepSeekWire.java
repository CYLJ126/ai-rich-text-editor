package com.arte.ainew.infrastructure.provider.deepseek;

import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsWire.Message;
import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsWire.StreamOptions;
import com.arte.ainew.infrastructure.provider.chatcompletions.ChatCompletionsWire.Tool;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.List;

/**
 * DeepSeek 交互 DTO
 * <p>
 * 供应商专有 HTTP DTO，不出现在公共接口、执行快照或结果 API 中。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public final class DeepSeekWire {

    private DeepSeekWire() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Request(List<Message> messages, String model, @JsonProperty("max_tokens") int maxTokens,
                          BigDecimal temperature, @JsonProperty("top_p") BigDecimal topP, List<String> stop,
                          boolean stream, @JsonProperty("stream_options") StreamOptions streamOptions,
                          Thinking thinking, @JsonProperty("reasoning_effort") String reasoningEffort,
                          List<Tool> tools) {
    }

    public record Thinking(String type) {
    }
}
