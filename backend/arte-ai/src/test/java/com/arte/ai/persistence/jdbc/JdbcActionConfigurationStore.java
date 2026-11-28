package com.arte.ai.persistence.jdbc;

import com.arte.ai.application.entry.ActionConfigurationService.SynchronousConfigurationStore;
import com.arte.ai.api.entry.ActionConfigurations.Receipt;
import com.arte.ai.api.entry.ActionConfigurations.Revision;
import com.arte.ai.api.entry.ActionConfigurations.RevisionRef;
import com.arte.ai.api.entry.ActionMessageTemplate;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.ActionConfigurationStore;
import com.arte.ai.spi.persistence.ActionConfigurationStore.Command;
import com.arte.ai.spi.persistence.ActionConfigurationStore.History;
import com.arte.ai.spi.persistence.ActionConfigurationStore.State;
import com.arte.core.pojo.reference.DefinitionRef;
import org.springframework.jdbc.core.JdbcTemplate;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

/**
 * 个人配置 JDBC 存储
 * <p>
 * 调用方在同一数据源的授权事务中执行写入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
public final class JdbcActionConfigurationStore implements SynchronousConfigurationStore {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, JsonNode>> OVERRIDES = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;

    public JdbcActionConfigurationStore(DataSource source) {
        jdbc = new JdbcTemplate(source);
    }

    /** 兼容调用在其 JDBC 事务线程中订阅，SQL 操作不切换线程。 */
    public ActionConfigurationStore reactiveView() {
        return new ActionConfigurationStore() {
            public Mono<State> state(String id) {
                return Mono.fromCallable(() -> JdbcActionConfigurationStore.this.state(id));
            }

            public Mono<State> lock(String id) {
                return Mono.fromCallable(() -> JdbcActionConfigurationStore.this.lock(id));
            }

            public Mono<List<History>> history(String id, String entryId, Long before, int limit) {
                return Mono.fromCallable(() -> JdbcActionConfigurationStore.this.history(id, entryId, before, limit));
            }

            public Mono<Long> latestRevision(String id, String presetId) {
                return Mono.fromCallable(() -> JdbcActionConfigurationStore.this.latestRevision(id, presetId));
            }

            public Mono<Revision> revision(String id, String entryId, RevisionRef ref) {
                return Mono.fromCallable(() -> JdbcActionConfigurationStore.this.revision(id, entryId, ref));
            }

            public Mono<Void> append(String id, long version, Revision revision) {
                return Mono.fromRunnable(() -> JdbcActionConfigurationStore.this.append(id, version, revision));
            }

            public Mono<Void> update(String id, State state) {
                return Mono.fromRunnable(() -> JdbcActionConfigurationStore.this.update(id, state));
            }

            public Mono<Command> command(String id, String key) {
                return Mono.fromCallable(() -> JdbcActionConfigurationStore.this.command(id, key));
            }

            public Mono<Void> record(String id, String digest, Receipt receipt) {
                return Mono.fromRunnable(() -> JdbcActionConfigurationStore.this.record(id, digest, receipt));
            }
        };
    }

    public State state(String id) {
        return state(id, false);
    }

    public State lock(String id) {
        jdbc.update("INSERT INTO arte_ai_action_configuration (id, configuration_version) VALUES (?, 0) ON DUPLICATE KEY UPDATE id = id", id);
        return state(id, true);
    }

    private State state(String id, boolean lock) {
        var rows = jdbc.query("SELECT configuration_version, active_preset_id, active_revision, active_definition_version, enabled "
                        + "FROM arte_ai_action_configuration WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> {
                    String preset = rs.getString("active_preset_id");
                    return new State(rs.getLong("configuration_version"),
                            preset == null ? null : new RevisionRef(preset, rs.getString("active_revision")),
                            rs.getString("active_definition_version"), rs.getBoolean("enabled"));
                }, id);
        return rows.isEmpty() ? State.EMPTY : rows.getFirst();
    }

    public List<History> history(String id, String entryId, Long before, int limit) {
        return jdbc.query("""
                        SELECT preset_id, preset_revision, definition_version, overrides_json, message_template_json, configuration_version
                        FROM arte_ai_action_revision WHERE configuration_id = ?
                        """ + (before == null ? "" : " AND configuration_version < ?") + " ORDER BY configuration_version DESC LIMIT ?",
                (rs, row) -> new History(rs.getLong("configuration_version"), revision(entryId, rs.getString("preset_id"),
                        rs.getString("preset_revision"), rs.getString("definition_version"), rs.getString("overrides_json"), rs.getString("message_template_json"))),
                before == null ? new Object[]{id, limit} : new Object[]{id, before, limit});
    }

    public Long latestRevision(String id, String presetId) {
        return jdbc.queryForObject("SELECT MAX(preset_revision) FROM arte_ai_action_revision WHERE configuration_id = ? AND preset_id = ?",
                Long.class, id, presetId);
    }

    public Revision revision(String id, String entryId, RevisionRef ref) {
        var rows = jdbc.query("""
                        SELECT definition_version, overrides_json, message_template_json FROM arte_ai_action_revision
                        WHERE configuration_id = ? AND preset_id = ? AND preset_revision = ?
                        """, (rs, row) -> revision(entryId, ref.presetId(), ref.presetRevision(),
                        rs.getString("definition_version"), rs.getString("overrides_json"), rs.getString("message_template_json")),
                id, ref.presetId(), Long.parseLong(ref.presetRevision()));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Revision revision(String entryId, String presetId, String revision, String version, String json, String template) {
        return new Revision(new RevisionRef(presetId, revision), new DefinitionRef("action", entryId, version),
                JSON.readValue(json, OVERRIDES), template == null ? null : JSON.readValue(template, ActionMessageTemplate.Personal.class));
    }

    public void append(String id, long version, Revision revision) {
        jdbc.update("""
                        INSERT INTO arte_ai_action_revision (configuration_id, preset_id, preset_revision, definition_version, overrides_json, message_template_json, configuration_version)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, id, revision.ref().presetId(), Long.parseLong(revision.ref().presetRevision()), revision.definitionRef().version(),
                CanonicalJson.encode(revision.overrides()),
                revision.messageTemplate() == null ? null : CanonicalJson.encode(revision.messageTemplate()), version);
    }

    public void update(String id, State state) {
        jdbc.update("""
                        UPDATE arte_ai_action_configuration SET configuration_version = ?, active_preset_id = ?, active_revision = ?, active_definition_version = ?, enabled = ?
                        WHERE id = ?
                        """, state.version(), state.active() == null ? null : state.active().presetId(),
                state.active() == null ? null : Long.parseLong(state.active().presetRevision()), state.definitionVersion(), state.enabled(), id);
    }

    public Command command(String id, String key) {
        var rows = jdbc.query("SELECT request_digest, receipt_json FROM arte_ai_action_command WHERE configuration_id = ? AND operation_hash = ?",
                (rs, row) -> new Command(rs.getString("request_digest"), JSON.readValue(rs.getString("receipt_json"), Receipt.class)),
                id, CanonicalJson.key("action-command", key));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public void record(String id, String digest, Receipt receipt) {
        jdbc.update("INSERT INTO arte_ai_action_command (configuration_id, operation_hash, request_digest, receipt_json) VALUES (?, ?, ?, ?)",
                id, CanonicalJson.key("action-command", receipt.operationKey()), digest, CanonicalJson.encode(receipt));
    }
}
