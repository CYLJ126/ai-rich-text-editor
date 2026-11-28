package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformAuditSinkDto;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformAuditQueries {
    private final PlatformFixtureSql queries;

    public PlatformAuditQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public int insert(PlatformAuditSinkDto row) {
        return queries.insert("arte_platform_audit",
                new String[]{"id", "actor_subject_id", "tenant_id", "workspace_id", "action", "operation_id",
                "reason", "occurred_sec", "occurred_nano"},
                new Object[]{row.getId(), row.getActorSubjectId(), row.getTenantId(), row.getWorkspaceId(),
                row.getAction(), row.getOperationId(), row.getReason(), row.getOccurredSec(),
                row.getOccurredNano()});
    }

    public PlatformAuditSinkDto selectById(String id) {
        return DataAccessUtils.singleResult(queries.sql().query("SELECT * FROM arte_platform_audit WHERE id = :id",
                new MapSqlParameterSource("id", id), queries.rows(PlatformAuditSinkDto.class)));
    }
}
