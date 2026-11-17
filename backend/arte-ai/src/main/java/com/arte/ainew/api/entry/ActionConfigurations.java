package com.arte.ainew.api.entry;

import com.arte.core.pojo.reference.DefinitionRef;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

/**
 * 个人动作配置及写命令的公共数据契约。版本计数使用十进制字符串。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
public final class ActionConfigurations {

    private ActionConfigurations() {
    }

    public enum Selection {SYSTEM_DEFAULT, PERSONAL}

    public enum VersionFilter {SYSTEM_DEFAULT, PERSONAL, UNAVAILABLE}

    public record RevisionRef(String presetId, String presetRevision) {
    }

    public record Revision(RevisionRef ref, DefinitionRef definitionRef, Map<String, JsonNode> overrides,
                           @JsonInclude(NON_NULL) ActionMessageTemplate.Personal messageTemplate) {
        public Revision(RevisionRef ref, DefinitionRef definitionRef, Map<String, JsonNode> overrides) {
            this(ref, definitionRef, overrides, null);
        }

        public Revision {
            overrides = Map.copyOf(overrides);
        }
    }

    public record Active(Selection selection, DefinitionRef definitionRef, RevisionRef ref, boolean available,
                         @JsonInclude(NON_NULL) Boolean enabled) {
        public Active(Selection selection, DefinitionRef definitionRef, RevisionRef ref, boolean available) {
            this(selection, definitionRef, ref, available, null);
        }

        public boolean enabledForUse() {
            return !Boolean.FALSE.equals(enabled);
        }
    }

    public record Summary(String entryId, String title, Active active, String configurationVersion) {
    }

    public record Page<T>(List<T> records, String nextCursor) {
        public Page {
            records = List.copyOf(records);
        }
    }

    public record Detail(ActionPresetDefinition definition, String configurationVersion, Active active,
                         Page<Revision> history, Revision activeRevision,
                         @JsonInclude(NON_NULL) ActionMessageTemplate.Editor templateEditor) {
    }

    public record Save(String expectedVersion, DefinitionRef definitionRef, String presetId,
                       String fromPresetRevision, Map<String, JsonNode> overrides,
                       @JsonInclude(NON_NULL) ActionMessageTemplate.Mode templateMode,
                       @JsonInclude(NON_NULL) ActionMessageTemplate.Personal messageTemplate) {
        public Save(String expectedVersion, DefinitionRef definitionRef, String presetId,
                    String fromPresetRevision, Map<String, JsonNode> overrides) {
            this(expectedVersion, definitionRef, presetId, fromPresetRevision, overrides, null, null);
        }

        public Save {
            if (messageTemplate != null) messageTemplate = messageTemplate.normalized();
        }
    }

    public record Activate(String expectedVersion, Selection selection, RevisionRef revision) {
    }

    public record Enable(String expectedVersion, boolean enabled) {
    }

    public record Receipt(String operationKey, String configurationVersion, Active active, Revision savedRevision) {
    }
}
