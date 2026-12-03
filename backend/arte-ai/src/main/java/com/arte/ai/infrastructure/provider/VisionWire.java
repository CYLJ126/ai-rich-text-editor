package com.arte.ai.infrastructure.provider;

import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.provider.chatcompletions.ChatCompletionsWire;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.core.pojo.reference.ArtifactRef;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 将固定图片映射为供应商单次请求的有序内容块。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:00 ✾
 */
public final class VisionWire {
    private VisionWire() {
    }

    public static List<ChatCompletionsWire.Message> chatCompletions(List<ChatMessage> messages, Map<ArtifactRef, String> images,
                                                                    boolean qwen) {
        return messages.stream().map(message -> {
            if (!message.toolCalls().isEmpty() || message.role() == ChatMessage.Role.TOOL) {
                throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
            }
            String role = message.role().name().toLowerCase(java.util.Locale.ROOT);
            if (message.content().stream().anyMatch(ChatMessage.Artifact.class::isInstance)) {
                if (message.role() != ChatMessage.Role.USER) {
                    throw GenerationException.beforeSend("UNSUPPORTED_GENERATION_FEATURE");
                }
                return new ChatCompletionsWire.Message(role, parts(message, images, false, qwen));
            }
            String text = message.content().stream().map(part -> ((ChatMessage.Text) part).text()).collect(Collectors.joining());
            return new ChatCompletionsWire.Message(role, text);
        }).toList();
    }

    public static List<Map<String, Object>> responses(ChatMessage message, Map<ArtifactRef, String> images) {
        return parts(message, images, true, false);
    }

    private static List<Map<String, Object>> parts(ChatMessage message, Map<ArtifactRef, String> images, boolean responses,
                                                   boolean qwen) {
        return message.content().stream().<Map<String, Object>>map(part -> {
            if (part instanceof ChatMessage.Text text) {
                return Map.of("type", responses ? "input_text" : "text", "text", text.text());
            }
            ChatMessage.Artifact artifact = (ChatMessage.Artifact) part;
            String data = images.get(artifact.reference());
            if (data == null || artifact.modality() != ChatMessage.Modality.IMAGE) {
                throw GenerationException.beforeSend("IMAGE_CONTENT_UNAVAILABLE");
            }
            if (responses) {
                return Map.of("type", "input_image", "image_url", data, "detail", "high");
            }
            return Map.of("type", "image_url", "image_url", qwen ? Map.of("url", data, "detail", "low") : Map.of("url", data));
        }).toList();
    }
}
