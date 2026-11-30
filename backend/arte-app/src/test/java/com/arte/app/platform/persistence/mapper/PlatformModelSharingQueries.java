package com.arte.app.platform.persistence.mapper;

import com.arte.app.platform.fixture.FixtureSql;
import com.arte.app.platform.fixture.SqlArguments;
import com.arte.core.pojo.platform.Scope;

import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;

/**
 * SQL mappings used by the platform transaction tests.
 */
public class PlatformModelSharingQueries {
    private final PlatformFixtureSql queries;

    public PlatformModelSharingQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public record Row(String resourceKey, String tenantId, long version, String payload) {
    }

    public Row find(String key, boolean current) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        var statement = new StringBuilder("SELECT resource_key,tenant_id,version,payload FROM arte_ai_model_sharing WHERE resource_key=:key");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class))));
    }

    public List<Scope> scopes(String key, boolean current) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        var statement = new StringBuilder("SELECT tenant_id,workspace_id FROM arte_ai_model_use_scope WHERE resource_key=:key ORDER BY workspace_id");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return queries.sql().query(statement.toString(), args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Scope.class)));
    }

    public List<Row> tenantRows(String tenant, boolean current) {
        var args = new SqlArguments();
        args.addValue("tenant", queries.value(tenant));
        var statement = new StringBuilder("SELECT resource_key,tenant_id,version,payload FROM arte_ai_model_sharing WHERE tenant_id=:tenant ORDER BY resource_key LIMIT 257");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return queries.sql().query(statement.toString(), args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class)));
    }

    public int insert(Row row) {
        var args = new SqlArguments();
        args.addValue("row_resourceKey", queries.value(row.resourceKey()));
        args.addValue("row_tenantId", queries.value(row.tenantId()));
        args.addValue("row_version", queries.value(row.version()));
        args.addValue("row_payload", queries.value(row.payload()));
        String statement = """
                INSERT INTO arte_ai_model_sharing(resource_key,tenant_id,version,payload)
                VALUES(:row_resourceKey,:row_tenantId,:row_version,:row_payload)
                """;
        return queries.sql().update(statement, args);
    }

    public int replace(Row row, long expected) {
        var args = new SqlArguments();
        args.addValue("row_version", queries.value(row.version()));
        args.addValue("row_payload", queries.value(row.payload()));
        args.addValue("row_resourceKey", queries.value(row.resourceKey()));
        args.addValue("row_tenantId", queries.value(row.tenantId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_ai_model_sharing SET version=:row_version,payload=:row_payload WHERE resource_key=:row_resourceKey
                AND tenant_id=:row_tenantId AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public int clearScopes(String key) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        String statement = "DELETE FROM arte_ai_model_use_scope WHERE resource_key=:key";
        return queries.sql().update(statement, args);
    }

    public int insertScope(String key, String tenant, String workspace) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        String statement = "INSERT INTO arte_ai_model_use_scope(resource_key,tenant_id,workspace_id) VALUES(:key,:tenant,:workspace)";
        return queries.sql().update(statement, args);
    }
}
