package com.arte.ainew.api.entry;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.DefinitionRef;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 发布动作的个人可调参数，和运行时提示词、权限及费用策略分开。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
public record ActionPresetDefinition(DefinitionRef definitionRef, String title, Map<String, Field> fields,
                                     List<Range> ranges,
                                     @com.fasterxml.jackson.annotation.JsonIgnore ActionMessageTemplate.Editor templateEditor) {

    public ActionPresetDefinition(DefinitionRef definitionRef, String title, Map<String, Field> fields, List<Range> ranges) {
        this(definitionRef, title, fields, ranges, null);
    }

    public ActionPresetDefinition {
        Objects.requireNonNull(definitionRef).requireType("action");
        ContractChecks.text(title, "title", 100);
        fields = Map.copyOf(fields);
        ContractChecks.require(fields.size() <= 16, "Too many action preset fields");
        fields.keySet().forEach(key -> ContractChecks.id(key, "action preset field"));
        ranges = List.copyOf(ranges);
        for (var range : ranges) {
            var lower = fields.get(range.lower());
            var upper = fields.get(range.upper());
            ContractChecks.require(lower != null && upper != null && lower.kind() == Kind.INTEGER && upper.kind() == Kind.INTEGER
                    && lower.defaultValue().asInt() <= upper.defaultValue().asInt(), "Invalid action preset range");
        }
    }

    public enum Kind {INTEGER, BOOLEAN, TEXT}

    public record Range(String lower, String upper) {
    }

    public record Field(String title, Kind kind, JsonNode defaultValue, int min, int max) {
        public Field {
            ContractChecks.text(title, "field title", 100);
            ContractChecks.require(min >= 0 && max >= min && max <= 4096, "Invalid action field bounds");
            ContractChecks.require(accepts(kind, defaultValue, min, max), "Invalid action field default");
        }

        public boolean accepts(JsonNode value) {
            return accepts(kind, value, min, max);
        }

        private static boolean accepts(Kind kind, JsonNode value, int min, int max) {
            if (value == null) return false;
            return switch (Objects.requireNonNull(kind)) {
                case BOOLEAN -> value.isBoolean();
                case INTEGER -> value.isIntegralNumber() && value.canConvertToInt()
                        && value.asInt() >= min && value.asInt() <= max;
                case TEXT -> value.isString() && value.asString().length() >= min && value.asString().length() <= max;
            };
        }
    }
}
