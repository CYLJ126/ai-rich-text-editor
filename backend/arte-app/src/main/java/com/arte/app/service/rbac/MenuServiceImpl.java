package com.arte.app.service.rbac;

import reactor.core.publisher.Mono;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.api.rbac.MenuService;
import com.arte.app.mapper.rbac.MenuMapper;
import com.arte.app.pojo.BaseDto;
import com.arte.app.pojo.rbac.MenuDto;
import com.arte.app.pojo.rbac.MenuPo;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.MenuParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.enums.YesOrNoEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PublicOutboxStore;
import io.r2dbc.spi.Row;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * <p>
 * 菜单表 服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-15
 */
@Slf4j
@Service
public class MenuServiceImpl extends ServiceImpl<MenuMapper, MenuDto> implements MenuService {

    @Resource
    private MenuOperationService menuOperationService;

    @Resource
    private RbacCaches caches;

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    private static final String DISPLAY_COLUMNS = """
            id, menu_code, menu_name, icon, menu_url, father_id, order_id, status,
            description, show_flag, row_version, create_by, create_time, update_by, update_time
            """;

    @Override
    public Mono<List<MenuDto>> listRecursive(MenuDto param) {
        var bindings = new LinkedHashMap<String, Object>();
        var sql = new StringBuilder("""
                SELECT id, menu_code, menu_name, icon, menu_url, father_id, status, show_flag, order_id
                FROM arte_rbac_menu WHERE 1 = 1
                """);
        treeFilter(sql, bindings, "id = :id", "id", param.getId());
        treeFilter(sql, bindings, "menu_code = :code", "code", param.getMenuCode());
        treeFilter(sql, bindings, "menu_name = :name", "name", param.getMenuName());
        treeFilter(sql, bindings, "menu_url = :url", "url", param.getMenuUrl());
        treeFilter(sql, bindings, "status = :status", "status", param.getStatus() == null ? null : param.getStatus().getValue());
        treeFilter(sql, bindings, "show_flag = :show", "show", param.getShowFlag() == null ? null : param.getShowFlag().getValue().toString());
        treeFilter(sql, bindings, "description LIKE CONCAT('%', :text, '%')", "text", param.getDescription());
        treeFilter(sql, bindings, "father_id = :father", "father", param.getFatherId());
        treeFilter(sql, bindings, "create_by = :creator", "creator", param.getCreateBy());
        treeFilter(sql, bindings, "update_by = :updater", "updater", param.getUpdateBy());
        treeFilter(sql, bindings, "create_time = :created", "created", param.getCreateTime());
        treeFilter(sql, bindings, "update_time = :updated", "updated", param.getUpdateTime());
        return databaseClient.sql(sql.append(" ORDER BY order_id, id").toString()).bindValues(bindings)
                .map((row, metadata) -> treeMenu(row)).all().collectList().map(MenuServiceImpl::menuTree);
    }

    private static void treeFilter(StringBuilder sql, Map<String, Object> bindings, String predicate, String parameter, Object value) {
        if (value != null && (!(value instanceof String text) || !text.isEmpty())) {
            sql.append(" AND ").append(predicate);
            bindings.put(parameter, value);
        }
    }

    private static List<MenuDto> menuTree(List<MenuDto> list) {
        if (CollUtil.isEmpty(list)) {
            return Collections.emptyList();
        }
        List<MenuDto> rootList = new ArrayList<>();
        Map<Integer, MenuDto> map = list.stream().collect(Collectors.toMap(MenuDto::getId, Function.identity()));
        list.forEach(item -> {
            if (Objects.isNull(item.getFatherId())) {
                rootList.add(item);
            } else {
                MenuDto parent = map.get(item.getFatherId());
                if (Objects.nonNull(parent)) {
                    if (Objects.isNull(parent.getChildren())) {
                        parent.setChildren(new ArrayList<>());
                    }
                    parent.getChildren().add(item);
                }
            }
        });
        return rootList;
    }

    @Override
    public Mono<Boolean> addMenu(String actor, MenuDto menu) {
        var fields = menuFields(menu);
        if (menu.getId() != null) fields.put("id", menu.getId());
        fields.put("create_by", actor);
        fields.put("update_by", actor);
        String columns = String.join(", ", fields.keySet());
        String values = fields.keySet().stream().map(column -> ":" + column).collect(Collectors.joining(", "));
        var statement = databaseClient.sql("INSERT INTO arte_rbac_menu (" + columns + ", create_time, update_time) VALUES ("
                + values + ", CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)").bindValues(fields);
        return publicTransactionRunner.required(() -> recordMenuWrite(statement));
    }

    @Override
    public Mono<Boolean> updateMenu(String actor, MenuDto menu) {
        var fields = menuFields(menu);
        var sql = new StringBuilder("UPDATE arte_rbac_menu SET update_by = :actor, update_time = CURRENT_TIMESTAMP");
        fields.keySet().forEach(column -> sql.append(", ").append(column).append(" = :").append(column));
        var statement = databaseClient.sql(sql.append(" WHERE id = :id").toString()).bindValues(fields)
                .bind("actor", actor).bind("id", menu.getId());
        return publicTransactionRunner.required(() -> recordMenuWrite(statement));
    }

    private static Map<String, Object> menuFields(MenuDto menu) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("menu_code", menu.getMenuCode());
        fields.put("menu_name", menu.getMenuName());
        fields.put("icon", menu.getIcon());
        fields.put("menu_url", menu.getMenuUrl());
        fields.put("father_id", menu.getFatherId());
        fields.put("order_id", menu.getOrderId());
        fields.put("status", menu.getStatus() == null ? null : menu.getStatus().getValue());
        fields.put("description", menu.getDescription());
        fields.put("show_flag", menu.getShowFlag() == null ? null : menu.getShowFlag().getValue().toString());
        fields.put("row_version", menu.getRowVersion());
        fields.values().removeIf(Objects::isNull);
        return fields;
    }

    private Mono<Boolean> recordMenuWrite(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().flatMap(changed -> changed != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.MENU, CacheTypeEnum.ROLE, CacheTypeEnum.USER)
                        .thenReturn(true));
    }

    @Override
    @Transactional(rollbackFor = Throwable.class)
    public Boolean deactivateMenu(MenuParam param) {
        UpdateWrapper<MenuDto> wrapper = new UpdateWrapper<>();
        wrapper.set(MenuPo.COL_STATUS, StatusEnum.CLOSED);
        wrapper.eq(MenuPo.COL_MENU_CODE, param.getMenuCode());
        wrapper.eq(MenuPo.COL_ID, param.getId());
        boolean result = this.update(wrapper);
        if (result) {
            caches.record(CacheTypeEnum.MENU, CacheTypeEnum.ROLE, CacheTypeEnum.USER);
            if (!menuOperationService.deactivateMenuOperation(new MenuOperationParam()
                    .setMenuCodes(Set.of(param.getMenuCode()))
                    .setStatus(StatusEnum.CLOSED))) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                return false;
            }
        }
        return result;
    }

    @Override
    public MenuDto getMenu(MenuParam param) {
        if (CharSequenceUtil.isNotBlank(param.getMenuCode())) {
            return getMenuByCode(param.getMenuCode());
        }
        return this.getOne(getQueryWrapper(param));
    }

    @Override
    public MenuDto getMenuByCode(String menuCode) {
        if (CharSequenceUtil.isBlank(menuCode)) return null;
        return this.getOne(getQueryWrapper(new MenuParam().setMenuCode(menuCode)));
    }

    @Override
    public Mono<MenuDto> getDisplayByCode(String menuCode) {
        if (CharSequenceUtil.isBlank(menuCode)) return Mono.empty();
        var source = databaseClient.sql("SELECT " + DISPLAY_COLUMNS + """
                        FROM arte_rbac_menu WHERE menu_code = :code ORDER BY order_id, id LIMIT 2
                        """).bind("code", menuCode).map((row, metadata) -> displayMenu(row)).one();
        return caches.read(CacheTypeEnum.MENU, menuCode, MenuDto.class, source);
    }

    @Override
    public Mono<MenuDto> getDisplay(MenuParam param) {
        if (CharSequenceUtil.isNotBlank(param.getMenuCode())) return getDisplayByCode(param.getMenuCode());
        var bindings = new LinkedHashMap<String, Object>();
        String from = menuFilters(param, bindings);
        return databaseClient.sql("SELECT " + DISPLAY_COLUMNS + from + " ORDER BY order_id, id LIMIT 2")
                .bindValues(bindings).map((row, metadata) -> displayMenu(row)).one();
    }

    @Override
    public Mono<PageView<MenuDto>> selectMenus(MenuParam param, Locale locale) {
        long current = param.getCurrent(), size = param.getSize();
        if (current < 1 || size < 1) return Mono.error(new IllegalArgumentException("invalid page bounds"));
        long offset = Math.multiplyExact(current - 1, size);
        var bindings = new LinkedHashMap<String, Object>();
        String from = menuFilters(param, bindings);
        var count = databaseClient.sql("SELECT COUNT(*)" + from).bindValues(bindings).mapValue(Long.class).one();
        var page = databaseClient.sql("SELECT " + DISPLAY_COLUMNS + from + " ORDER BY order_id, id LIMIT :size OFFSET :offset")
                .bindValues(bindings).bind("size", size).bind("offset", offset).map((row, metadata) -> displayMenu(row)).all().collectList();
        return publicTransactionRunner.readOnly(() -> count.flatMap(total ->
                (total <= offset ? Mono.just(List.<MenuDto>of()) : page).map(rows -> {
                    var result = new PageView<MenuDto>(locale);
                    result.setCurrent(current);
                    result.setSize(size);
                    result.setTotal(total);
                    result.setRecords(rows);
                    return result;
                })));
    }

    @Override
    public Mono<PageView<MenuDto>> listMenusBySource(RbacRelationParam param, Locale locale) {
        Mono<Set<String>> assignments = param.getSource() == null || param.getBindingType() == null ? Mono.just(Set.of())
                : databaseClient.sql("""
                        SELECT target FROM arte_rbac_relation WHERE source = :source AND binding_type = :type
                        """).bind("source", param.getSource()).bind("type", param.getBindingType().getValue()).mapValue(String.class)
                        .all().collect(Collectors.toSet());
        return publicTransactionRunner.readOnly(() -> assignments.flatMap(assigned ->
                databaseClient.sql("SELECT " + DISPLAY_COLUMNS + " FROM arte_rbac_menu ORDER BY id").map((row, metadata) -> {
                    var item = displayMenu(row);
                    if (!assigned.isEmpty()) item.setAssigned(assigned.contains(item.getMenuCode()));
                    return item;
                }).all().collectList().map(rows -> PageView.success(rows, locale))));
    }

    private static String menuFilters(MenuParam param, Map<String, Object> bindings) {
        var sql = new StringBuilder(" FROM arte_rbac_menu WHERE 1 = 1");
        appendFilter(sql, bindings, "id = :id", "id", param.getId());
        appendFilter(sql, bindings, "menu_code = :code", "code", param.getMenuCode());
        appendFilter(sql, bindings, "menu_name = :name", "name", param.getMenuName());
        appendFilter(sql, bindings, "menu_url = :url", "url", param.getMenuUrl());
        appendFilter(sql, bindings, "father_id = :father", "father", param.getFatherId());
        appendFilter(sql, bindings, "status = :status", "status", param.getStatus() == null ? null : param.getStatus().getValue());
        appendFilter(sql, bindings, "show_flag = :show", "show", param.getShowFlag() == null ? null : param.getShowFlag().getValue().toString());
        appendFilter(sql, bindings, "create_by = :creator", "creator", param.getCreateBy());
        appendFilter(sql, bindings, "create_time >= :floor", "floor", param.getCreateTimeFloor());
        appendFilter(sql, bindings, "create_time <= :ceil", "ceil", param.getCreateTimeCeil());
        return sql.toString();
    }

    private static void appendFilter(StringBuilder sql, Map<String, Object> bindings, String predicate, String parameter, Object value) {
        if (value != null && (!(value instanceof String text) || CharSequenceUtil.isNotBlank(text))) {
            sql.append(" AND ").append(predicate);
            bindings.put(parameter, value);
        }
    }

    private static MenuDto displayMenu(Row row) {
        var menu = treeMenu(row);
        menu.setDescription(row.get("description", String.class));
        menu.setRowVersion(row.get("row_version", Integer.class));
        menu.setCreateBy(row.get("create_by", String.class));
        menu.setCreateTime(row.get("create_time", LocalDateTime.class));
        menu.setUpdateBy(row.get("update_by", String.class));
        menu.setUpdateTime(row.get("update_time", LocalDateTime.class));
        return menu;
    }

    private static MenuDto treeMenu(Row row) {
        var menu = new MenuDto();
        menu.setId(row.get("id", Integer.class));
        menu.setMenuCode(row.get("menu_code", String.class));
        menu.setMenuName(row.get("menu_name", String.class));
        menu.setIcon(row.get("icon", String.class));
        menu.setMenuUrl(row.get("menu_url", String.class));
        menu.setFatherId(row.get("father_id", Integer.class));
        menu.setOrderId(row.get("order_id", Integer.class));
        menu.setStatus(StatusEnum.fromValue(row.get("status", Integer.class)));
        menu.setShowFlag(YesOrNoEnum.fromValue(Integer.parseInt(row.get("show_flag", String.class))));
        return menu;
    }

    private static QueryWrapper<MenuDto> getQueryWrapper(MenuParam param) {
        QueryWrapper<MenuDto> wrapper = new QueryWrapper<>();
        wrapper.eq(Objects.nonNull(param.getId()), MenuPo.COL_ID, param.getId());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getMenuCode()), MenuPo.COL_MENU_CODE, param.getMenuCode());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getMenuName()), MenuPo.COL_MENU_NAME, param.getMenuName());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getMenuUrl()), MenuPo.COL_MENU_URL, param.getMenuUrl());
        wrapper.eq(Objects.nonNull(param.getFatherId()), MenuPo.COL_PARENT_ID, param.getFatherId());
        wrapper.eq(Objects.nonNull(param.getStatus()), MenuPo.COL_STATUS, param.getStatus());
        wrapper.eq(Objects.nonNull(param.getShowFlag()), MenuPo.COL_SHOW_FLAG, param.getShowFlag());
        wrapper.eq(CharSequenceUtil.isNotBlank(param.getCreateBy()), BaseDto.COL_CREATE_BY, param.getCreateBy());
        wrapper.ge(Objects.nonNull(param.getCreateTimeFloor()), BaseDto.COL_CREATE_TIME, param.getCreateTimeFloor());
        wrapper.le(Objects.nonNull(param.getCreateTimeCeil()), BaseDto.COL_CREATE_TIME, param.getCreateTimeCeil());
        wrapper.orderByAsc(MenuPo.COL_ORDER_ID);
        return wrapper;
    }
}
