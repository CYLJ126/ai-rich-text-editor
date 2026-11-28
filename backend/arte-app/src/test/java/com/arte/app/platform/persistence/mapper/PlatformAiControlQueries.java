package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformAiControlRow;

import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformAiControlQueries implements PlatformAiControlRows {
    private final PlatformFixtureSql queries;

    public PlatformAiControlQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public int insertRevision(long version, String payload, String actor) {
        var args = new MapSqlParameterSource();
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        args.addValue("actor", queries.value(actor));
        String statement = """
                INSERT INTO arte_ai_control_revision(version,payload,published_by,published_at)
                VALUES(:version,:payload,:actor,CURRENT_TIMESTAMP(6))
                """;
        return queries.sql().update(statement, args);
    }

    public int insertRules(PlatformAiControlRow row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        String statement = """
                INSERT INTO arte_ai_workspace_budget_rule(tenant_id,workspace_id,payload,version)
                VALUES(:row_tenantId,:row_workspaceId,:row_payload,:row_version)
                """;
        return queries.sql().update(statement, args);
    }

    public int insertWorkspace(PlatformAiControlRow row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        String statement = """
                INSERT INTO arte_ai_workspace_configuration(tenant_id,workspace_id,payload,version)
                VALUES(:row_tenantId,:row_workspaceId,:row_payload,:row_version)
                """;
        return queries.sql().update(statement, args);
    }

    public int insertBudget(PlatformAiControlRow row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_budgetRef", queries.value(row.getBudgetRef()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_subjectId", queries.value(row.getSubjectId()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        String statement = """
                INSERT INTO arte_ai_budget_definition(budget_ref,tenant_id,workspace_id,subject_id,payload,version)
                VALUES(:row_budgetRef,:row_tenantId,:row_workspaceId,:row_subjectId,:row_payload,:row_version)
                """;
        return queries.sql().update(statement, args);
    }

    public int insertAccount(String key, String owner, String payload) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        args.addValue("owner", queries.value(owner));
        args.addValue("payload", queries.value(payload));
        String statement = "INSERT INTO arte_ai_account(id_key,owner_key,workspace_snapshot) VALUES(:key,:owner,:payload)";
        return queries.sql().update(statement, args);
    }

    public int replaceAccount(String key, String owner, String payload) {
        var args = new MapSqlParameterSource();
        args.addValue("payload", queries.value(payload));
        args.addValue("key", queries.value(key));
        args.addValue("owner", queries.value(owner));
        String statement = "UPDATE arte_ai_account SET workspace_snapshot=:payload WHERE id_key=:key AND owner_key=:owner";
        return queries.sql().update(statement, args);
    }

    public int replaceBudget(PlatformAiControlRow row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_budgetRef", queries.value(row.getBudgetRef()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_ai_budget_definition SET payload=:row_payload,version=:row_version WHERE budget_ref=:row_budgetRef
                AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public int replaceWorkspace(PlatformAiControlRow row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_ai_workspace_configuration SET payload=:row_payload,version=:row_version WHERE
                tenant_id=:row_tenantId AND workspace_id=:row_workspaceId AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public int replaceRules(PlatformAiControlRow row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_ai_workspace_budget_rule SET payload=:row_payload,version=:row_version WHERE tenant_id=:row_tenantId
                AND workspace_id=:row_workspaceId AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public Long head(boolean lock) {
        var args = new MapSqlParameterSource();
        var statement = new StringBuilder("SELECT version FROM arte_ai_control_head WHERE id=1");
        if (lock) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.scalar(Long.class)));
    }

    public PlatformAiControlRow modelEgress(boolean lock) {
        var args = new MapSqlParameterSource();
        var statement = new StringBuilder("SELECT version,payload FROM arte_ai_model_egress_policy WHERE id=1");
        if (lock) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformAiControlRow.class)));
    }

    public int replaceModelEgress(long expected, long version, String payload) {
        var args = new MapSqlParameterSource();
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        args.addValue("expected", queries.value(expected));
        String statement = "UPDATE arte_ai_model_egress_policy SET version=:version,payload=:payload WHERE id=1 AND version=:expected";
        return queries.sql().update(statement, args);
    }

    public Long headCurrent() {
        var args = new MapSqlParameterSource();
        var statement = new StringBuilder("SELECT version FROM arte_ai_control_head WHERE id=1");
        if (queries.mysql()) {
            statement.append(" FOR SHARE");
        }
        if (!queries.mysql()) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.scalar(Long.class)));
    }

    public String revision(long version) {
        var args = new MapSqlParameterSource();
        args.addValue("version", queries.value(version));
        String statement = "SELECT payload FROM arte_ai_control_revision WHERE version=:version";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(String.class)));
    }

    public int advance(long expected, long version) {
        var args = new MapSqlParameterSource();
        args.addValue("version", queries.value(version));
        args.addValue("expected", queries.value(expected));
        String statement = "UPDATE arte_ai_control_head SET version=:version WHERE id=1 AND version=:expected";
        return queries.sql().update(statement, args);
    }

    public PlatformAiControlRow workspace(String tenant, String workspace) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        String statement = "SELECT * FROM arte_ai_workspace_configuration WHERE tenant_id=:tenant AND workspace_id=:workspace FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformAiControlRow.class)));
    }

    public PlatformAiControlRow workspaceRead(String tenant, String workspace) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        String statement = "SELECT * FROM arte_ai_workspace_configuration WHERE tenant_id=:tenant AND workspace_id=:workspace";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformAiControlRow.class)));
    }

    public PlatformAiControlRow rules(String tenant, String workspace, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        var statement = new StringBuilder("SELECT * FROM arte_ai_workspace_budget_rule WHERE tenant_id=:tenant AND workspace_id=:workspace");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformAiControlRow.class)));
    }

    public int rulesSafety() {
        var args = new MapSqlParameterSource();
        String statement = "SELECT COUNT(*) FROM arte_ai_workspace_budget_rule WHERE 1=0";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(Integer.class)));
    }

    public List<PlatformAiControlRow> budgetsRead(String tenant, String workspace, String subject) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        args.addValue("subject", queries.value(subject));
        String statement = """
                SELECT * FROM arte_ai_budget_definition WHERE tenant_id=:tenant AND workspace_id=:workspace AND
                subject_id=:subject ORDER BY budget_ref
                """;
        return queries.sql().query(statement, args, queries.rows(PlatformAiControlRow.class));
    }

    public List<PlatformAiControlRow> budgets(String tenant, String workspace, String subject) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        args.addValue("subject", queries.value(subject));
        String statement = """
                SELECT * FROM arte_ai_budget_definition WHERE tenant_id=:tenant AND workspace_id=:workspace AND
                subject_id=:subject ORDER BY budget_ref FOR UPDATE
                """;
        return queries.sql().query(statement, args, queries.rows(PlatformAiControlRow.class));
    }

    public List<PlatformAiControlRow> workspaceBudgets(String tenant, String workspace) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        String statement = """
                SELECT * FROM arte_ai_budget_definition WHERE tenant_id=:tenant AND workspace_id=:workspace ORDER BY budget_ref
                FOR UPDATE
                """;
        return queries.sql().query(statement, args, queries.rows(PlatformAiControlRow.class));
    }

    public String account(String key, String owner) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        args.addValue("owner", queries.value(owner));
        String statement = "SELECT workspace_snapshot FROM arte_ai_account WHERE id_key=:key AND owner_key=:owner FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(String.class)));
    }
}
