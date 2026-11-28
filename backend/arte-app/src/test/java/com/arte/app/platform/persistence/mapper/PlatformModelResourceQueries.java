package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformModelResourceDto;
import com.arte.app.pojo.platform.PlatformModelVersionDto;

import java.util.List;
import java.util.Map;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformModelResourceQueries {
    private final PlatformFixtureSql queries;

    public PlatformModelResourceQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public List<PlatformModelResourceDto> candidates(String tenant, String workspace, String after, int limit) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        args.addValue("after", queries.value(after));
        args.addValue("limit", queries.value(limit));
        String statement = """
                SELECT * FROM arte_ai_model_resource WHERE tenant_id=:tenant AND workspace_id=:workspace AND resource_key >
                :after ORDER BY resource_key LIMIT :limit
                """;
        return queries.sql().query(statement, args, queries.rows(PlatformModelResourceDto.class));
    }

    public PlatformModelResourceDto resource(String key, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        var statement = new StringBuilder("SELECT * FROM arte_ai_model_resource WHERE resource_key=:key");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformModelResourceDto.class)));
    }

    public int insertResource(PlatformModelResourceDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_resourceKey", queries.value(row.getResourceKey()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_resourceId", queries.value(row.getResourceId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        String statement = """
                INSERT INTO arte_ai_model_resource(resource_key,tenant_id,resource_id,workspace_id,payload,version)
                VALUES(:row_resourceKey,:row_tenantId,:row_resourceId,:row_workspaceId,:row_payload,:row_version)
                """;
        return queries.sql().update(statement, args);
    }

    public int replaceResource(PlatformModelResourceDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_resourceKey", queries.value(row.getResourceKey()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_resourceId", queries.value(row.getResourceId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_ai_model_resource SET payload=:row_payload,version=:row_version WHERE resource_key=:row_resourceKey
                AND tenant_id=:row_tenantId AND resource_id=:row_resourceId AND workspace_id=:row_workspaceId AND
                version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public PlatformModelVersionDto binding(String key, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        var statement = new StringBuilder("SELECT * FROM arte_ai_model_version WHERE binding_key=:key");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformModelVersionDto.class)));
    }

    public int insertVersion(PlatformModelVersionDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_bindingKey", queries.value(row.getBindingKey()));
        args.addValue("row_resourceKey", queries.value(row.getResourceKey()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_bindingId", queries.value(row.getBindingId()));
        args.addValue("row_bindingVersion", queries.value(row.getBindingVersion()));
        args.addValue("row_snapshotDigest", queries.value(row.getSnapshotDigest()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        String statement = """
                INSERT INTO
                arte_ai_model_version(binding_key,resource_key,tenant_id,binding_id,binding_version,snapshot_digest,payload)
                VALUES(:row_bindingKey,:row_resourceKey,:row_tenantId,:row_bindingId,:row_bindingVersion,:row_snapshotDigest,:row_payload)
                """;
        return queries.sql().update(statement, args);
    }

    public List<PlatformModelVersionDto> versions(String resourceKey, long size, long offset) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(resourceKey));
        args.addValue("size", queries.value(size));
        args.addValue("offset", queries.value(offset));
        String statement = "SELECT * FROM arte_ai_model_version WHERE resource_key=:key ORDER BY binding_key LIMIT :size OFFSET :offset FOR UPDATE";
        return queries.sql().query(statement, args, queries.rows(PlatformModelVersionDto.class));
    }

    public List<String> currentVersionKeys(String resourceKey) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(resourceKey));
        String statement = "SELECT binding_key FROM arte_ai_model_version WHERE resource_key=:key ORDER BY binding_key LIMIT 10001 FOR UPDATE";
        return queries.sql().query(statement, args, queries.scalar(String.class));
    }

    public Map<String, Object> authority(String key) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        String statement = """
                SELECT definition_type AS "definitionType",definition_id AS "definitionId",definition_version AS
                "definitionVersion",source AS "source",content_digest AS "digest" FROM arte_ai_model_definition_source WHERE
                definition_key=:key FOR UPDATE
                """;
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, new org.springframework.jdbc.core.ColumnMapRowMapper()));
    }

    public int insertAuthority(String key, String type, String id, String version, int source, String digest) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        args.addValue("type", queries.value(type));
        args.addValue("id", queries.value(id));
        args.addValue("version", queries.value(version));
        args.addValue("source", queries.value(source));
        args.addValue("digest", queries.value(digest));
        String statement = """
                INSERT INTO
                arte_ai_model_definition_source(definition_key,definition_type,definition_id,definition_version,source,content_digest)
                VALUES(:key,:type,:id,:version,:source,:digest)
                """;
        return queries.sql().update(statement, args);
    }
}
