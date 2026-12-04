package com.arte.app.service.rbac;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.pojo.rbac.MenuOperationDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 按现行 RBAC 规则读写菜单操作目录和授权投影。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 11:56 ✾
 */
final class R2dbcRbacMenuOperationStore {
    private static final String DISPLAY_COLUMNS = """
            id, menu_code, operation_code, operation_name, status, description,
            row_version, create_by, create_time, update_by, update_time
            """;

    private final DatabaseClient databaseClient;

    R2dbcRbacMenuOperationStore(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    Mono<PageView<MenuOperationDto>> page(MenuOperationParam param, Locale locale) {
        long current = param.getCurrent(), size = param.getSize();
        if (current < 1 || size < 1) {
            return Mono.error(new IllegalArgumentException("invalid page bounds"));
        }
        long offset = Math.multiplyExact(current - 1, size);
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(param, bindings);
        Mono<Long> count = databaseClient.sql("SELECT COUNT(*)" + from).bindValues(bindings).mapValue(Long.class).one();
        Mono<List<MenuOperationDto>> page = databaseClient.sql("SELECT " + DISPLAY_COLUMNS + from + " ORDER BY id LIMIT :size OFFSET :offset")
                .bindValues(bindings).bind("size", size).bind("offset", offset)
                .map((row, metadata) -> displayOperation(row)).all().collectList();
        return count.flatMap(total ->
                (total <= offset ? Mono.just(List.<MenuOperationDto>of()) : page).map(rows -> {
                    PageView<MenuOperationDto> result = new PageView<MenuOperationDto>(locale);
                    result.setCurrent(current);
                    result.setSize(size);
                    result.setTotal(total);
                    result.setRecords(rows);
                    return result;
                }));
    }

    Mono<PageView<MenuOperationDto>> assignments(RbacRelationParam param, Locale locale) {
        Mono<Set<String>> assignments = param.getSource() == null || param.getBindingType() == null ? Mono.just(Set.of())
                : databaseClient.sql("""
                        SELECT target FROM arte_rbac_relation WHERE source = :source AND binding_type = :type
                        """).bind("source", param.getSource()).bind("type", param.getBindingType().getValue()).mapValue(String.class)
                        .all().collect(Collectors.toSet());
        return assignments.flatMap(assigned ->
                databaseClient.sql("SELECT " + DISPLAY_COLUMNS + " FROM arte_rbac_menu_operation ORDER BY id").map((row, metadata) -> {
                    MenuOperationDto item = displayOperation(row);
                    if (!assigned.isEmpty()) {
                        item.setAssigned(assigned.contains(item.getAuthority()));
                    }
                    return item;
                }).all().collectList().map(rows -> PageView.success(rows, locale)));
    }

    Mono<MenuOperationDto> detail(MenuOperationParam param) {
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(param, bindings);
        return databaseClient.sql("SELECT " + DISPLAY_COLUMNS + from + " LIMIT 2").bindValues(bindings)
                .map((row, metadata) -> displayOperation(row)).one();
    }

    private static String operationFilters(MenuOperationParam param, Map<String, Object> bindings) {
        return operationFilters(param, bindings, true);
    }

    private static String operationFilters(MenuOperationParam param, Map<String, Object> bindings, boolean includeStatus) {
        StringBuilder sql = new StringBuilder(" FROM arte_rbac_menu_operation WHERE 1 = 1");
        if (param.getId() != null) {
            sql.append(" AND id = :id");
            bindings.put("id", param.getId());
        }
        if (CollUtil.isNotEmpty(param.getMenuCodes())) {
            sql.append(" AND menu_code IN (:menuCodes)");
            bindings.put("menuCodes", new ArrayList<>(param.getMenuCodes()));
        }
        if (CharSequenceUtil.isNotBlank(param.getOperationCode())) {
            sql.append(" AND operation_code = :operationCode");
            bindings.put("operationCode", param.getOperationCode());
        }
        if (CharSequenceUtil.isNotBlank(param.getOperationName())) {
            sql.append(" AND operation_name = :operationName");
            bindings.put("operationName", param.getOperationName());
        }
        if (includeStatus && param.getStatus() != null) {
            sql.append(" AND status = :status");
            bindings.put("status", param.getStatus().getValue());
        }
        return sql.toString();
    }

    private static MenuOperationDto displayOperation(Row row) {
        MenuOperationDto operation = new MenuOperationDto();
        operation.setId(row.get("id", Integer.class));
        operation.setMenuCode(row.get("menu_code", String.class));
        operation.setOperationCode(row.get("operation_code", String.class));
        operation.setOperationName(row.get("operation_name", String.class));
        operation.setStatus(StatusEnum.fromValue(row.get("status", Integer.class)));
        operation.setDescription(row.get("description", String.class));
        operation.setRowVersion(row.get("row_version", Integer.class));
        operation.setCreateBy(row.get("create_by", String.class));
        operation.setCreateTime(row.get("create_time", LocalDateTime.class));
        operation.setUpdateBy(row.get("update_by", String.class));
        operation.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return operation;
    }

    Mono<Void> changeOperationStatus(String actor, StatusEnum status, List<Map.Entry<Integer, String>> operations) {
        List<Integer> ids = operations.stream().map(Map.Entry::getKey).toList();
        Mono<Void> write = databaseClient.sql("""
                        UPDATE arte_rbac_menu_operation SET status = :status, update_by = :actor, update_time = CURRENT_TIMESTAMP
                        WHERE id IN (:ids)
                        """).bind("status", status.getValue()).bind("actor", actor).bind("ids", ids).then();
        if (status != StatusEnum.CLOSED) {
            return write;
        }
        return write.then(clearOperationBindings(operations.stream().map(Map.Entry::getValue).distinct().toList()));
    }

    private Mono<Void> clearOperationBindings(List<String> authorities) {
        return databaseClient.sql("""
                        DELETE FROM arte_rbac_relation WHERE binding_type IN ('role_to_operation', 'user_to_operation')
                          AND target IN (:authorities)
                        """).bind("authorities", authorities).then();
    }

    Mono<Boolean> exists(MenuOperationDto operation) {
        MenuOperationParam byKey = new MenuOperationParam().setMenuCodes(Set.of(operation.getMenuCode())).setOperationCode(operation.getOperationCode());
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(byKey, bindings);
        return databaseClient.sql("SELECT id" + from + " LIMIT 1")
                .bindValues(bindings).mapValue(Integer.class).one().hasElement();
    }

    Mono<Long> insert(String actor, MenuOperationDto operation) {
        DatabaseClient.GenericExecuteSpec statement = databaseClient.sql("""
                INSERT INTO arte_rbac_menu_operation (id, menu_code, operation_code, operation_name, status,
                    description, row_version, create_by, create_time, update_by, update_time)
                VALUES (:id, :menu, :code, :name, :status, :description, :version, :actor, CURRENT_TIMESTAMP, :actor, CURRENT_TIMESTAMP)
                """).bind("menu", operation.getMenuCode()).bind("code", operation.getOperationCode())
                .bind("name", operation.getOperationName()).bind("status", operation.getStatus().getValue())
                .bind("version", Objects.requireNonNullElse(operation.getRowVersion(), 0)).bind("actor", actor);
        statement = operation.getId() == null ? statement.bindNull("id", Integer.class) : statement.bind("id", operation.getId());
        statement = operation.getDescription() == null ? statement.bindNull("description", String.class)
                : statement.bind("description", operation.getDescription());
        return statement.fetch().rowsUpdated();
    }

    private static Authority displayAuthority(Row row) {
        return new Authority(row.get("menu_code", String.class), row.get("operation_code", String.class),
                row.get("status", Integer.class));
    }

    private record Authority(String menu, String code, int status) {
    }

    Mono<Long> update(String actor, MenuOperationDto operation) {
        Map<String, Object> fields = new LinkedHashMap<String, Object>();
        fields.put("menu_code", operation.getMenuCode());
        fields.put("operation_code", operation.getOperationCode());
        fields.put("operation_name", operation.getOperationName());
        fields.put("status", operation.getStatus() == null ? null : operation.getStatus().getValue());
        fields.put("description", operation.getDescription());
        fields.put("row_version", operation.getRowVersion());
        fields.values().removeIf(Objects::isNull);
        StringBuilder sql = new StringBuilder("UPDATE arte_rbac_menu_operation SET update_by = :actor, update_time = CURRENT_TIMESTAMP");
        fields.keySet().forEach(column -> sql.append(", ").append(column).append(" = :").append(column));
        DatabaseClient.GenericExecuteSpec statement = databaseClient.sql(sql.append(" WHERE id = :id").toString()).bindValues(fields)
                .bind("actor", actor).bind("id", operation.getId());
        return databaseClient.sql("""
                        SELECT menu_code, operation_code, status FROM arte_rbac_menu_operation WHERE id = :id FOR UPDATE
                        """).bind("id", operation.getId())
                .map((row, metadata) -> displayAuthority(row)).one()
                .flatMap(current -> statement.fetch().rowsUpdated().flatMap(rows -> {
                    String requestedMenu = Objects.requireNonNullElse(operation.getMenuCode(), current.menu());
                    String requestedCode = Objects.requireNonNullElse(operation.getOperationCode(), current.code());
                    boolean renamed = !current.menu().equals(requestedMenu) || !current.code().equals(requestedCode);
                    boolean lifecycleChanged = operation.getStatus() != null && operation.getStatus().getValue() != current.status();
                    if (rows != 1 || !renamed && !lifecycleChanged) {
                        return Mono.just(rows);
                    }
                    return clearOperationBindings(List.of(current.menu() + ":" + current.code())).thenReturn(rows);
                })).defaultIfEmpty(0L);
    }

    Mono<List<Map.Entry<Integer, String>>> lockOperations(MenuOperationParam param, long offset) {
        Map<String, Object> bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(param, bindings, false);
        return databaseClient.sql("SELECT id, menu_code, operation_code" + from
                        + " ORDER BY id LIMIT 999999 OFFSET :offset FOR UPDATE").bindValues(bindings).bind("offset", offset)
                .map((row, metadata) -> Map.entry(row.get("id", Integer.class), row.get("menu_code", String.class) + ":" + row.get("operation_code", String.class)))
                .all().collectList();
    }
}
