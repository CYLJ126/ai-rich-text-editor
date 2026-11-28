package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformWorkspaceMemberDto;
import com.arte.core.pojo.platform.Scope;

import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformWorkspaceMemberQueries {
    private final PlatformFixtureSql queries;

    public PlatformWorkspaceMemberQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformWorkspaceMemberDto selectMember(Scope scope, String subject, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("scope_tenantId", queries.value(scope.tenantId()));
        args.addValue("scope_workspaceId", queries.value(scope.workspaceId()));
        args.addValue("subject", queries.value(subject));
        var statement = new StringBuilder("SELECT * FROM arte_platform_workspace_member WHERE tenant_id=:scope_tenantId AND workspace_id=:scope_workspaceId AND subject_id=:subject");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformWorkspaceMemberDto.class)));
    }

    public PlatformWorkspaceMemberDto selectScopedId(Scope scope, String id) {
        var args = new MapSqlParameterSource();
        args.addValue("scope_tenantId", queries.value(scope.tenantId()));
        args.addValue("scope_workspaceId", queries.value(scope.workspaceId()));
        args.addValue("id", queries.value(id));
        String statement = """
                SELECT * FROM arte_platform_workspace_member WHERE tenant_id=:scope_tenantId AND workspace_id=:scope_workspaceId
                AND id=:id
                """;
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformWorkspaceMemberDto.class)));
    }

    public long countMembers(Scope scope) {
        var args = new MapSqlParameterSource();
        args.addValue("scope_tenantId", queries.value(scope.tenantId()));
        args.addValue("scope_workspaceId", queries.value(scope.workspaceId()));
        String statement = "SELECT COUNT(*) FROM arte_platform_workspace_member WHERE tenant_id=:scope_tenantId AND workspace_id=:scope_workspaceId";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(Long.class)));
    }

    public List<PlatformWorkspaceMemberDto> pageMembers(Scope scope, long limit, long offset) {
        var args = new MapSqlParameterSource();
        args.addValue("scope_tenantId", queries.value(scope.tenantId()));
        args.addValue("scope_workspaceId", queries.value(scope.workspaceId()));
        args.addValue("limit", queries.value(limit));
        args.addValue("offset", queries.value(offset));
        String statement = """
                SELECT * FROM arte_platform_workspace_member WHERE tenant_id=:scope_tenantId AND workspace_id=:scope_workspaceId
                ORDER BY id LIMIT :limit OFFSET :offset
                """;
        return queries.sql().query(statement, args, queries.rows(PlatformWorkspaceMemberDto.class));
    }

    public int replaceCas(PlatformWorkspaceMemberDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_role", queries.value(row.getRole()));
        args.addValue("row_state", queries.value(row.getState()));
        args.addValue("row_generation", queries.value(row.getGeneration()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_subjectId", queries.value(row.getSubjectId()));
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_platform_workspace_member SET
                role=:row_role,state=:row_state,generation=:row_generation,version=:row_version WHERE tenant_id=:row_tenantId AND
                workspace_id=:row_workspaceId AND subject_id=:row_subjectId AND id=:row_id AND version=:expected AND
                generation<=:row_generation
                """;
        return queries.sql().update(statement, args);
    }

    public int insertFromWorkspace(PlatformWorkspaceMemberDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("row_subjectId", queries.value(row.getSubjectId()));
        args.addValue("row_subjectDigest", queries.value(row.getSubjectDigest()));
        args.addValue("row_role", queries.value(row.getRole()));
        args.addValue("row_state", queries.value(row.getState()));
        args.addValue("row_generation", queries.value(row.getGeneration()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        String statement = """
                INSERT INTO
                arte_platform_workspace_member(id,tenant_id,workspace_id,subject_id,subject_digest,workspace_created_at,role,state,generation,version)
                SELECT
                :row_id,tenant_id,id,:row_subjectId,:row_subjectDigest,created_at,:row_role,:row_state,:row_generation,:row_version
                FROM arte_platform_workspace WHERE tenant_id=:row_tenantId AND id=:row_workspaceId
                """;
        return queries.sql().update(statement, args);
    }

    public List<PlatformWorkspaceMemberDto> selectScopes(List<Scope> scopes, String subject) {
        if (scopes.isEmpty()) return List.of();
        var args = new MapSqlParameterSource();
        args.addValue("subject", queries.value(subject));
        var statement = new StringBuilder("SELECT * FROM arte_platform_workspace_member WHERE");
        var terms = new java.util.StringJoiner(" OR ", " (", ")");
        for (int index = 0; index < scopes.size(); index++) {
            var scope = scopes.get(index);
            terms.add("(tenant_id=:tenant" + index + " AND workspace_id=:workspace" + index + ")");
            args.addValue("tenant" + index, scope.tenantId()).addValue("workspace" + index, scope.workspaceId());
        }
        statement.append(terms);
        statement.append(" AND subject_id=:subject");
        return queries.sql().query(statement.toString(), args, queries.rows(PlatformWorkspaceMemberDto.class));
    }

    public String findOwnedWorkspace(String tenant, String subject) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("subject", queries.value(subject));
        String statement = """
                SELECT workspace_id FROM arte_platform_workspace_member WHERE tenant_id=:tenant AND subject_id=:subject AND
                state=0 AND role=0 ORDER BY workspace_id LIMIT 1 FOR UPDATE
                """;
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(String.class)));
    }

    public int revokeTenantAccess(String tenant, String subject) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("subject", queries.value(subject));
        String statement = """
                UPDATE arte_platform_workspace_member SET state=1,version=version+1 WHERE tenant_id=:tenant AND
                subject_id=:subject AND state=0 AND role<>0
                """;
        return queries.sql().update(statement, args);
    }
}
