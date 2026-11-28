package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformTenantDto;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import java.util.List;

/** JDBC queries used by the platform transaction tests. */
public class PlatformTenantQueries {
    private final PlatformFixtureSql queries;

    public PlatformTenantQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformTenantDto selectPersonal(String subject, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("subject", queries.value(subject));
        var statement = new StringBuilder("SELECT * FROM arte_platform_tenant WHERE personal_subject_id=:subject");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformTenantDto.class)));
    }

    public PlatformTenantDto selectCurrent(String id) {
        var args = new MapSqlParameterSource();
        args.addValue("id", queries.value(id));
        String statement = "SELECT * FROM arte_platform_tenant WHERE id=:id FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformTenantDto.class)));
    }

    public String selectClosureOperation(String tenant, String workspace, String operation) {
        var args = new MapSqlParameterSource();
        args.addValue("tenant", queries.value(tenant));
        args.addValue("workspace", queries.value(workspace));
        args.addValue("operation", queries.value(operation));
        String statement = """
                SELECT id FROM arte_platform_workspace_closure WHERE tenant_id=:tenant AND workspace_id=:workspace AND
                id=:operation FOR UPDATE
                """;
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(String.class)));
    }

    public int replaceCas(PlatformTenantDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_name", queries.value(row.getName()));
        args.addValue("row_state", queries.value(row.getState()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_authEpoch", queries.value(row.getAuthEpoch()));
        args.addValue("row_updatedAt", queries.value(row.getUpdatedAt()));
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("expected", queries.value(expected));
        args.addValue("row_type", queries.value(row.getType()));
        args.addValue("row_personalSubjectId", queries.value(row.getPersonalSubjectId()));
        args.addValue("row_createdBy", queries.value(row.getCreatedBy()));
        args.addValue("row_createdAt", queries.value(row.getCreatedAt()));
        String statement = """
                UPDATE arte_platform_tenant SET
                name=:row_name,state=:row_state,version=:row_version,auth_epoch=:row_authEpoch,updated_at=:row_updatedAt WHERE
                id=:row_id AND version=:expected AND type=:row_type AND (personal_subject_id=:row_personalSubjectId OR
                (personal_subject_id IS NULL AND :row_personalSubjectId IS NULL)) AND created_by=:row_createdBy AND
                created_at=:row_createdAt AND auth_epoch<=:row_authEpoch AND updated_at<=:row_updatedAt
                """;
        return queries.sql().update(statement, args);
    }

    public int insert(PlatformTenantDto row) {
        return queries.insert("arte_platform_tenant",
                new String[]{"id", "name", "type", "personal_subject_id", "state", "created_by", "version",
                "auth_epoch", "created_at", "updated_at"},
                new Object[]{row.getId(), row.getName(), row.getType(), row.getPersonalSubjectId(), row.getState(),
                row.getCreatedBy(), row.getVersion(), row.getAuthEpoch(), row.getCreatedAt(), row.getUpdatedAt()});
    }

    public PlatformTenantDto selectById(String id) {
        return DataAccessUtils.singleResult(queries.sql().query("SELECT * FROM arte_platform_tenant WHERE id = :id",
                new MapSqlParameterSource("id", id), queries.rows(PlatformTenantDto.class)));
    }

    public List<PlatformTenantDto> selectByIds(java.util.Collection<String> ids) {
        if (ids.isEmpty()) return List.of();
        return queries.sql().query("SELECT * FROM arte_platform_tenant WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", ids), queries.rows(PlatformTenantDto.class));
    }
}
