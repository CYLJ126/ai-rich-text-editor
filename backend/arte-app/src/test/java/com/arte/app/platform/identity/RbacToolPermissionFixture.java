package com.arte.app.platform.identity;

import com.arte.app.platform.identity.RbacToolPermissionReader.RoleState;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

public final class RbacToolPermissionFixture {
    private RbacToolPermissionFixture() {
    }

    public static RbacToolPermissionReader reader(DataSource source) {
        var sql = new NamedParameterJdbcTemplate(source);
        ((org.springframework.jdbc.core.JdbcTemplate) sql.getJdbcOperations()).setQueryTimeout(30);
        return new RbacToolPermissionReader(source, new RbacToolPermissionReader.Permissions() {
            @Override
            public List<String> relations(String name, String kind, boolean current) {
                return sql.queryForList("""
                        SELECT target FROM arte_rbac_relation
                        WHERE source=:name AND binding_type=:kind
                        ORDER BY target LIMIT 257
                        """ + lock(current), Map.of("name", name, "kind", kind), String.class);
            }

            @Override
            public List<RoleState> roles(List<String> codes, boolean current) {
                return sql.query("""
                        SELECT role_code, status FROM arte_rbac_role
                        WHERE role_code IN (:codes) ORDER BY role_code
                        """ + lock(current), Map.of("codes", codes),
                        (row, index) -> new RoleState(row.getString("role_code"), row.getString("status")));
            }

            @Override
            public List<String> roleOperations(List<String> codes, boolean current) {
                return sql.queryForList("""
                        SELECT target FROM arte_rbac_relation
                        WHERE binding_type='role_to_operation' AND source IN (:codes)
                        ORDER BY source,target LIMIT 1025
                        """ + lock(current), Map.of("codes", codes), String.class);
            }
        });
    }

    private static String lock(boolean current) {
        return current ? " FOR UPDATE" : "";
    }
}
