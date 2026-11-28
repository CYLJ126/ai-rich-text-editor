package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformTenantPolicyDto;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import java.util.List;

/** JDBC queries used by the platform transaction tests. */
public class PlatformTenantPolicyQueries {
    private final PlatformFixtureSql queries;

    public PlatformTenantPolicyQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformTenantPolicyDto selectCurrent(String tenantId) {
        var args = new MapSqlParameterSource();
        args.addValue("tenantId", queries.value(tenantId));
        String statement = "SELECT * FROM arte_platform_tenant_policy WHERE tenant_id=:tenantId FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformTenantPolicyDto.class)));
    }

    public int replaceCas(PlatformTenantPolicyDto row, long expected) {
        var args = new MapSqlParameterSource();
        args.addValue("row_rules", queries.value(row.getRules()));
        args.addValue("row_membersMayCreateWorkspace", queries.value(row.getMembersMayCreateWorkspace()));
        args.addValue("row_policySchemaVersion", queries.value(row.getPolicySchemaVersion()));
        args.addValue("row_rolePresetVersion", queries.value(row.getRolePresetVersion()));
        args.addValue("row_version", queries.value(row.getVersion()));
        args.addValue("row_tenantId", queries.value(row.getTenantId()));
        args.addValue("expected", queries.value(expected));
        String statement = """
                UPDATE arte_platform_tenant_policy SET
                rules=:row_rules,members_may_create_workspace=:row_membersMayCreateWorkspace,policy_schema_version=:row_policySchemaVersion,role_preset_version=:row_rolePresetVersion,version=:row_version
                WHERE tenant_id=:row_tenantId AND version=:expected
                """;
        return queries.sql().update(statement, args);
    }

    public int insert(PlatformTenantPolicyDto row) {
        return queries.insert("arte_platform_tenant_policy",
                new String[]{"tenant_id", "rules", "members_may_create_workspace", "policy_schema_version",
                "role_preset_version", "version", "personal_template_version"},
                new Object[]{row.getTenantId(), row.getRules(), row.getMembersMayCreateWorkspace(),
                row.getPolicySchemaVersion(), row.getRolePresetVersion(), row.getVersion(),
                row.getPersonalTemplateVersion()});
    }

    public PlatformTenantPolicyDto selectById(String id) {
        return DataAccessUtils.singleResult(queries.sql().query("SELECT * FROM arte_platform_tenant_policy WHERE tenant_id = :id",
                new MapSqlParameterSource("id", id), queries.rows(PlatformTenantPolicyDto.class)));
    }

    public List<PlatformTenantPolicyDto> selectByIds(java.util.Collection<String> ids) {
        if (ids.isEmpty()) return List.of();
        return queries.sql().query("SELECT * FROM arte_platform_tenant_policy WHERE tenant_id IN (:ids)",
                new MapSqlParameterSource("ids", ids), queries.rows(PlatformTenantPolicyDto.class));
    }
}
