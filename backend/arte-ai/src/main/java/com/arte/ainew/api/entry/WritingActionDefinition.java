package com.arte.ainew.api.entry;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.DefinitionRef;

import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

/**
 * 受信模块发布的写作动作。系统模板仅插值受限的数值参数，文章资料和个人要求进入 USER 消息。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public record WritingActionDefinition(DefinitionRef action, String systemTemplate, int maximumCharacters,
                                      int adjacentTokenLimit, Schema schema) {

    private static final String LENGTH = "{{@task.target_chars@}}";

    private static final String COUNT = "{{@task.candidate_count@}}";
    public static final DefinitionRef OUTPUT_SCHEMA = new DefinitionRef("schema", "writing-text", "1");

    public enum Schema {
        TEXT(OUTPUT_SCHEMA), TITLES(new DefinitionRef("schema", "writing-titles", "1")),
        OUTLINE(new DefinitionRef("schema", "writing-outline", "1"));

        private final DefinitionRef reference;

        Schema(DefinitionRef reference) {
            this.reference = reference;
        }

        public DefinitionRef reference() {
            return reference;
        }
    }

    public WritingActionDefinition(DefinitionRef action, String systemTemplate, int maximumCharacters, int adjacentTokenLimit) {
        this(action, systemTemplate, maximumCharacters, adjacentTokenLimit, Schema.TEXT);
    }

    public WritingActionDefinition {
        Objects.requireNonNull(action).requireType("action");
        ContractChecks.text(systemTemplate, "systemTemplate", 8192);
        ContractChecks.range(maximumCharacters, "maximumCharacters", 1, 4096);
        ContractChecks.range(adjacentTokenLimit, "adjacentTokenLimit", 0, 100_000);
        Objects.requireNonNull(schema);
        ContractChecks.require(!systemTemplate.replace(LENGTH, "").replace(schema != Schema.TEXT ? COUNT : LENGTH, "").contains("{{@"),
                "Unregistered system template placeholder");
    }

    public Integer candidateCount(Map<String, JsonNode> values) {
        if (schema == Schema.TEXT) return null;
        int count = values.get("candidateCount").asInt();
        ContractChecks.range(count, "candidateCount", 1, 5);
        return count;
    }

    public String systemMessage(Map<String, JsonNode> values) {
        int maximum = values.get("maxCharacters").asInt();
        int minimum = schema == Schema.TEXT ? values.get("minCharacters").asInt() : 1;
        ContractChecks.require(minimum >= 1 && maximum >= minimum && maximum <= maximumCharacters, "Invalid writing length");
        String message = systemTemplate.replace(LENGTH, schema == Schema.TEXT ? minimum + "–" + maximum : Integer.toString(maximum));
        return schema == Schema.TEXT ? message : message.replace(COUNT, candidateCount(values).toString());
    }
}
