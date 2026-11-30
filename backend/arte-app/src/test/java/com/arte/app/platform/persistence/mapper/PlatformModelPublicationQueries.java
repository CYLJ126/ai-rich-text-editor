package com.arte.app.platform.persistence.mapper;


import com.arte.app.platform.fixture.FixtureSql;
import com.arte.app.platform.fixture.SqlArguments;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;

import java.util.List;

/**
 * SQL mappings used by the platform transaction tests.
 */
public class PlatformModelPublicationQueries {
    private final PlatformFixtureSql queries;

    public PlatformModelPublicationQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public record Row(String bindingKey, String digest, String payload) {
    }

    public Row findShared(String tenant, String workspace, String binding, boolean current) {
        var args = new SqlArguments();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        args.addValue("binding", queries.value(binding));
        var statement = new StringBuilder("SELECT p.binding_key,p.digest,p.payload FROM arte_ai_model_publication p JOIN arte_ai_model_use_scope s ON s.resource_key=p.resource_key WHERE s.tenant_id=:tenant AND s.workspace_id=:workspace AND p.binding_key=:binding");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class))));
    }

    public List<Row> listShared(String tenant, String workspace, boolean current) {
        var args = new SqlArguments();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        var statement = new StringBuilder("SELECT p.binding_key,p.digest,p.payload FROM arte_ai_model_publication p JOIN arte_ai_model_use_scope s ON s.resource_key=p.resource_key WHERE s.tenant_id=:tenant AND s.workspace_id=:workspace ORDER BY p.binding_key LIMIT 257");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return queries.sql().query(statement.toString(), args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class)));
    }

    public Row find(String scopeKey, String bindingKey, boolean current) {
        var args = new SqlArguments();
        args.addValue("scopeKey", queries.value(scopeKey));
        args.addValue("bindingKey", queries.value(bindingKey));
        var statement = new StringBuilder("SELECT binding_key,digest,payload FROM arte_ai_model_publication WHERE scope_key=:scopeKey AND binding_key=:bindingKey");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class))));
    }

    public List<Row> list(String scopeKey, boolean current) {
        var args = new SqlArguments();
        args.addValue("scopeKey", queries.value(scopeKey));
        var statement = new StringBuilder("SELECT binding_key,digest,payload FROM arte_ai_model_publication WHERE scope_key=:scopeKey ORDER BY binding_key LIMIT 257");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return queries.sql().query(statement.toString(), args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class)));
    }

    public int insert(String scopeKey, String resourceKey, Row row) {
        var args = new SqlArguments();
        args.addValue("row_bindingKey", queries.value(row.bindingKey()));
        args.addValue("scopeKey", queries.value(scopeKey));
        args.addValue("resourceKey", queries.value(resourceKey));
        args.addValue("row_digest", queries.value(row.digest()));
        args.addValue("row_payload", queries.value(row.payload()));
        String statement = """
                INSERT INTO arte_ai_model_publication(binding_key,scope_key,resource_key,digest,payload)
                VALUES(:row_bindingKey,:scopeKey,:resourceKey,:row_digest,:row_payload)
                """;
        return queries.sql().update(statement, args);
    }
}
