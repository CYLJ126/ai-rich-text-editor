package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.PreparedActionService.InvalidReason;
import com.arte.ainew.api.entry.PreparedActionService.WritingText;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.ModelResult;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.arte.ainew.api.entry.PreparedActionService.InvalidReason.*;

/**
 * 受理准备结果
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
final class PreparedActionResults {

    private static final int MAX_JSON_CHARACTERS = 64 * 1024;
    private static final JsonMapper STRICT_JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).build())
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    record Checked(WritingText value, InvalidReason reason) {
        private static Checked invalid(InvalidReason reason) {
            return new Checked(null, reason);
        }
    }

    private PreparedActionResults() {
    }

    static Checked validate(ModelResult result, boolean partial, int maxCharacters) {
        if (partial || !result.complete() || result.finishReason() != ModelResult.FinishReason.STOP)
            return Checked.invalid(INCOMPLETE);
        if (result.outputs().size() != 1) return Checked.invalid(SCHEMA_MISMATCH);
        var output = result.outputs().getFirst();
        if (output.role() != ChatMessage.Role.ASSISTANT || !output.toolCalls().isEmpty() || output.toolCallId() != null)
            return Checked.invalid(SCHEMA_MISMATCH);
        var json = new StringBuilder();
        for (var part : output.content()) {
            if (!(part instanceof ChatMessage.Text text)) return Checked.invalid(SCHEMA_MISMATCH);
            if ((long) json.length() + text.text().length() > MAX_JSON_CHARACTERS)
                return Checked.invalid(LIMIT_EXCEEDED);
            json.append(text.text());
        }
        if (json.toString().isBlank()) return Checked.invalid(INVALID_JSON);
        try {
            JsonNode root = STRICT_JSON.readTree(json.toString());
            if (root == null || !root.isObject() || root.size() != 1 || !root.path("text").isString())
                return Checked.invalid(SCHEMA_MISMATCH);
            String text = root.path("text").asString();
            if (text.isBlank() || text.codePoints().anyMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE))
                return Checked.invalid(SCHEMA_MISMATCH);
            if (text.codePointCount(0, text.length()) > maxCharacters) return Checked.invalid(LIMIT_EXCEEDED);
            return new Checked(new WritingText(text), null);
        } catch (JacksonException error) {
            return Checked.invalid(INVALID_JSON);
        }
    }
}
