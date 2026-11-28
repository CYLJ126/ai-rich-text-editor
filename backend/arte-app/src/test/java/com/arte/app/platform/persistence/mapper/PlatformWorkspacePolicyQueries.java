package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformWorkspacePolicyDto;
import com.arte.core.pojo.platform.Scope;

import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformWorkspacePolicyQueries {
    private final PlatformFixtureSql queries;

    public PlatformWorkspacePolicyQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformWorkspacePolicyDto selectByScope(String tenantId, String workspaceId) {
        var args = new MapSqlParameterSource();
        args.addValue("tenantId", queries.value(tenantId));
        args.addValue("workspaceId", queries.value(workspaceId));
        String statement = "SELECT * FROM arte_platform_workspace_policy WHERE tenant_id=:tenantId AND workspace_id=:workspaceId";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformWorkspacePolicyDto.class)));
    }

    public PlatformWorkspacePolicyDto selectCurrent(Scope scope) {
        var args = new MapSqlParameterSource();
        args.addValue("scope_tenantId", queries.value(scope.tenantId()));
        args.addValue("scope_workspaceId", queries.value(scope.workspaceId()));
        String statement = """
                SELECT * FROM arte_platform_workspace_policy WHERE tenant_id=:scope_tenantId AND workspace_id=:scope_workspaceId
                FOR UPDATE
                """;
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformWorkspacePolicyDto.class)));
    }

    public List<PlatformWorkspacePolicyDto> selectScopes(List<Scope> scopes) {
        if (scopes.isEmpty()) return List.of();
        var args = new MapSqlParameterSource();
        var statement = new StringBuilder("SELECT * FROM arte_platform_workspace_policy WHERE");
        var terms = new java.util.StringJoiner(" OR ", " (", ")");
        for (int index = 0; index < scopes.size(); index++) {
            var scope = scopes.get(index);
            terms.add("(tenant_id=:tenant" + index + " AND workspace_id=:workspace" + index + ")");
            args.addValue("tenant" + index, scope.tenantId()).addValue("workspace" + index, scope.workspaceId());
        }
        statement.append(terms);
        return queries.sql().query(statement.toString(), args, queries.rows(PlatformWorkspacePolicyDto.class));
    }

    public int insertPolicy(PlatformWorkspacePolicyDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_rules", queries.value(row.getRules()));
        args.addValue("row_policySchemaVersion", queries.value(row.getPolicySchemaVersion()));
        args.addValue("row_rolePresetVersion", queries.value(row.getRolePresetVersion()));
        args.addValue("row_version", queries.value(row.getVersion()));
        String statement = """
                INSERT INTO
                arte_platform_workspace_policy(tenant_id,workspace_id,rules,policy_schema_version,role_preset_version,version)
                VALUES(:row_tenantId,:row_workspaceId,:row_rules,:row_policySchemaVersion,:row_rolePresetVersion,:row_version)
                """;
        return queries.sql().update(statement, args);
    }

    public int replaceCas(PlatformWorkspacePolicyDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_rules", queries.value(row.getRules()));
        args.addValue("row_policySchemaVersion", queries.value(row.getPolicySchemaVersion()));
        args.addValue("row_rolePresetVersion", queries.value(row.getRolePresetVersion()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_platform_workspace_policy SET
                rules=:row_rules,policy_schema_version=:row_policySchemaVersion,role_preset_version=:row_rolePresetVersion,version=:row_version
                WHERE tenant_id=:row_tenantId AND workspace_id=:row_workspaceId AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }
}
