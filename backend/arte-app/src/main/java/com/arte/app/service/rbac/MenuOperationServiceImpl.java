package com.arte.app.service.rbac;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.api.rbac.RoleService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.mapper.rbac.MenuOperationMapper;
import com.arte.app.pojo.rbac.MenuOperationDto;
import com.arte.app.pojo.rbac.MenuOperationPo;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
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
    private RoleService roleService;

    @Resource
    private UserService userService;

    @Resource
    private RbacCaches caches;

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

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
        if (param.getStatus() != null) {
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

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean addMenuOperation(MenuOperationDto param) {
        var byKey = new MenuOperationParam().setMenuCodes(Set.of(param.getMenuCode())).setOperationCode(param.getOperationCode());
        if (this.exists(getQueryWrapper(byKey))) return false;
        boolean created = this.save(param);
        if (created) recordCacheChange();
        return created;
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean updateMenuOperation(MenuOperationDto param) {
        boolean updated = this.updateById(param);
        if (updated) recordCacheChange();
        return updated;
    }

    @Transactional(rollbackFor = Throwable.class)
    @Override
    public Boolean deactivateMenuOperation(MenuOperationParam menuOperationParam) {
        menuOperationParam.setSize(999999);
        StatusEnum targetStatus = menuOperationParam.getStatus();
        menuOperationParam.setStatus(null);
        if (StatusEnum.CLOSED.equals(targetStatus)) {
            boolean updated = innerDeactivateMenuOperation(menuOperationParam);
            if (!updated) TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return updated;
        } else if (StatusEnum.DOING.equals(targetStatus)) {
            boolean updated = activateMenuOperation(menuOperationParam);
            if (!updated) TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return updated;
        } else {
            log.info("操作权限状态异常，菜单：{}，操作码：{}，状态：{}", menuOperationParam.getMenuCodes(), menuOperationParam.getOperationCode(), targetStatus);
            return false;
        }
    }

    private boolean innerDeactivateMenuOperation(MenuOperationParam param) {
        PageView<MenuOperationDto> menuOperations = this.page(param, getQueryWrapper(param));
        int size = menuOperations.getRecords().size();
        Set<String> authoritiesToCancel = new HashSet<>(size);
        List<Integer> idsToClose = new ArrayList<>(size);
        menuOperations.forEach(menuOperation -> {
            idsToClose.add(menuOperation.getId());
            authoritiesToCancel.add(menuOperation.getAuthority());
        });
        boolean result = CollUtil.split(idsToClose, 1000).stream().allMatch(idBatch -> {
            UpdateWrapper<MenuOperationDto> updateWrapper = new UpdateWrapper<>();
            updateWrapper.set(MenuOperationPo.COL_STATUS, StatusEnum.CLOSED);
            updateWrapper.in(MenuOperationPo.COL_ID, idBatch);
            return this.update(updateWrapper);
        });
        if (result && !idsToClose.isEmpty()) {
            recordCacheChange();
            // 停用操作后，删除相关角色和用户权限关系
            roleService.cancelOperationsToRole(Collections.emptyList(), authoritiesToCancel);
            userService.cancelOperationsToUser(Collections.emptyList(), authoritiesToCancel);
        }
        return result;
    }

    private boolean activateMenuOperation(MenuOperationParam param) {
        PageView<MenuOperationDto> menuOperations = this.page(param, getQueryWrapper(param));
        int size = menuOperations.getRecords().size();
        List<Integer> idsToActive = new ArrayList<>(size);
        menuOperations.forEach(menuOperation -> {
            idsToActive.add(menuOperation.getId());
            menuOperation.setStatus(StatusEnum.DOING);
        });
        boolean result = CollUtil.split(idsToActive, 1000).stream().allMatch(idBatch -> {
            UpdateWrapper<MenuOperationDto> updateWrapper = new UpdateWrapper<>();
            updateWrapper.set(MenuOperationPo.COL_STATUS, StatusEnum.DOING);
            updateWrapper.in(MenuOperationPo.COL_ID, idBatch);
            return this.update(updateWrapper);
        });
        if (result && !idsToActive.isEmpty()) recordCacheChange();
        return result;
    }

    private void recordCacheChange() {
        caches.record(CacheTypeEnum.MENU_OPERATION, CacheTypeEnum.ROLE, CacheTypeEnum.USER);
    }

    private static String getCacheKey(MenuOperationParam param) {
        Set<String> menuCodes = param.getMenuCodes();
        if (CollUtil.size(menuCodes) != 1 || CharSequenceUtil.isBlank(param.getOperationCode())) {
            throw new IllegalArgumentException("查询菜单操作缓存时，必须指定唯一的菜单编码和操作编码");
        }
        String menuCode = menuCodes.iterator().next();
        return menuCode.length() + ":" + menuCode + ":" + param.getOperationCode();
    }

    private static QueryWrapper<MenuOperationDto> getQueryWrapper(MenuOperationParam menuOperationParam) {
        QueryWrapper<MenuOperationDto> wrapper = new QueryWrapper<>();
        wrapper.eq(Objects.nonNull(menuOperationParam.getId()), MenuOperationPo.COL_ID, menuOperationParam.getId());
        wrapper.in(CollUtil.isNotEmpty(menuOperationParam.getMenuCodes()), MenuOperationPo.COL_MENU_CODE, menuOperationParam.getMenuCodes());
        wrapper.eq(CharSequenceUtil.isNotBlank(menuOperationParam.getOperationCode()), MenuOperationPo.COL_OPERATION_CODE, menuOperationParam.getOperationCode());
        wrapper.eq(CharSequenceUtil.isNotBlank(menuOperationParam.getOperationName()), MenuOperationPo.COL_OPERATION_NAME, menuOperationParam.getOperationName());
        wrapper.eq(Objects.nonNull(menuOperationParam.getStatus()), MenuOperationPo.COL_STATUS, menuOperationParam.getStatus());
        return wrapper;
    }
}
