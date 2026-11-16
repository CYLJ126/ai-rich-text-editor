package com.arte.ainew.api.entry;

import com.arte.core.pojo.reference.DefinitionRef;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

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

    public record Revision(RevisionRef ref, DefinitionRef definitionRef, Map<String, JsonNode> overrides) {
        public Revision {
            overrides = Map.copyOf(overrides);
        }
    }

    public record Active(Selection selection, DefinitionRef definitionRef, RevisionRef ref, boolean available) {
    }

    public record Summary(String entryId, String title, Active active) {
    }

    public record Page<T>(List<T> records, String nextCursor) {
        public Page {
            records = List.copyOf(records);
        }
    }

    public record Detail(ActionPresetDefinition definition, String configurationVersion, Active active,
                         Page<Revision> history, Revision activeRevision) {
    }

    public record Save(String expectedVersion, DefinitionRef definitionRef, String presetId,
                       String fromPresetRevision, Map<String, JsonNode> overrides) {
    }

    public record Activate(String expectedVersion, Selection selection, RevisionRef revision) {
    }

    public record Receipt(String operationKey, String configurationVersion, Active active, Revision savedRevision) {
    }
}
