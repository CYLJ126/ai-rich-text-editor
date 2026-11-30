package com.arte.app.platform.persistence.mapper;

import com.arte.app.platform.fixture.SqlArguments;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import com.arte.app.pojo.platform.PlatformPersonalPolicyTemplateDto;
import org.springframework.dao.support.DataAccessUtils;

/**
 * SQL mappings used by the platform transaction tests.
 */
public class PlatformPersonalPolicyTemplateQueries {
    private final PlatformFixtureSql queries;

    public PlatformPersonalPolicyTemplateQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public PlatformPersonalPolicyTemplateDto selectCurrent() {
        var args = new SqlArguments();
        String statement = """
                SELECT r.rules, r.members_may_create_workspace, r.policy_schema_version, r.role_preset_version, r.version FROM
                arte_platform_personal_policy_template_head h JOIN arte_platform_personal_policy_template r ON
                r.version=h.version WHERE h.id=1 FOR UPDATE
                """;
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformPersonalPolicyTemplateDto.class)));
    }
}
