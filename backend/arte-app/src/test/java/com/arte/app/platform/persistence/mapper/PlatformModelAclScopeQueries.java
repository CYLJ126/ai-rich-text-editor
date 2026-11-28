package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformModelAclScopeDto;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformModelAclScopeQueries {
    private final PlatformFixtureSql queries;

    public PlatformModelAclScopeQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformModelAclScopeDto scope(String key, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        var statement = new StringBuilder("SELECT * FROM arte_ai_model_acl_scope WHERE scope_key=:key");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformModelAclScopeDto.class)));
    }

    public int insertScope(PlatformModelAclScopeDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_scopeKey", queries.value(row.getScopeKey()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        String statement = """
                INSERT INTO arte_ai_model_acl_scope(scope_key,tenant_id,workspace_id,payload,version)
                VALUES(:row_scopeKey,:row_tenantId,:row_workspaceId,:row_payload,:row_version)
                """;
        return queries.sql().update(statement, args);
    }

    public int replaceScope(PlatformModelAclScopeDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_scopeKey", queries.value(row.getScopeKey()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_ai_model_acl_scope SET payload=:row_payload,version=:row_version WHERE scope_key=:row_scopeKey AND
                tenant_id=:row_tenantId AND workspace_id=:row_workspaceId AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }
}
