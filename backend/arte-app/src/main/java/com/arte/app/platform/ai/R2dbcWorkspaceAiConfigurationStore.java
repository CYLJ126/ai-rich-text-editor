package com.arte.app.platform.ai;

import com.arte.app.platform.ai.AiControlData.BudgetRules;
import com.arte.app.platform.ai.AiControlData.WorkspaceConfiguration;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.ai.pojo.budget.Money;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;
import java.math.BigDecimal;
import java.util.List;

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

    Mono<BudgetRules> tenantCaps(Scope scope) {
        return tenantCaps(scope, true);
    }

    private Mono<BudgetRules> tenantCaps(Scope scope, boolean lock) {
        return scopeSql(scope, """
                        SELECT payload, version FROM arte_ai_workspace_rate_cap
                        WHERE tenant_id = :tenant AND workspace_id = :workspace
                        """ + (lock ? " FOR SHARE" : "")).map((row, metadata) -> {
                    var value = json.read(row.get("payload", String.class), BudgetRules.class);
                    if (!scope.equals(value.scope()) || value.version() != row.get("version", Long.class)) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    return value;
                }).one().defaultIfEmpty(new BudgetRules(scope, List.of(), 0));
    }

    Mono<Void> writeTenantCaps(BudgetRules caps, long expected) {
        var scope = caps.scope();
        var statement = expected == 0 ? scopeSql(scope, """
                        INSERT INTO arte_ai_workspace_rate_cap (tenant_id, workspace_id, payload, version)
                        VALUES (:tenant, :workspace, :payload, :version)
                        """) : scopeSql(scope, """
                        UPDATE arte_ai_workspace_rate_cap SET payload = :payload, version = :version
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND version = :expected
                        """).bind("expected", expected);
        return writeOne(statement.bind("payload", json.write(caps)).bind("version", caps.version()));
    }

    Mono<BudgetRules> effectiveRules(BudgetRules rules) {
        return effectiveRules(rules, true);
    }

    Mono<BudgetRules> effectiveRules(BudgetRules rules, boolean lock) {
        if (rules.rules().stream().noneMatch(rule -> TenantAiCatalog.tenantReference(rule.rate()))) return Mono.just(rules);
        return tenantCaps(rules.scope(), lock).map(caps -> boundedRules(rules, caps));
    }

    static BudgetRules boundedRules(BudgetRules rules, BudgetRules caps) {
        return new BudgetRules(rules.scope(), rules.rules().stream().map(rule -> {
            if (!TenantAiCatalog.tenantReference(rule.rate())) return rule;
            var approved = caps.rules().stream().filter(cap -> cap.rate().equals(rule.rate())).findFirst().orElse(null);
            BigDecimal limit = BigDecimal.ZERO;
            if (approved != null) {
                if (!approved.limit().currency().equals(rule.limit().currency())) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                limit = approved.limit().amount().min(rule.limit().amount());
            }
            return new AiControlData.BudgetPreset(rule.rate(), new Money(limit, rule.limit().currency()));
        }).toList(), rules.version());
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
