package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformWorkspaceDto;
import com.arte.core.pojo.platform.Scope;

import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformWorkspaceQueries {
    private final PlatformFixtureSql queries;

    public PlatformWorkspaceQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    private static final org.springframework.jdbc.core.RowMapper<PlatformWorkspaceDto> CANDIDATE = (row, index) -> {
        var value = new PlatformWorkspaceDto();
        value.setId(row.getString("workspace_id"));
        value.setTenantId(row.getString("tenant_id"));
        value.setCreatedAt(row.getObject("workspace_created_at", java.time.LocalDateTime.class));
        return value;
    };

    public PlatformWorkspaceDto selectScoped(Scope scope, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("scope_tenantId", queries.value(scope.tenantId()));
        args.addValue("scope_workspaceId", queries.value(scope.workspaceId()));
        var statement = new StringBuilder("SELECT * FROM arte_platform_workspace WHERE tenant_id=:scope_tenantId AND id=:scope_workspaceId");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformWorkspaceDto.class)));
    }

    public int replaceCas(PlatformWorkspaceDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_name", queries.value(row.getName()));
        args.addValue("row_description", queries.value(row.getDescription()));
        args.addValue("row_state", queries.value(row.getState()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_authEpoch", queries.value(row.getAuthEpoch()));
        args.addValue("row_updatedAt", queries.value(row.getUpdatedAt()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("expected", queries.value(expected));
        args.addValue("row_createdBy", queries.value(row.getCreatedBy()));
        args.addValue("row_createdAt", queries.value(row.getCreatedAt()));
        String statement = """
                UPDATE arte_platform_workspace SET
                name=:row_name,description=:row_description,state=:row_state,version=:row_version,auth_epoch=:row_authEpoch,updated_at=:row_updatedAt
                WHERE tenant_id=:row_tenantId AND id=:row_id AND version=:expected AND created_by=:row_createdBy AND
                created_at=:row_createdAt AND auth_epoch<=:row_authEpoch AND updated_at<=:row_updatedAt
                """;
        return queries.sql().update(statement, args);
    }

    public List<PlatformWorkspaceDto> selectScopes(List<Scope> scopes) {
        if (scopes.isEmpty()) return List.of();
        var args = new MapSqlParameterSource();
        var statement = new StringBuilder("SELECT * FROM arte_platform_workspace WHERE");
        var terms = new java.util.StringJoiner(" OR ", " (", ")");
        for (int index = 0; index < scopes.size(); index++) {
            var scope = scopes.get(index);
            terms.add("(tenant_id=:tenant" + index + " AND id=:workspace" + index + ")");
            args.addValue("tenant" + index, scope.tenantId()).addValue("workspace" + index, scope.workspaceId());
        }
        statement.append(terms);
        return queries.sql().query(statement.toString(), args, queries.rows(PlatformWorkspaceDto.class));
    }

    public List<PlatformWorkspaceDto> scanCandidates(String subject, String digest, PlatformWorkspaceDto key, int limit, String tenantId) {
        var args = new MapSqlParameterSource();
        args.addValue("digest", queries.value(digest));
        args.addValue("subject", queries.value(subject));
        args.addValue("tenantId", queries.value(tenantId));
        args.addValue("key_createdAt", queries.value(key == null ? null : key.getCreatedAt()));
        args.addValue("key_tenantId", queries.value(key == null ? null : key.getTenantId()));
        args.addValue("key_id", queries.value(key == null ? null : key.getId()));
        args.addValue("limit", queries.value(limit));
        var statement = new StringBuilder("SELECT m.tenant_id,m.workspace_id,m.workspace_created_at FROM arte_platform_workspace_member m WHERE m.subject_digest=:digest AND m.subject_id=:subject");
        if (tenantId != null) {
            statement.append(" AND m.tenant_id=:tenantId");
        }
        if (key != null) {
            statement.append(" AND (m.workspace_created_at<:key_createdAt OR (m.workspace_created_at=:key_createdAt AND (m.tenant_id>:key_tenantId OR (m.tenant_id=:key_tenantId AND m.workspace_id>:key_id))))");
        }
        statement.append(" ORDER BY m.workspace_created_at DESC,m.tenant_id,m.workspace_id LIMIT :limit");
        return queries.sql().query(statement.toString(), args, CANDIDATE);
    }

    public int insert(PlatformWorkspaceDto row) {
        return queries.insert("arte_platform_workspace",
                new String[]{"tenant_id", "id", "name", "description", "state", "created_by", "version",
                "auth_epoch", "created_at", "updated_at"},
                new Object[]{row.getTenantId(), row.getId(), row.getName(), row.getDescription(), row.getState(),
                row.getCreatedBy(), row.getVersion(), row.getAuthEpoch(), row.getCreatedAt(), row.getUpdatedAt()});
    }
}
