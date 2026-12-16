package com.arte.ai.api.entry;

import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.value.StructuredValue;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 发布的文本动作契约。参数为字符串，输出为普通文本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public record AiActionDefinition(DefinitionRef reference, String purpose, Map<String, InputField> input,
                                 Target target, Output output, int maxReferences, int maxOutputTokens) {

    public enum Target {RANGE_REQUIRED, DOCUMENT_OR_RANGE}

    public enum Output {TEXT}

    public record InputField(boolean required, int maxCharacters) {
        public InputField {
            if (maxCharacters < 1 || maxCharacters > StructuredValue.MAX_TEXT_CHARS) {
                throw new IllegalArgumentException("Invalid action input limit");
            }
        }
    }

    public AiActionDefinition {
        Objects.requireNonNull(reference).requireType("action");
        if (Objects.requireNonNull(purpose).isBlank() || maxReferences < 0 || maxReferences > 16 || maxOutputTokens < 1) {
            throw new IllegalArgumentException("Invalid action definition");
        }
        input = Map.copyOf(input);
        if (!Set.of("instruction").containsAll(input.keySet())) {
            throw new IllegalArgumentException("Unsupported action input schema");
        }
        Objects.requireNonNull(target);
        Objects.requireNonNull(output);
    }
}
