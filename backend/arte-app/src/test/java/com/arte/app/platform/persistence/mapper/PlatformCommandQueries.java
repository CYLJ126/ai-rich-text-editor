package com.arte.app.platform.persistence.mapper;

import com.arte.app.platform.persistence.entity.PlatformCommandFixtureRow;
import com.arte.app.pojo.platform.PlatformCommandDto;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformCommandQueries {
    private final PlatformFixtureSql queries;

    public PlatformCommandQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformCommandFixtureRow selectIdentity(String digest, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("digest", queries.value(digest));
        var statement = new StringBuilder("SELECT * FROM arte_platform_command WHERE identity_digest=:digest");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformCommandFixtureRow.class)));
    }

    public int replaceCas(PlatformCommandDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_receipt", queries.value(row.getReceipt()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_operationId", queries.value(row.getOperationId()));
        args.addValue("row_identityDigest", queries.value(row.getIdentityDigest()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_platform_command SET receipt=:row_receipt,version=:row_version WHERE operation_id=:row_operationId
                AND identity_digest=:row_identityDigest AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public int insert(PlatformCommandFixtureRow row) {
        return queries.insert("arte_platform_command",
                new String[]{"operation_id", "identity_digest", "actor_id", "tenant_id", "workspace_id",
                "command_type", "operation_key", "request_digest", "result_schema", "receipt", "version"},
                new Object[]{row.getOperationId(), row.getIdentityDigest(), row.getActorId(), row.getTenantId(),
                row.getWorkspaceId(), row.getCommandType(), row.getOperationKey(), row.getRequestDigest(),
                row.getResultSchema(), row.getReceipt(), row.getVersion()});
    }

    public PlatformCommandFixtureRow selectById(String id) {
        return DataAccessUtils.singleResult(queries.sql().query("SELECT * FROM arte_platform_command WHERE operation_id = :id",
                new MapSqlParameterSource("id", id), queries.rows(PlatformCommandFixtureRow.class)));
    }
}
