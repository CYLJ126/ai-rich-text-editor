package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformTenantMemberDto;

import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformTenantMemberQueries {
    private final PlatformFixtureSql queries;

    public PlatformTenantMemberQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformTenantMemberDto selectMember(String tenantId, String subject, boolean current) {
        var args = new MapSqlParameterSource();
        args.addValue("tenantId", queries.value(tenantId));
        args.addValue("subject", queries.value(subject));
        var statement = new StringBuilder("SELECT * FROM arte_platform_tenant_member WHERE tenant_id=:tenantId AND subject_id=:subject");
        if (current) {
            statement.append(" FOR UPDATE");
        }
        return DataAccessUtils.singleResult(queries.sql().query(statement.toString(), args, queries.rows(PlatformTenantMemberDto.class)));
    }

    public PlatformTenantMemberDto selectScopedId(String tenantId, String id) {
        var args = new MapSqlParameterSource();
        args.addValue("tenantId", queries.value(tenantId));
        args.addValue("id", queries.value(id));
        String statement = "SELECT * FROM arte_platform_tenant_member WHERE tenant_id=:tenantId AND id=:id";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformTenantMemberDto.class)));
    }

    public long countMembers(String tenantId) {
        var args = new MapSqlParameterSource();
        args.addValue("tenantId", queries.value(tenantId));
        String statement = "SELECT COUNT(*) FROM arte_platform_tenant_member WHERE tenant_id=:tenantId";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(Long.class)));
    }

    public List<PlatformTenantMemberDto> pageMembers(String tenantId, long limit, long offset) {
        var args = new MapSqlParameterSource();
        args.addValue("tenantId", queries.value(tenantId));
        args.addValue("limit", queries.value(limit));
        args.addValue("offset", queries.value(offset));
        String statement = "SELECT * FROM arte_platform_tenant_member WHERE tenant_id=:tenantId ORDER BY id LIMIT :limit OFFSET :offset";
        return queries.sql().query(statement, args, queries.rows(PlatformTenantMemberDto.class));
    }

    public int replaceCas(PlatformTenantMemberDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_role", queries.value(row.getRole()));
        args.addValue("row_state", queries.value(row.getState()));
        args.addValue("row_generation", queries.value(row.getGeneration()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("row_subjectId", queries.value(row.getSubjectId()));
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_platform_tenant_member SET
                role=:row_role,state=:row_state,generation=:row_generation,version=:row_version WHERE tenant_id=:row_tenantId AND
                subject_id=:row_subjectId AND id=:row_id AND version=:expected AND generation<=:row_generation
                """;
        return queries.sql().update(statement, args);
    }

    public List<String> scanTenantIds(String subject, String after, int limit) {
        var args = new MapSqlParameterSource();
        args.addValue("subject", queries.value(subject));
        args.addValue("after", queries.value(after));
        args.addValue("limit", queries.value(limit));
        var statement = new StringBuilder("SELECT tenant_id FROM arte_platform_tenant_member WHERE subject_id=:subject");
        if (after != null) {
            statement.append(" AND tenant_id>:after");
        }
        statement.append(" ORDER BY tenant_id LIMIT :limit");
        return queries.sql().query(statement.toString(), args, queries.scalar(String.class));
    }

    public List<PlatformTenantMemberDto> selectTenants(List<String> tenantIds, String subject) {
        if (tenantIds.isEmpty()) return List.of();
        var args = new MapSqlParameterSource();
        args.addValue("subject", queries.value(subject));
        args.addValue("tenantIds", queries.value(tenantIds));
        String statement = "SELECT * FROM arte_platform_tenant_member WHERE tenant_id IN (:tenantIds) AND subject_id=:subject";
        return queries.sql().query(statement, args, queries.rows(PlatformTenantMemberDto.class));
    }

    public int insert(PlatformTenantMemberDto row) {
        return queries.insert("arte_platform_tenant_member",
                new String[]{"id", "tenant_id", "subject_id", "role", "state", "generation", "version"},
                new Object[]{row.getId(), row.getTenantId(), row.getSubjectId(), row.getRole(), row.getState(),
                row.getGeneration(), row.getVersion()});
    }
}
