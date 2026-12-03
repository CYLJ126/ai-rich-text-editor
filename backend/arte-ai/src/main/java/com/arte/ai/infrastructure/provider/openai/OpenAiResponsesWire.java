package com.arte.ai.infrastructure.provider.openai;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.List;

/**
 * OpenAI Responses 文本生成请求结构
 * <p>
 * 定义流式请求、历史消息和思考设置的 JSON 字段。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:05 ✾
 */
public final class OpenAiResponsesWire {
    private OpenAiResponsesWire() {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Request(String model, List<Message> input,
                          @JsonProperty("max_output_tokens") int maxOutputTokens,
                          BigDecimal temperature, @JsonProperty("top_p") BigDecimal topP,
                          Reasoning reasoning, String truncation, boolean stream, boolean store) {}

    public record Message(String role, Object content) {
        @Override
        public String toString() {
            return "OpenAiResponsesWire.Message[role=" + role + "]";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Reasoning(String effort, String summary) {}
}
