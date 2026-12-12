package com.arte.app.platform.ai;

import com.arte.app.platform.ai.AiControlData.BudgetRules;
import com.arte.app.platform.ai.AiControlData.WorkspaceConfiguration;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.pojo.platform.Scope;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import static com.arte.app.platform.ai.R2dbcWorkspaceAiGovernance.error;
import static com.arte.app.platform.ai.R2dbcWorkspaceAiGovernance.writeOne;

/**
 * 读取并更新同一空间的 AI 配置和预算规则，核对快照及写入版本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 13:14 ✾
 */
final class R2dbcWorkspaceAiConfigurationStore {
    private final DatabaseClient database;
    private final PlatformJson json;

    R2dbcWorkspaceAiConfigurationStore(DatabaseClient database, PlatformJson json) {
        this.database = database;
        this.json = json;
    }

    Mono<ConfigurationState> read(Scope scope, boolean lock) {
        String suffix = lock ? " FOR UPDATE" : "";
        Mono<WorkspaceConfiguration> settings = database.sql("""
                        SELECT payload, version FROM arte_ai_workspace_configuration WHERE tenant_id = :tenant AND workspace_id = :space
                        """ + suffix).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).map((row, metadata) -> {
            WorkspaceConfiguration value = json.read(row.get("payload", String.class), WorkspaceConfiguration.class);
            if (!scope.equals(value.scope()) || value.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return value;
        }).one();
        return settings.singleOptional().flatMap(configuration -> budgetRules(scope, lock).singleOptional().map(budget -> {
            if (configuration.isPresent() != budget.isPresent()) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return new ConfigurationState(configuration.orElse(null), budget.orElse(null));
        }));
    }

    Mono<ConfigurationState> completeLockedConfiguration(WorkspaceConfiguration configuration) {
        return budgetRules(configuration.scope(), true)
                .map(rules -> new ConfigurationState(configuration, rules))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
    }

    private Mono<BudgetRules> budgetRules(Scope scope, boolean lock) {
        return database.sql("""
                        SELECT payload, version FROM arte_ai_workspace_budget_rule WHERE tenant_id = :tenant AND workspace_id = :space
                        """ + (lock ? " FOR UPDATE" : "")).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).map((row, metadata) -> {
            BudgetRules value = json.read(row.get("payload", String.class), BudgetRules.class);
            if (!scope.equals(value.scope()) || value.version() != row.get("version", Long.class)) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return value;
        }).one();
    }

    Mono<Void> insert(Scope scope, WorkspaceConfiguration configuration, BudgetRules rules) {
        return writeOne(scopeSql(scope, """
                            INSERT INTO arte_ai_workspace_configuration (tenant_id, workspace_id, payload, version)
                            VALUES (:tenant, :workspace, :payload, 0)
                            """).bind("payload", json.write(configuration))).then(writeOne(scopeSql(scope, """
                            INSERT INTO arte_ai_workspace_budget_rule (tenant_id, workspace_id, payload, version)
                            VALUES (:tenant, :workspace, :payload, 0)
                            """).bind("payload", json.write(rules))));
    }

    Mono<Void> update(Scope scope, WorkspaceConfiguration configuration, long expectedVersion) {
        return writeOne(scopeSql(scope, """
                                UPDATE arte_ai_workspace_configuration SET payload = :payload, version = :version
                                WHERE tenant_id = :tenant AND workspace_id = :workspace AND version = :expected
                                """).bind("payload", json.write(configuration)).bind("version", configuration.version()).bind("expected", expectedVersion));
    }

    Mono<Void> updateRules(Scope scope, BudgetRules proposed, long expectedRuleVersion) {
        return writeOne(scopeSql(scope, """
                        UPDATE arte_ai_workspace_budget_rule SET payload = :payload, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND version = :expected
                        """).bind("payload", json.write(proposed)).bind("version", proposed.version()).bind("expected", expectedRuleVersion));
    }

    private DatabaseClient.GenericExecuteSpec scopeSql(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    /**
     * 同一工作区已配对的 AI 配置与预算规则快照。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 01:02 ✾
     */
    record ConfigurationState(WorkspaceConfiguration configuration, BudgetRules rules) {
    }
}
