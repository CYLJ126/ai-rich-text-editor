package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.PreparedActionService.*;
import com.arte.ainew.api.entry.WritingActionDefinition.Schema;
import com.arte.ainew.pojo.generation.ChatMessage;
import com.arte.ainew.pojo.generation.ModelResult;
import com.arte.core.pojo.reference.DefinitionRef;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

import static com.arte.ainew.api.entry.PreparedActionService.InvalidReason.*;

/**
 * 受理准备结果
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
final class PreparedActionResults {

    private static final int MAX_JSON_CHARACTERS = 64 * 1024;
    private static final Pattern JSON_FENCE = Pattern.compile("(?is)^\\s*```(?:json)?[ \\t]*\\R(.*?)\\R```\\s*$");
    private static final JsonMapper STRICT_JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(128).build())
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    record Checked(Output value, InvalidReason reason) {
        private static Checked invalid(InvalidReason reason) {
            return new Checked(null, reason);
        }
    }

    private PreparedActionResults() {
    }

    static Checked validate(ModelResult result, boolean partial, DefinitionRef schema, int maxCharacters, Integer candidateCount) {
        return validate(result, partial, schema, maxCharacters, candidateCount, null);
    }

    static Checked validate(ModelResult result, boolean partial, DefinitionRef schema, int maxCharacters, Integer candidateCount, ActionOutputSchema structured) {
        if (partial || !result.complete() || result.finishReason() != ModelResult.FinishReason.STOP)
            return Checked.invalid(INCOMPLETE);
        if (result.outputs().size() != 1) return Checked.invalid(SCHEMA_MISMATCH);
        var output = result.outputs().getFirst();
        if (output.role() != ChatMessage.Role.ASSISTANT || !output.toolCalls().isEmpty() || output.toolCallId() != null)
            return Checked.invalid(SCHEMA_MISMATCH);
        var json = new StringBuilder();
        for (var part : output.content()) {
            if (!(part instanceof ChatMessage.Text text)) return Checked.invalid(SCHEMA_MISMATCH);
            if ((long) json.length() + text.text().length() > (structured == null ? MAX_JSON_CHARACTERS : 512 * 1024))
                return Checked.invalid(LIMIT_EXCEEDED);
            json.append(text.text());
        }
        String raw = json.toString();
        if (raw.isBlank()) return Checked.invalid(INVALID_JSON);
        boolean inline = Schema.INLINE_COMPLETION.reference().equals(schema);
        if (inline) {
            var fence = JSON_FENCE.matcher(raw);
            if (fence.matches()) {
                raw = fence.group(1);
            } else if ("{}[]\"`".indexOf(raw.stripLeading().charAt(0)) < 0) {
                return inlineText(raw, maxCharacters);
            }
        }
        try {
            JsonNode root = STRICT_JSON.readTree(raw);
            if (structured != null) {
                if (root == null || !root.isObject() || !structured.valid(root)) {
                    return Checked.invalid(SCHEMA_MISMATCH);
                }
                return new Checked(new StructuredData(root), null);
            }
            if (root == null || !root.isObject() || root.size() != 1) return Checked.invalid(SCHEMA_MISMATCH);
            if (Schema.TITLES.reference().equals(schema)) return titles(root.path("titles"), maxCharacters, candidateCount);
            if (Schema.OUTLINE.reference().equals(schema)) return outline(root.path("sections"), maxCharacters, candidateCount);
            if ((!inline && !Schema.TEXT.reference().equals(schema)) || !root.path("text").isString())
                return Checked.invalid(SCHEMA_MISMATCH);
            String text = root.path("text").asString();
            if (inline) {
                return inlineText(text, maxCharacters);
            }
            if (!validText(text))
                return Checked.invalid(SCHEMA_MISMATCH);
            if (text.codePointCount(0, text.length()) > maxCharacters) return Checked.invalid(LIMIT_EXCEEDED);
            return new Checked(new WritingText(text), null);
        } catch (JacksonException error) {
            return Checked.invalid(INVALID_JSON);
        }
    }

    private static Checked inlineText(String text, int maxCharacters) {
        if (!validLine(text)) {
            return Checked.invalid(SCHEMA_MISMATCH);
        }
        return text.codePointCount(0, text.length()) > maxCharacters
                ? Checked.invalid(LIMIT_EXCEEDED) : new Checked(new WritingText(text), null);
    }

    private static Checked titles(JsonNode array, int limit, Integer count) {
        if (count == null || !array.isArray()) return Checked.invalid(SCHEMA_MISMATCH);
        if (array.size() != count) return Checked.invalid(array.size() > count ? LIMIT_EXCEEDED : SCHEMA_MISMATCH);
        var titles = new LinkedHashSet<String>();
        for (var item : array) {
            if (!item.isString()) return Checked.invalid(SCHEMA_MISMATCH);
            var title = item.asString().strip();
            if (!validLine(title) || !titles.add(title)) return Checked.invalid(SCHEMA_MISMATCH);
            if (title.codePointCount(0, title.length()) > limit) return Checked.invalid(LIMIT_EXCEEDED);
        }
        return new Checked(new WritingTitles(List.copyOf(titles)), null);
    }

    private static Checked outline(JsonNode array, int limit, Integer count) {
        if (count == null || !array.isArray()) return Checked.invalid(SCHEMA_MISMATCH);
        if (array.size() != count) return Checked.invalid(array.size() > count ? LIMIT_EXCEEDED : SCHEMA_MISMATCH);
        var sections = new ArrayList<OutlineSection>();
        var titles = new LinkedHashSet<String>();
        for (var section : array) {
            var titleNode = section.path("title");
            var pointsNode = section.path("points");
            if (!section.isObject() || section.size() != 2 || !titleNode.isString() || !pointsNode.isArray())
                return Checked.invalid(SCHEMA_MISMATCH);
            String title = titleNode.asString().strip();
            if (!validLine(title) || !titles.add(title)) return Checked.invalid(SCHEMA_MISMATCH);
            if (title.codePointCount(0, title.length()) > limit || pointsNode.size() > 5)
                return Checked.invalid(LIMIT_EXCEEDED);
            var points = new ArrayList<String>();
            for (var item : pointsNode) {
                if (!item.isString()) return Checked.invalid(SCHEMA_MISMATCH);
                String point = item.asString().strip();
                if (!validLine(point)) return Checked.invalid(SCHEMA_MISMATCH);
                if (point.codePointCount(0, point.length()) > limit) return Checked.invalid(LIMIT_EXCEEDED);
                points.add(point);
            }
            sections.add(new OutlineSection(title, points));
        }
        return new Checked(new WritingOutline(sections), null);
    }

    private static boolean validLine(String value) {
        return validText(value) && value.codePoints().noneMatch(c -> Character.isISOControl(c)
                || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR);
    }

    private static boolean validText(String text) {
        return !text.isBlank() && text.codePoints().noneMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
    }
}
