package com.arte.app.service.rbac;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.mapper.rbac.MenuOperationMapper;
import com.arte.app.pojo.rbac.MenuOperationDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PublicOutboxStore;
import io.r2dbc.spi.Row;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * <p>
 * 菜单操作表 服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-13
 */
@Slf4j
@Service
public class MenuOperationServiceImpl extends ServiceImpl<MenuOperationMapper, MenuOperationDto> implements MenuOperationService {

    @Resource
    private RbacCaches caches;

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    private static final String DISPLAY_COLUMNS = """
            id, menu_code, operation_code, operation_name, status, description,
            row_version, create_by, create_time, update_by, update_time
            """;

    @Override
    public Mono<PageView<MenuOperationDto>> selectMenuOperations(MenuOperationParam param, Locale locale) {
        long current = param.getCurrent(), size = param.getSize();
        if (current < 1 || size < 1) return Mono.error(new IllegalArgumentException("invalid page bounds"));
        long offset = Math.multiplyExact(current - 1, size);
        var bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(param, bindings);
        var count = databaseClient.sql("SELECT COUNT(*)" + from).bindValues(bindings).mapValue(Long.class).one();
        var page = databaseClient.sql("SELECT " + DISPLAY_COLUMNS + from + " ORDER BY id LIMIT :size OFFSET :offset")
                .bindValues(bindings).bind("size", size).bind("offset", offset)
                .map((row, metadata) -> displayOperation(row)).all().collectList();
        return publicTransactionRunner.readOnly(() -> count.flatMap(total ->
                (total <= offset ? Mono.just(List.<MenuOperationDto>of()) : page).map(rows -> {
                    var result = new PageView<MenuOperationDto>(locale);
                    result.setCurrent(current);
                    result.setSize(size);
                    result.setTotal(total);
                    result.setRecords(rows);
                    return result;
                })));
    }

    @Override
    public Mono<PageView<MenuOperationDto>> listMenuOperationsBySource(RbacRelationParam param, Locale locale) {
        Mono<Set<String>> assignments = param.getSource() == null || param.getBindingType() == null ? Mono.just(Set.of())
                : databaseClient.sql("""
                        SELECT target FROM arte_rbac_relation WHERE source = :source AND binding_type = :type
                        """).bind("source", param.getSource()).bind("type", param.getBindingType().getValue()).mapValue(String.class)
                        .all().collect(Collectors.toSet());
        return publicTransactionRunner.readOnly(() -> assignments.flatMap(assigned ->
                databaseClient.sql("SELECT " + DISPLAY_COLUMNS + " FROM arte_rbac_menu_operation ORDER BY id").map((row, metadata) -> {
                    var item = displayOperation(row);
                    if (!assigned.isEmpty()) item.setAssigned(assigned.contains(item.getAuthority()));
                    return item;
                }).all().collectList().map(rows -> PageView.success(rows, locale))));
    }

    @Override
    public Mono<MenuOperationDto> getMenuOperation(MenuOperationParam param) {
        if (param.getId() != null || param.getStatus() != null || CharSequenceUtil.isNotBlank(param.getOperationName())) {
            return readMenuOperation(param);
        }
        String key = getCacheKey(param);
        return caches.read(CacheTypeEnum.MENU_OPERATION, key, MenuOperationDto.class, readMenuOperation(param));
    }

    private Mono<MenuOperationDto> readMenuOperation(MenuOperationParam param) {
        var bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(param, bindings);
        return databaseClient.sql("SELECT " + DISPLAY_COLUMNS + from + " LIMIT 2").bindValues(bindings)
                .map((row, metadata) -> displayOperation(row)).one();
    }

    private static String operationFilters(MenuOperationParam param, Map<String, Object> bindings) {
        return operationFilters(param, bindings, true);
    }

    private static String operationFilters(MenuOperationParam param, Map<String, Object> bindings, boolean includeStatus) {
        var sql = new StringBuilder(" FROM arte_rbac_menu_operation WHERE 1 = 1");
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
        var operation = new MenuOperationDto();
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

    @Override
    public Mono<Boolean> addMenuOperation(String actor, MenuOperationDto operation) {
        var byKey = new MenuOperationParam().setMenuCodes(Set.of(operation.getMenuCode())).setOperationCode(operation.getOperationCode());
        var bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(byKey, bindings);
        return publicTransactionRunner.required(() -> databaseClient.sql("SELECT id" + from + " LIMIT 1")
                .bindValues(bindings).mapValue(Integer.class).one().hasElement().flatMap(exists -> {
                    if (exists) return Mono.just(false);
                    var statement = databaseClient.sql("""
                            INSERT INTO arte_rbac_menu_operation (id, menu_code, operation_code, operation_name, status,
                                description, row_version, create_by, create_time, update_by, update_time)
                            VALUES (:id, :menu, :code, :name, :status, :description, :version, :actor, CURRENT_TIMESTAMP, :actor, CURRENT_TIMESTAMP)
                            """).bind("menu", operation.getMenuCode()).bind("code", operation.getOperationCode())
                            .bind("name", operation.getOperationName()).bind("status", operation.getStatus().getValue())
                            .bind("version", Objects.requireNonNullElse(operation.getRowVersion(), 0)).bind("actor", actor);
                    statement = operation.getId() == null ? statement.bindNull("id", Integer.class) : statement.bind("id", operation.getId());
                    statement = operation.getDescription() == null ? statement.bindNull("description", String.class)
                            : statement.bind("description", operation.getDescription());
                    return recordOperationWrite(statement);
                }));
    }

    @Override
    public Mono<Boolean> updateMenuOperation(String actor, MenuOperationDto operation) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("menu_code", operation.getMenuCode());
        fields.put("operation_code", operation.getOperationCode());
        fields.put("operation_name", operation.getOperationName());
        fields.put("status", operation.getStatus() == null ? null : operation.getStatus().getValue());
        fields.put("description", operation.getDescription());
        fields.put("row_version", operation.getRowVersion());
        fields.values().removeIf(Objects::isNull);
        var sql = new StringBuilder("UPDATE arte_rbac_menu_operation SET update_by = :actor, update_time = CURRENT_TIMESTAMP");
        fields.keySet().forEach(column -> sql.append(", ").append(column).append(" = :").append(column));
        var statement = databaseClient.sql(sql.append(" WHERE id = :id").toString()).bindValues(fields)
                .bind("actor", actor).bind("id", operation.getId());
        return publicTransactionRunner.required(() -> recordOperationWrite(statement));
    }

    private Mono<Boolean> recordOperationWrite(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().flatMap(changed -> changed != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.MENU_OPERATION, CacheTypeEnum.ROLE, CacheTypeEnum.USER)
                        .thenReturn(true));
    }

    @Override
    public Mono<Boolean> deactivateMenuOperation(String actor, MenuOperationParam param) {
        var status = param.getStatus();
        if (status != StatusEnum.CLOSED && status != StatusEnum.DOING) return Mono.just(false);
        long offset = Math.multiplyExact(Math.max(1L, param.getCurrent()) - 1, 999999L);
        var bindings = new LinkedHashMap<String, Object>();
        String from = operationFilters(param, bindings, false);
        return publicTransactionRunner.required(() -> databaseClient.sql("SELECT id, menu_code, operation_code" + from
                        + " ORDER BY id LIMIT 999999 OFFSET :offset FOR UPDATE").bindValues(bindings).bind("offset", offset)
                .map((row, metadata) -> Map.entry(row.get("id", Integer.class), row.get("menu_code", String.class) + ":" + row.get("operation_code", String.class)))
                .all().collectList().flatMap(operations -> {
                    if (operations.isEmpty()) return Mono.just(true);
                    return Flux.fromIterable(CollUtil.split(operations, 1000))
                            .concatMap(batch -> changeOperationStatus(actor, status, batch), 1)
                            .then(Mono.defer(() -> caches.record(publicTransactionRunner, publicOutboxStore,
                                    CacheTypeEnum.MENU_OPERATION, CacheTypeEnum.ROLE, CacheTypeEnum.USER))).thenReturn(true);
                }));
    }

    private Mono<Void> changeOperationStatus(String actor, StatusEnum status, List<Map.Entry<Integer, String>> operations) {
        var ids = operations.stream().map(Map.Entry::getKey).toList();
        var write = databaseClient.sql("""
                        UPDATE arte_rbac_menu_operation SET status = :status, update_by = :actor, update_time = CURRENT_TIMESTAMP
                        WHERE id IN (:ids)
                        """).bind("status", status.getValue()).bind("actor", actor).bind("ids", ids).then();
        if (status != StatusEnum.CLOSED) return write;
        return write.then(databaseClient.sql("""
                        DELETE FROM arte_rbac_relation WHERE binding_type IN ('role_to_operation', 'user_to_operation')
                          AND target IN (:authorities)
                        """).bind("authorities", operations.stream().map(Map.Entry::getValue).distinct().toList()).then());
    }

    private static String getCacheKey(MenuOperationParam param) {
        Set<String> menuCodes = param.getMenuCodes();
        if (CollUtil.size(menuCodes) != 1 || CharSequenceUtil.isBlank(param.getOperationCode())) {
            throw new IllegalArgumentException("查询菜单操作缓存时，必须指定唯一的菜单编码和操作编码");
        }
        String menuCode = menuCodes.iterator().next();
        return menuCode.length() + ":" + menuCode + ":" + param.getOperationCode();
    }
}
