package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformResourceAccessDto;
import com.arte.app.pojo.platform.PlatformResourceGrantDto;

import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformResourceAclQueries {
    private final PlatformFixtureSql queries;

    public PlatformResourceAclQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformResourceAccessDto access(String key, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        var statement = new StringBuilder("SELECT * FROM arte_platform_resource_access WHERE resource_key=:key");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformResourceAccessDto.class)));
    }

    public int insertAccess(PlatformResourceAccessDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_resourceKey", queries.value(row.getResourceKey()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_resourceType", queries.value(row.getResourceType()));
        args.addValue("row_resourceId", queries.value(row.getResourceId()));
        args.addValue("row_workspaceId", queries.value(row.getWorkspaceId()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_aclVersion", queries.value(row.getAclVersion()));
        String statement = """
                INSERT INTO
                arte_platform_resource_access(resource_key,tenant_id,resource_type,resource_id,workspace_id,payload,acl_version)
                VALUES(:row_resourceKey,:row_tenantId,:row_resourceType,:row_resourceId,:row_workspaceId,:row_payload,:row_aclVersion)
                """;
        return queries.sql().update(statement, args);
    }

    public int replaceAccess(PlatformResourceAccessDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_aclVersion", queries.value(row.getAclVersion()));
        args.addValue("row_resourceKey", queries.value(row.getResourceKey()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_resourceType", queries.value(row.getResourceType()));
        args.addValue("row_resourceId", queries.value(row.getResourceId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_platform_resource_access SET payload=:row_payload,acl_version=:row_aclVersion WHERE
                resource_key=:row_resourceKey AND tenant_id=:row_tenantId AND resource_type=:row_resourceType AND
                resource_id=:row_resourceId AND acl_version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public List<String> currentGrantIds(String key) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        String statement = "SELECT id FROM arte_platform_resource_grant WHERE resource_key=:key ORDER BY id LIMIT 10001 FOR UPDATE";
        return queries.sql().query(statement, args, queries.scalar(String.class));
    }

    public long countGrants(String key) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        String statement = "SELECT COUNT(*) FROM arte_platform_resource_grant WHERE resource_key=:key";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(Long.class)));
    }

    public List<PlatformResourceGrantDto> grants(String key, long size, long offset, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        args.addValue("size", queries.value(size));
        args.addValue("offset", queries.value(offset));
        var statement = new StringBuilder("SELECT * FROM arte_platform_resource_grant WHERE resource_key=:key ORDER BY id LIMIT :size OFFSET :offset");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return queries.sql().query(statement.toString(), args, queries.rows(PlatformResourceGrantDto.class));
    }

    public PlatformResourceGrantDto grant(String key, String id, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("key", queries.value(key));
        args.addValue("id", queries.value(id));
        var statement = new StringBuilder("SELECT * FROM arte_platform_resource_grant WHERE resource_key=:key AND id=:id");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformResourceGrantDto.class)));
    }

    public int insertGrant(PlatformResourceGrantDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("row_resourceKey", queries.value(row.getResourceKey()));
        args.addValue("row_sourceIdentityDigest", queries.value(row.getSourceIdentityDigest()));
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        String statement = """
                INSERT INTO arte_platform_resource_grant(id,resource_key,source_identity_digest,payload,version)
                VALUES(:row_id,:row_resourceKey,:row_sourceIdentityDigest,:row_payload,:row_version)
                """;
        return queries.sql().update(statement, args);
    }

    public int replaceGrant(PlatformResourceGrantDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_payload", queries.value(row.getPayload()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_resourceKey", queries.value(row.getResourceKey()));
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("row_sourceIdentityDigest", queries.value(row.getSourceIdentityDigest()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_platform_resource_grant SET payload=:row_payload,version=:row_version WHERE
                resource_key=:row_resourceKey AND id=:row_id AND source_identity_digest=:row_sourceIdentityDigest AND
                version=:expected
                """;
        return queries.sql().update(statement, args);
    }
}
