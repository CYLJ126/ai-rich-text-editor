package com.arte.ainew.application.entry;

import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.Set;

/**
 * 受信 Action 的固定 JSON 输出子集，不解析外部 Schema URI。业务语义仍由调用模块校验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 13:26 ✾
 */
final class ActionOutputSchema {

    private static final Set<String> KEYS = Set.of("$schema", "$defs", "$ref", "oneOf", "type", "properties", "required", "additionalProperties", "items",
            "minItems", "maxItems", "minLength", "maxLength", "minimum", "maximum", "enum", "const", "description", "title");
    private final JsonNode schema;

    ActionOutputSchema(JsonNode schema) {
        this.schema = schema.deepCopy();
        checkSchema(this.schema, 0, new int[]{0});
    }

    boolean valid(JsonNode value) {
        return bounded(value, 0, new int[]{0}) && check(value, schema, 0);
    }

    private static void checkSchema(JsonNode schema, int depth, int[] count) {
        if (!schema.isObject() || depth > 32 || ++count[0] > 2048 || !KEYS.containsAll(schema.propertyNames())) {
            throw new IllegalArgumentException("Unsupported fixed action output schema");
        }
        String type = schema.path("type").asString("");
        if (!type.isEmpty() && !Set.of("object", "array", "string", "number", "integer", "boolean", "null").contains(type)) {
            throw new IllegalArgumentException("Invalid action output type");
        }
        if (schema.has("properties")) {
            if (!schema.path("properties").isObject()) {
                throw new IllegalArgumentException("Invalid action output properties");
            }
            for (JsonNode property : schema.path("properties")) {
                checkSchema(property, depth + 1, count);
            }
        }
        if (schema.has("$ref")) {
            String reference = schema.path("$ref").asString("");
            if (!reference.startsWith("#/$defs/") || !reference.substring("#/$defs/".length()).matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Only local action schema references are supported");
            }
        }
        if (schema.has("$defs")) {
            if (!schema.path("$defs").isObject()) {
                throw new IllegalArgumentException("Invalid local definitions");
            }
            for (JsonNode definition : schema.path("$defs")) {
                checkSchema(definition, depth + 1, count);
            }
        }
        if (schema.has("oneOf")) {
            if (!schema.path("oneOf").isArray() || schema.path("oneOf").isEmpty() || schema.path("oneOf").size() > 16) {
                throw new IllegalArgumentException("Invalid action schema alternatives");
            }
            for (JsonNode option : schema.path("oneOf")) {
                checkSchema(option, depth + 1, count);
            }
        }
        if (schema.has("items")) {
            checkSchema(schema.path("items"), depth + 1, count);
        }
    }

    private static boolean bounded(JsonNode node, int depth, int[] count) {
        if (depth > 100 || ++count[0] > 50000) {
            return false;
        }
        if (node.isNumber() && !Double.isFinite(node.asDouble())) {
            return false;
        }
        for (JsonNode child : node) {
            if (!bounded(child, depth + 1, count)) {
                return false;
            }
        }
        return true;
    }

    private boolean check(JsonNode value, JsonNode rule, int depth) {
        if (depth > 256) {
            return false;
        }
        if (rule.has("$ref")) {
            String name = rule.path("$ref").asString().substring("#/$defs/".length());
            JsonNode target = schema.path("$defs").path(name);
            if (target.isMissingNode() || !check(value, target, depth + 1)) {
                return false;
            }
        }
        if (rule.has("oneOf")) {
            int matches = 0;
            for (JsonNode option : rule.path("oneOf")) {
                if (check(value, option, depth + 1)) {
                    matches++;
                }
            }
            if (matches != 1) {
                return false;
            }
        }
        String type = rule.path("type").asString("");
        boolean matches = switch (type) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isString();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber();
            case "boolean" -> value.isBoolean();
            case "null" -> value.isNull();
            default -> true;
        };
        if (!matches || rule.has("const") && !rule.path("const").equals(value)) {
            return false;
        }
        if (rule.has("enum")) {
            boolean member = false;
            for (JsonNode item : rule.path("enum")) {
                member |= item.equals(value);
            }
            if (!member) {
                return false;
            }
        }
        if (value.isObject()) {
            for (JsonNode name : rule.path("required")) {
                if (!value.has(name.asString())) {
                    return false;
                }
            }
            JsonNode properties = rule.path("properties");
            Set<String> fields = new HashSet<>(value.propertyNames());
            fields.removeAll(properties.propertyNames());
            if (!fields.isEmpty() && rule.has("additionalProperties") && !rule.path("additionalProperties").asBoolean()) {
                return false;
            }
            for (String key : properties.propertyNames()) {
                if (value.has(key) && !check(value.path(key), properties.path(key), depth + 1)) {
                    return false;
                }
            }
        }
        if (value.isArray()) {
            if (value.size() < rule.path("minItems").asInt(0) || value.size() > rule.path("maxItems").asInt(Integer.MAX_VALUE)) {
                return false;
            }
            if (rule.has("items")) {
                for (JsonNode item : value) {
                    if (!check(item, rule.path("items"), depth + 1)) {
                        return false;
                    }
                }
            }
        }
        if (value.isString() && (value.asString().length() < rule.path("minLength").asInt(0)
                || value.asString().length() > rule.path("maxLength").asInt(Integer.MAX_VALUE))) {
            return false;
        }
        return !value.isNumber() || ((!rule.has("minimum") || value.asDouble() >= rule.path("minimum").asDouble())
                && (!rule.has("maximum") || value.asDouble() <= rule.path("maximum").asDouble()));
    }
}
