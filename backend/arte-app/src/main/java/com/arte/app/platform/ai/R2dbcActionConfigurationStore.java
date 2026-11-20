package com.arte.app.platform.ai;

import com.arte.ainew.api.entry.ActionConfigurations.RevisionRef;
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore.State;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 在动作受理的 R2DBC 事务内锁定个人动作配置及启用状态。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 02:58 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-action.enabled", "ai-new-execution.enabled"}, havingValue = "true")
public final class R2dbcActionConfigurationStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;

    public R2dbcActionConfigurationStore(DatabaseClient database, PublicTransactionRunner transactions) {
        this.database = database;
        this.transactions = transactions;
    }

    public Mono<State> lock(String id) {
        return transactions.requireWritable().then(database.sql("""
                        INSERT INTO arte_ai_action_configuration (id, configuration_version) VALUES (:id, 0)
                        ON DUPLICATE KEY UPDATE id = id
                        """).bind("id", id).then())
                .then(database.sql("""
                        SELECT configuration_version, active_preset_id, active_revision, active_definition_version, enabled
                        FROM arte_ai_action_configuration WHERE id = :id FOR UPDATE
                        """).bind("id", id).map((row, metadata) -> {
                    String preset = row.get("active_preset_id", String.class);
                    var revision = preset == null ? null : new RevisionRef(preset, row.get("active_revision", Long.class).toString());
                    return new State(row.get("configuration_version", Long.class), revision,
                            row.get("active_definition_version", String.class), Boolean.TRUE.equals(row.get("enabled", Boolean.class)));
                }).one()).switchIfEmpty(Mono.error(new IllegalStateException("Action configuration lock is unavailable")));
    }
}
