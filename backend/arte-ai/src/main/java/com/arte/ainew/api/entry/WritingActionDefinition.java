package com.arte.ainew.api.entry;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.DefinitionRef;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Objects;

/**
 * 受信模块发布的写作动作。系统模板仅插值受限的数值参数，文章资料和个人要求进入 USER 消息。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public record WritingActionDefinition(DefinitionRef action, String systemTemplate, int maximumCharacters,
                                      int adjacentTokenLimit, Schema schema, StructuredOutput structuredOutput) {

    public record StructuredOutput(DefinitionRef reference, JsonNode document, boolean enabledForNew,
                                   String targetRangePrefix) {
        public StructuredOutput(DefinitionRef reference, JsonNode document) {
            this(reference, document, true, null);
        }

        public StructuredOutput {
            Objects.requireNonNull(reference).requireType("schema");
            document = Objects.requireNonNull(document).deepCopy();
            ContractChecks.require(targetRangePrefix == null || targetRangePrefix.matches("[A-Za-z0-9_-]{1,64}"), "Invalid fixed target range prefix");
        }

        @Override
        public JsonNode document() {
            return document.deepCopy();
        }
    }

    public WritingActionDefinition(DefinitionRef action, String systemTemplate, int maximumCharacters, int adjacentTokenLimit, Schema schema) {
        this(action, systemTemplate, maximumCharacters, adjacentTokenLimit, schema, null);
    }

    public DefinitionRef outputSchema() {
        return structuredOutput == null ? schema.reference() : structuredOutput.reference();
    }

    private static final String LENGTH = "{{@task.target_chars@}}";

    private static final String COUNT = "{{@task.candidate_count@}}";
    public static final DefinitionRef OUTPUT_SCHEMA = new DefinitionRef("schema", "writing-text", "1");

    public enum Schema {
        TEXT(OUTPUT_SCHEMA), TITLES(new DefinitionRef("schema", "writing-titles", "1")),
        OUTLINE(new DefinitionRef("schema", "writing-outline", "1")),
        INLINE_COMPLETION(new DefinitionRef("schema", "writing-inline-completion", "1")),
        STRUCTURED(new DefinitionRef("schema", "structured-data", "1"));

        private final DefinitionRef reference;

        Schema(DefinitionRef reference) {
            this.reference = reference;
        }

        public DefinitionRef reference() {
            return reference;
        }

        private boolean hasCandidates() {
            return this == TITLES || this == OUTLINE;
        }
    }

    public WritingActionDefinition(DefinitionRef action, String systemTemplate, int maximumCharacters, int adjacentTokenLimit) {
        this(action, systemTemplate, maximumCharacters, adjacentTokenLimit, Schema.TEXT, null);
    }

    public WritingActionDefinition {
        Objects.requireNonNull(action).requireType("action");
        ContractChecks.text(systemTemplate, "systemTemplate", 8192);
        ContractChecks.range(maximumCharacters, "maximumCharacters", 1, 4096);
        ContractChecks.range(adjacentTokenLimit, "adjacentTokenLimit", 0, 100_000);
        Objects.requireNonNull(schema);
        ContractChecks.require((schema == Schema.STRUCTURED) == (structuredOutput != null), "Structured action requires a fixed output schema");
        ContractChecks.require(!systemTemplate.replace(LENGTH, "").replace(schema.hasCandidates() ? COUNT : LENGTH, "").contains("{{@"),
                "Unregistered system template placeholder");
    }

    public Integer candidateCount(Map<String, JsonNode> values) {
        if (!schema.hasCandidates()) return null;
        int count = values.get("candidateCount").asInt();
        ContractChecks.range(count, "candidateCount", 1, 5);
        return count;
    }

    public String systemMessage(Map<String, JsonNode> values) {
        int maximum = values.get("maxCharacters").asInt();
        int minimum = schema.hasCandidates() ? 1 : values.get("minCharacters").asInt();
        ContractChecks.require(minimum >= 1 && maximum >= minimum && maximum <= maximumCharacters, "Invalid writing length");
        String message = systemTemplate.replace(LENGTH, schema.hasCandidates() ? Integer.toString(maximum) : minimum + "–" + maximum);
        return schema.hasCandidates() ? message.replace(COUNT, candidateCount(values).toString()) : message;
    }
}
