package com.arte.ainew.api.entry;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.DefinitionRef;

import java.util.Objects;

/**
 * 受信模块发布的写作动作。系统模板仅插值受限的数值参数，文章资料和个人要求进入 USER 消息。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:40 ✾
 */
public record WritingActionDefinition(DefinitionRef action, String systemTemplate, int maximumCharacters,
                                      int adjacentTokenLimit) {

    private static final String LENGTH = "{{@task.target_chars@}}";

    public static final DefinitionRef OUTPUT_SCHEMA = new DefinitionRef("schema", "writing-text", "1");

    public WritingActionDefinition {
        Objects.requireNonNull(action).requireType("action");
        ContractChecks.text(systemTemplate, "systemTemplate", 8192);
        ContractChecks.range(maximumCharacters, "maximumCharacters", 1, 4096);
        ContractChecks.range(adjacentTokenLimit, "adjacentTokenLimit", 0, 100_000);
        ContractChecks.require(!systemTemplate.replace(LENGTH, "").contains("{{@"),
                "Unregistered system template placeholder");
    }

    public String systemMessage(int minimum, int maximum) {
        ContractChecks.require(minimum >= 1 && maximum >= minimum && maximum <= maximumCharacters, "Invalid writing length");
        return systemTemplate.replace(LENGTH, minimum + "–" + maximum);
    }
}
