package com.arte.ainew.infrastructure.provider.chatcompletions;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * OpenAI 兼容 Chat Completions 的公共消息与响应结构。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 18:18 ✾
 */
public final class ChatCompletionsWire {

    private ChatCompletionsWire() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Message(String role, String content, @JsonProperty("tool_calls") List<ToolProposal> toolCalls,
                          @JsonProperty("tool_call_id") String toolCallId,
                          @JsonProperty("reasoning_content") String reasoningContent) {
        public Message(String role, String content) {
            this(role, content, null, null, null);
        }

        @Override
        public String toString() {
            return "ChatCompletionsWire.Message[role=" + role + "]";
        }
    }

    public record Tool(String type, FunctionDefinition function) {
    }

    public record FunctionDefinition(String name, String description, Object parameters) {
    }

    public record StreamOptions(@JsonProperty("include_usage") boolean includeUsage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Response(String id, String model, List<Choice> choices, TokenUsage usage, ProviderError error) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Choice(Integer index, Delta delta, Delta message,
                         @JsonProperty("finish_reason") String finishReason) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Delta(String role, String content, @JsonProperty("reasoning_content") String reasoningContent,
                        @JsonProperty("tool_calls") List<ToolProposal> toolCalls) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolProposal(Integer index, String id, String type, Function function) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Function(String name, String arguments) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenUsage(@JsonProperty("prompt_tokens") Long input, @JsonProperty("completion_tokens") Long output,
                             @JsonProperty("total_tokens") Long total) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProviderError(String code) {
    }
}
