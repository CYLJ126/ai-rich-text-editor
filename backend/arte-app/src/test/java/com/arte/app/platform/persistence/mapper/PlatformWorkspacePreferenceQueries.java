package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformWorkspacePreferenceDto;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import java.util.List;

/** JDBC queries used by the platform transaction tests. */
public class PlatformWorkspacePreferenceQueries {
    private final PlatformFixtureSql queries;

    public PlatformWorkspacePreferenceQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformWorkspacePreferenceDto selectCurrent(String subject) {
        var args = new MapSqlParameterSource();
        args.addValue("subject", queries.value(subject));
        String statement = "SELECT * FROM arte_platform_workspace_preference WHERE subject_id=:subject FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformWorkspacePreferenceDto.class)));
    }

    public String selectExternalId(String subject) {
        var args = new MapSqlParameterSource();
        args.addValue("subject", queries.value(subject));
        String statement = "SELECT external_user_id FROM arte_platform_principal_identity WHERE subject_id=:subject AND provider='arte-rbac'";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(String.class)));
    }

    public Long lockAccount(long id) {
        var args = new MapSqlParameterSource();
        args.addValue("id", queries.value(id));
        String statement = "SELECT id FROM arte_rbac_user WHERE id=:id FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(Long.class)));
    }

    public String lockIdentity(String subject, String externalId) {
        var args = new MapSqlParameterSource();
        args.addValue("subject", queries.value(subject));
        args.addValue("externalId", queries.value(externalId));
        String statement = """
                SELECT subject_id FROM arte_platform_principal_identity WHERE subject_id=:subject AND provider='arte-rbac' AND
                external_user_id=:externalId FOR UPDATE
                """;
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(String.class)));
    }

    public int replaceCas(PlatformWorkspacePreferenceDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_startupTenantId", queries.value(row.getStartupTenantId()));
        args.addValue("row_startupWorkspaceId", queries.value(row.getStartupWorkspaceId()));
        args.addValue("row_lastTenantId", queries.value(row.getLastTenantId()));
        args.addValue("row_lastWorkspaceId", queries.value(row.getLastWorkspaceId()));
        args.addValue("row_favorites", queries.value(row.getFavorites()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_subjectId", queries.value(row.getSubjectId()));
        args.addValue("expected", queries.value(expected));
        args.addValue("row_defaultTenantId", queries.value(row.getDefaultTenantId()));
        args.addValue("row_defaultWorkspaceId", queries.value(row.getDefaultWorkspaceId()));
        String statement = """
                UPDATE arte_platform_workspace_preference SET
                startup_tenant_id=:row_startupTenantId,startup_workspace_id=:row_startupWorkspaceId,last_tenant_id=:row_lastTenantId,last_workspace_id=:row_lastWorkspaceId,favorites=:row_favorites,version=:row_version
                WHERE subject_id=:row_subjectId AND version=:expected AND default_tenant_id=:row_defaultTenantId AND
                default_workspace_id=:row_defaultWorkspaceId
                """;
        return queries.sql().update(statement, args);
    }

    public int insert(PlatformWorkspacePreferenceDto row) {
        return queries.insert("arte_platform_workspace_preference",
                new String[]{"subject_id", "default_tenant_id", "default_workspace_id", "startup_tenant_id",
                "startup_workspace_id", "last_tenant_id", "last_workspace_id", "favorites", "version"},
                new Object[]{row.getSubjectId(), row.getDefaultTenantId(), row.getDefaultWorkspaceId(),
                row.getStartupTenantId(), row.getStartupWorkspaceId(), row.getLastTenantId(),
                row.getLastWorkspaceId(), row.getFavorites(), row.getVersion()});
    }

    public PlatformWorkspacePreferenceDto selectById(String id) {
        return DataAccessUtils.singleResult(queries.sql().query("SELECT * FROM arte_platform_workspace_preference WHERE subject_id = :id",
                new MapSqlParameterSource("id", id), queries.rows(PlatformWorkspacePreferenceDto.class)));
    }

    public List<PlatformWorkspacePreferenceDto> selectByIds(java.util.Collection<String> ids) {
        if (ids.isEmpty()) return List.of();
        return queries.sql().query("SELECT * FROM arte_platform_workspace_preference WHERE subject_id IN (:ids)",
                new MapSqlParameterSource("ids", ids), queries.rows(PlatformWorkspacePreferenceDto.class));
    }
}
