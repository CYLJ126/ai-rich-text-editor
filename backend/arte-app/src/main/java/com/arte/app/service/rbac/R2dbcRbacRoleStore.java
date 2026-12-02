package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.pojo.rbac.RoleDto;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 按现行 RBAC 规则读写角色目录和授权投影。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:56 ✾
 */
final class R2dbcRbacRoleStore {
    private static final String ROLE_COLUMNS = "id, role_code, role_name, status, description, row_version, create_by, create_time, update_by, update_time";

    private final DatabaseClient databaseClient;

    R2dbcRbacRoleStore(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    Mono<PageView<RoleDto>> page(RoleParam param, Locale locale) {
        long current = param.getCurrent(), size = param.getSize();
        if (current < 1 || size < 1) {
            return Mono.error(new IllegalArgumentException("invalid page bounds"));
        }
        long offset = Math.multiplyExact(current - 1, size);
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        String from = roleFilters(param, bindings);
        Mono<Long> count = databaseClient.sql("SELECT COUNT(*)" + from).bindValues(bindings).mapValue(Long.class).one();
        Mono<List<RoleDto>> page = databaseClient.sql("SELECT " + ROLE_COLUMNS + from + " ORDER BY id LIMIT :size OFFSET :offset")
                .bindValues(bindings).bind("size", size).bind("offset", offset).map((row, metadata) -> displayRole(row)).all().collectList();
        return count.flatMap(total ->
                (total <= offset ? Mono.just(List.<RoleDto>of()) : page).map(rows -> {
                    PageView<RoleDto> result = new PageView<RoleDto>(locale);
                    result.setCurrent(current);
                    result.setSize(size);
                    result.setTotal(total);
                    result.setRecords(rows);
                    return result;
                }));
    }

    Mono<PageView<RoleDto>> assignments(String userName, Locale locale) {
        return databaseClient.sql("""
                        SELECT user_name FROM arte_rbac_user WHERE user_name = :name LIMIT 2
                        """).bind("name", userName).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Account unavailable")))
                .flatMap(name -> databaseClient.sql("SELECT " + ROLE_COLUMNS + """
                                , (rb.status = '1' AND EXISTS (SELECT 1 FROM arte_rbac_relation r
                                    WHERE r.source = :name AND r.binding_type = 'user_to_role' AND r.target = rb.role_code)) AS assigned
                                FROM arte_rbac_role rb ORDER BY id
                                """).bind("name", name).map((row, metadata) -> {
                            RoleDto item = displayRole(row);
                            if (Long.valueOf(1).equals(row.get("assigned", Long.class))) {
                                item.setAssigned(true);
                            }
                            return item;
                        }).all().collectList().map(rows -> PageView.success(rows, locale)));
    }

    Mono<RoleDto> detail(RoleParam param) {
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        String from = roleFilters(param, bindings);
        return databaseClient.sql("SELECT " + ROLE_COLUMNS + from + " LIMIT 2").bindValues(bindings)
                .map((row, metadata) -> displayRole(row)).one().flatMap(this::loadDisplayRelations);
    }

    private static String roleFilters(RoleParam param, Map<String, Object> bindings) {
        StringBuilder sql = new StringBuilder(" FROM arte_rbac_role WHERE 1 = 1");
        if (param.getId() != null) {
            sql.append(" AND id = :id");
            bindings.put("id", param.getId());
        }
        if (CharSequenceUtil.isNotBlank(param.getRoleCode())) {
            sql.append(" AND role_code = :roleCode");
            bindings.put("roleCode", param.getRoleCode());
        }
        if (CharSequenceUtil.isNotBlank(param.getRoleName())) {
            sql.append(" AND role_name = :roleName");
            bindings.put("roleName", param.getRoleName());
        }
        if (param.getStatus() != null) {
            sql.append(" AND status = :status");
            bindings.put("status", param.getStatus().getValue().toString());
        }
        if (CharSequenceUtil.isNotBlank(param.getCreateBy())) {
            sql.append(" AND create_by = :createBy");
            bindings.put("createBy", param.getCreateBy());
        }
        if (param.getCreateTimeFloor() != null) {
            sql.append(" AND create_time >= :createTimeFloor");
            bindings.put("createTimeFloor", param.getCreateTimeFloor());
        }
        if (param.getCreateTimeCeil() != null) {
            sql.append(" AND create_time <= :createTimeCeil");
            bindings.put("createTimeCeil", param.getCreateTimeCeil());
        }
        return sql.toString();
    }

    private static RoleDto displayRole(Row row) {
        RoleDto role = new RoleDto();
        role.setId(row.get("id", Integer.class));
        role.setRoleCode(row.get("role_code", String.class));
        role.setRoleName(row.get("role_name", String.class));
        role.setStatus(StatusEnum.fromValue(Integer.parseInt(row.get("status", String.class))));
        role.setDescription(row.get("description", String.class));
        role.setRowVersion(row.get("row_version", Integer.class));
        role.setCreateBy(row.get("create_by", String.class));
        role.setCreateTime(row.get("create_time", LocalDateTime.class));
        role.setUpdateBy(row.get("update_by", String.class));
        role.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return role;
    }

    private Mono<RoleDto> loadDisplayRelations(RoleDto role) {
        return databaseClient.sql("""
                        SELECT binding_type, target FROM arte_rbac_relation
                        WHERE source = :roleCode AND binding_type IN ('role_to_operation', 'role_to_menu')
                        ORDER BY binding_type, target
                        """)
                .bind("roleCode", role.getRoleCode())
                .map((row, metadata) -> Map.entry(row.get("binding_type", String.class), row.get("target", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue)
                .map(relations -> role
                        .setMenuOperations(List.copyOf(relations.getOrDefault(RbacRelationEnum.ROLE_TO_OPERATION.getValue(), List.of())))
                        .setMenus(List.copyOf(relations.getOrDefault(RbacRelationEnum.ROLE_TO_MENU.getValue(), List.of()))));
    }

    private static void updateField(StringBuilder sql, Map<String, Object> bindings, String column, Object value) {
        if (value != null) {
            sql.append(", ").append(column).append(" = :").append(column);
            bindings.put(column, value);
        }
    }

    Mono<Boolean> exists(RoleDto role) {
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        String from = roleFilters(new RoleParam().setRoleCode(role.getRoleCode()), bindings);
        return databaseClient.sql("SELECT id" + from + " LIMIT 1")
                .bindValues(bindings).mapValue(Integer.class).one().hasElement();
    }

    Mono<Long> insert(String actor, RoleDto role) {
        DatabaseClient.GenericExecuteSpec statement = databaseClient.sql("""
                INSERT INTO arte_rbac_role (id, role_code, role_name, status, description, row_version,
                    create_by, create_time, update_by, update_time)
                VALUES (:id, :code, :name, :status, :description, :version, :actor, CURRENT_TIMESTAMP, :actor, CURRENT_TIMESTAMP)
                """).bind("code", role.getRoleCode()).bind("name", role.getRoleName())
                .bind("status", role.getStatus().getValue().toString()).bind("actor", actor)
                .bind("version", Objects.requireNonNullElse(role.getRowVersion(), 0));
        statement = role.getId() == null ? statement.bindNull("id", Integer.class) : statement.bind("id", role.getId());
        statement = role.getDescription() == null ? statement.bindNull("description", String.class)
                : statement.bind("description", role.getDescription());
        return statement.fetch().rowsUpdated();
    }

    Mono<Long> update(String actor, RoleDto role) {
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        StringBuilder sql = new StringBuilder("UPDATE arte_rbac_role SET update_by = :actor, update_time = CURRENT_TIMESTAMP");
        updateField(sql, bindings, "role_code", role.getRoleCode());
        updateField(sql, bindings, "role_name", role.getRoleName());
        updateField(sql, bindings, "status", role.getStatus() == null ? null : role.getStatus().getValue().toString());
        updateField(sql, bindings, "description", role.getDescription());
        updateField(sql, bindings, "row_version", role.getRowVersion());
        DatabaseClient.GenericExecuteSpec statement = databaseClient.sql(sql.append(" WHERE id = :id").toString()).bindValues(bindings)
                .bind("actor", actor).bind("id", role.getId());
        return statement.fetch().rowsUpdated();
    }

    Mono<Long> deactivate(String actor, RoleParam param) {
        return databaseClient.sql("""
                        UPDATE arte_rbac_role SET status = :closed, update_by = :actor, update_time = CURRENT_TIMESTAMP
                        WHERE role_code = :code AND id = :id
                        """).bind("closed", StatusEnum.CLOSED.getValue().toString()).bind("actor", actor)
                .bind("code", param.getRoleCode()).bind("id", param.getId()).fetch().rowsUpdated();
    }
}
