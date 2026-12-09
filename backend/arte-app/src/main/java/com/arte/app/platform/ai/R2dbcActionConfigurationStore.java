package com.arte.app.platform.ai;

import com.arte.ai.api.entry.ActionConfigurations.Receipt;
import com.arte.ai.api.entry.ActionConfigurations.Revision;
import com.arte.ai.api.entry.ActionConfigurations.RevisionRef;
import com.arte.ai.api.entry.ActionMessageTemplate;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.persistence.ActionConfigurationStore;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

/**
 * 以 R2DBC 读写个人动作配置、修订及命令回执，动作受理复用配置行锁。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 02:58 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class R2dbcActionConfigurationStore implements ActionConfigurationStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, JsonNode>> OVERRIDES = new TypeReference<>() {};
    private static final String STATE = """
            SELECT configuration_version, active_preset_id, active_revision, active_definition_version, enabled
            FROM arte_ai_action_configuration WHERE id = :id
            """;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;

    public R2dbcActionConfigurationStore(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    @Override
    public Mono<State> state(String id) {
        return database.sql(STATE).bind("id", id).map((row, metadata) -> state(row)).one().defaultIfEmpty(State.EMPTY);
    }

    @Override
    public Mono<Map<String, ActiveConfiguration>> activeConfigurations(Map<String, DefinitionRef> definitionsById) {
        if (definitionsById.isEmpty()) return Mono.just(Map.of());
        return database.sql("""
                        SELECT c.id, c.configuration_version, c.active_preset_id, c.active_revision,
                               c.active_definition_version, c.enabled, r.definition_version, r.overrides_json,
                               r.message_template_json
                        FROM arte_ai_action_configuration c
                        LEFT JOIN arte_ai_action_revision r ON r.configuration_id = c.id
                            AND r.preset_id = c.active_preset_id AND r.preset_revision = c.active_revision
                            AND r.definition_version = c.active_definition_version
                        WHERE c.id IN (:ids)
                        """)
                .bind("ids", definitionsById.keySet()).map((row, metadata) -> {
                    String id = row.get("id", String.class);
                    var definition = definitionsById.get(id);
                    var state = state(row);
                    var revision = definition.version().equals(row.get("definition_version", String.class))
                            ? revision(row, definition.id(), state.active()) : null;
                    return Map.entry(id, new ActiveConfiguration(state, revision));
                }).all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    @Override
    public Mono<State> lock(String id) {
        return transactions.requireWritable().then(database.sql("""
                        INSERT INTO arte_ai_action_configuration (id, configuration_version) VALUES (:id, 0)
                        ON DUPLICATE KEY UPDATE id = id
                        """).bind("id", id).then())
                .then(database.sql(STATE + " FOR UPDATE").bind("id", id).map((row, metadata) -> state(row)).one())
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Action configuration lock is unavailable")));
    }

    @Override
    public Mono<List<History>> history(String id, String entryId, Long before, int limit) {
        var query = database.sql("""
                        SELECT preset_id, preset_revision, definition_version, overrides_json, message_template_json, configuration_version
                        FROM arte_ai_action_revision WHERE configuration_id = :id
                        """ + (before == null ? "" : " AND configuration_version < :before")
                        + " ORDER BY configuration_version DESC LIMIT :limit")
                .bind("id", id).bind("limit", limit);
        if (before != null) query = query.bind("before", before);
        return query.map((row, metadata) -> {
            var ref = new RevisionRef(row.get("preset_id", String.class), row.get("preset_revision", Long.class).toString());
            return new History(row.get("configuration_version", Long.class), revision(row, entryId, ref));
        }).all().collectList();
    }

    @Override
    public Mono<Long> latestRevision(String id, String presetId) {
        return database.sql("""
                        SELECT preset_revision FROM arte_ai_action_revision
                        WHERE configuration_id = :id AND preset_id = :preset ORDER BY preset_revision DESC LIMIT 1
                        """).bind("id", id).bind("preset", presetId).mapValue(Long.class).one();
    }

    @Override
    public Mono<Revision> revision(String id, String entryId, RevisionRef ref) {
        return database.sql("""
                        SELECT definition_version, overrides_json, message_template_json FROM arte_ai_action_revision
                        WHERE configuration_id = :id AND preset_id = :preset AND preset_revision = :revision
                        """).bind("id", id).bind("preset", ref.presetId()).bind("revision", Long.parseLong(ref.presetRevision()))
                .map((row, metadata) -> revision(row, entryId, ref)).one();
    }

    @Override
    public Mono<Void> append(String id, long version, Revision revision) {
        var template = revision.messageTemplate();
        var insert = database.sql("""
                        INSERT INTO arte_ai_action_revision (configuration_id, preset_id, preset_revision, definition_version,
                            overrides_json, message_template_json, configuration_version)
                        VALUES (:id, :preset, :revision, :definition, :overrides, :template, :version)
                        """).bind("id", id).bind("preset", revision.ref().presetId())
                .bind("revision", Long.parseLong(revision.ref().presetRevision())).bind("definition", revision.definitionRef().version())
                .bind("overrides", CanonicalJson.encode(revision.overrides()))
                .bind("version", version);
        insert = template == null ? insert.bindNull("template", String.class) : insert.bind("template", CanonicalJson.encode(template));
        return transactions.requireWritable().then(insert.then());
    }

    @Override
    public Mono<Void> update(String id, State state) {
        var active = state.active();
        var update = database.sql("""
                        UPDATE arte_ai_action_configuration SET configuration_version = :version, active_preset_id = :preset,
                            active_revision = :revision, active_definition_version = :definition, enabled = :enabled WHERE id = :id
                        """).bind("id", id).bind("version", state.version()).bind("enabled", state.enabled());
        update = active == null ? update.bindNull("preset", String.class).bindNull("revision", Long.class)
                : update.bind("preset", active.presetId()).bind("revision", Long.parseLong(active.presetRevision()));
        update = state.definitionVersion() == null ? update.bindNull("definition", String.class)
                : update.bind("definition", state.definitionVersion());
        return transactions.requireWritable().then(update.then());
    }

    @Override
    public Mono<Command> command(String id, String key) {
        return database.sql("""
                        SELECT request_digest, receipt_json FROM arte_ai_action_command
                        WHERE configuration_id = :id AND operation_hash = :operation
                        """).bind("id", id).bind("operation", CanonicalJson.key("action-command", key))
                .map((row, metadata) -> new Command(row.get("request_digest", String.class),
                        JSON.readValue(row.get("receipt_json", String.class), Receipt.class))).one();
    }

    @Override
    public Mono<Void> record(String id, String digest, Receipt receipt) {
        return transactions.requireWritable().then(database.sql("""
                        INSERT INTO arte_ai_action_command (configuration_id, operation_hash, request_digest, receipt_json)
                        VALUES (:id, :operation, :digest, :receipt)
                        """).bind("id", id).bind("operation", CanonicalJson.key("action-command", receipt.operationKey()))
                .bind("digest", digest).bind("receipt", CanonicalJson.encode(receipt)).then());
    }

    private static State state(Row row) {
        String preset = row.get("active_preset_id", String.class);
        var active = preset == null ? null : new RevisionRef(preset, row.get("active_revision", Long.class).toString());
        return new State(row.get("configuration_version", Long.class), active, row.get("active_definition_version", String.class),
                Boolean.TRUE.equals(row.get("enabled", Boolean.class)));
    }

    private static Revision revision(Row row, String entryId, RevisionRef ref) {
        String template = row.get("message_template_json", String.class);
        return new Revision(ref, new DefinitionRef("action", entryId, row.get("definition_version", String.class)),
                JSON.readValue(row.get("overrides_json", String.class), OVERRIDES),
                template == null ? null : JSON.readValue(template, ActionMessageTemplate.Personal.class));
    }
}
