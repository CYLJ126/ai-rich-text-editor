package com.arte.app.service.rbac;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.api.rbac.RoleService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.mapper.rbac.RoleMapper;
import com.arte.app.pojo.BaseDto;
import com.arte.app.pojo.rbac.RbacRelationDto;
import com.arte.app.pojo.rbac.RbacRelationPo;
import com.arte.app.pojo.rbac.RoleDto;
import com.arte.app.pojo.rbac.RolePo;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.app.pojo.rbac.param.RoleParam;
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
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.*;

/**
 * @author zhangsc
 * @since 2026/3/6 13:39
 */
@Slf4j
@Service
public class RoleServiceImpl extends ServiceImpl<RoleMapper, RoleDto> implements RoleService {

    @Resource
    private RbacRelationService rbacRelationService;

    @Resource
    private RbacCaches caches;

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    private static final String ROLE_COLUMNS = "id, role_code, role_name, status, description, row_version, create_by, create_time, update_by, update_time";

    @Override
    public Mono<PageView<RoleDto>> selectRoles(RoleParam param, Locale locale) {
        long current = param.getCurrent(), size = param.getSize();
        if (current < 1 || size < 1) return Mono.error(new IllegalArgumentException("invalid page bounds"));
        long offset = Math.multiplyExact(current - 1, size);
        var bindings = new LinkedHashMap<String, Object>();
        String from = roleFilters(param, bindings);
        var count = databaseClient.sql("SELECT COUNT(*)" + from).bindValues(bindings).mapValue(Long.class).one();
        var page = databaseClient.sql("SELECT " + ROLE_COLUMNS + from + " ORDER BY id LIMIT :size OFFSET :offset")
                .bindValues(bindings).bind("size", size).bind("offset", offset).map((row, metadata) -> displayRole(row)).all().collectList();
        return publicTransactionRunner.readOnly(() -> count.flatMap(total ->
                (total <= offset ? Mono.just(List.<RoleDto>of()) : page).map(rows -> {
                    var result = new PageView<RoleDto>(locale);
                    result.setCurrent(current);
                    result.setSize(size);
                    result.setTotal(total);
                    result.setRecords(rows);
                    return result;
                })));
    }

    @Override
    public Mono<PageView<RoleDto>> listRolesByUser(String userName, Locale locale) {
        return publicTransactionRunner.readOnly(() -> databaseClient.sql("""
                        SELECT user_name FROM arte_rbac_user WHERE user_name = :name LIMIT 2
                        """).bind("name", userName).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Account unavailable")))
                .flatMap(name -> databaseClient.sql("SELECT " + ROLE_COLUMNS + """
                                , (rb.status = '1' AND EXISTS (SELECT 1 FROM arte_rbac_relation r
                                    WHERE r.source = :name AND r.binding_type = 'user_to_role' AND r.target = rb.role_code)) AS assigned
                                FROM arte_rbac_role rb ORDER BY id
                                """).bind("name", name).map((row, metadata) -> {
                            var item = displayRole(row);
                            if (Long.valueOf(1).equals(row.get("assigned", Long.class))) item.setAssigned(true);
                            return item;
                        }).all().collectList().map(rows -> PageView.success(rows, locale))));
    }

    @Override
    public RoleDto getRole(RoleParam param) {
        RoleDto role = this.getOne(getQueryWrapper(param));
        if (role == null) {
            return null;
        }
        role.setMenuOperations(rbacRelationService.listOperationsBySource(new RbacRelationParam()
                .setBindingType(RbacRelationEnum.ROLE_TO_OPERATION).setSource(role.getRoleCode())).stream().map(RbacRelationDto::getTarget).toList());
        role.setMenus(rbacRelationService.listBySource(role.getRoleCode(), RbacRelationEnum.ROLE_TO_MENU).stream().map(RbacRelationDto::getTarget).toList());
        return role;
    }

    @Override
    public RoleDto getRoleByCode(String roleCode) {
        if (CharSequenceUtil.isBlank(roleCode)) return null;
        return getRole(new RoleParam().setRoleCode(roleCode));
    }

    @Override
    public Mono<RoleDto> getDisplayByCode(RoleParam param) {
        String roleCode = param.getRoleCode();
        Mono<RoleDto> source = readRole(param);
        if (CharSequenceUtil.isBlank(roleCode) || param.getId() != null || CharSequenceUtil.isNotBlank(param.getRoleName())
                || param.getStatus() != null || CharSequenceUtil.isNotBlank(param.getCreateBy())
                || param.getCreateTimeFloor() != null || param.getCreateTimeCeil() != null) {
            return source;
        }
        return caches.read(CacheTypeEnum.ROLE, roleCode, RoleDto.class, source);
    }

    private Mono<RoleDto> readRole(RoleParam param) {
        var bindings = new LinkedHashMap<String, Object>();
        String from = roleFilters(param, bindings);
        return databaseClient.sql("SELECT " + ROLE_COLUMNS + from + " LIMIT 2").bindValues(bindings)
                .map((row, metadata) -> displayRole(row)).one().flatMap(this::loadDisplayRelations);
    }

    private static String roleFilters(RoleParam param, Map<String, Object> bindings) {
        var sql = new StringBuilder(" FROM arte_rbac_role WHERE 1 = 1");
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
        var role = new RoleDto();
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

    @Override
    public Mono<Boolean> addRole(String actor, RoleDto role) {
        var bindings = new LinkedHashMap<String, Object>();
        String from = roleFilters(new RoleParam().setRoleCode(role.getRoleCode()), bindings);
        return publicTransactionRunner.required(() -> databaseClient.sql("SELECT id" + from + " LIMIT 1")
                .bindValues(bindings).mapValue(Integer.class).one().hasElement().flatMap(exists -> {
                    if (exists) return Mono.just(false);
                    var statement = databaseClient.sql("""
                            INSERT INTO arte_rbac_role (id, role_code, role_name, status, description, row_version,
                                create_by, create_time, update_by, update_time)
                            VALUES (:id, :code, :name, :status, :description, :version, :actor, CURRENT_TIMESTAMP, :actor, CURRENT_TIMESTAMP)
                            """).bind("code", role.getRoleCode()).bind("name", role.getRoleName())
                            .bind("status", role.getStatus().getValue().toString()).bind("actor", actor)
                            .bind("version", Objects.requireNonNullElse(role.getRowVersion(), 0));
                    statement = role.getId() == null ? statement.bindNull("id", Integer.class) : statement.bind("id", role.getId());
                    statement = role.getDescription() == null ? statement.bindNull("description", String.class)
                            : statement.bind("description", role.getDescription());
                    return recordRoleWrite(statement);
                }));
    }

    @Override
    public Mono<Boolean> updateRole(String actor, RoleDto role) {
        var bindings = new LinkedHashMap<String, Object>();
        var sql = new StringBuilder("UPDATE arte_rbac_role SET update_by = :actor, update_time = CURRENT_TIMESTAMP");
        updateField(sql, bindings, "role_code", role.getRoleCode());
        updateField(sql, bindings, "role_name", role.getRoleName());
        updateField(sql, bindings, "status", role.getStatus() == null ? null : role.getStatus().getValue().toString());
        updateField(sql, bindings, "description", role.getDescription());
        updateField(sql, bindings, "row_version", role.getRowVersion());
        var statement = databaseClient.sql(sql.append(" WHERE id = :id").toString()).bindValues(bindings)
                .bind("actor", actor).bind("id", role.getId());
        return publicTransactionRunner.required(() -> recordRoleWrite(statement));
    }

    @Override
    public Mono<Boolean> deactivateRole(String actor, RoleParam param) {
        return publicTransactionRunner.required(() -> recordRoleWrite(databaseClient.sql("""
                        UPDATE arte_rbac_role SET status = :closed, update_by = :actor, update_time = CURRENT_TIMESTAMP
                        WHERE role_code = :code AND id = :id
                        """).bind("closed", StatusEnum.CLOSED.getValue().toString()).bind("actor", actor)
                .bind("code", param.getRoleCode()).bind("id", param.getId())));
    }

    private static void updateField(StringBuilder sql, Map<String, Object> bindings, String column, Object value) {
        if (value != null) {
            sql.append(", ").append(column).append(" = :").append(column);
            bindings.put(column, value);
        }
    }

    private Mono<Boolean> recordRoleWrite(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().flatMap(changed -> changed != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.ROLE, CacheTypeEnum.USER).thenReturn(true));
    }

    @Override
    public Collection<String> getAuthorities(RoleParam param) {
        RoleDto role = getRoleByCode(param.getRoleCode());
        return role == null || !StatusEnum.isNormal(role.getStatus()) ? Set.of() : Set.copyOf(role.getMenuOperations());
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public void cancelOperationsToRole(Collection<String> roleCodes, Collection<String> operationCodes) {
        if (CollUtil.isEmpty(operationCodes)) {
            log.info("操作代码不能为空！");
            return;
        }
        QueryWrapper<RbacRelationDto> queryWrapper = new QueryWrapper<>();
        queryWrapper.in(CollUtil.isNotEmpty(roleCodes), RbacRelationPo.COL_SOURCE, roleCodes);
        queryWrapper.in(RbacRelationPo.COL_TARGET, operationCodes);
        queryWrapper.eq(RbacRelationPo.COL_BINDING_TYPE, RbacRelationEnum.ROLE_TO_OPERATION);
        List<RbacRelationDto> relations = rbacRelationService.list(queryWrapper);
        if (!relations.isEmpty() && rbacRelationService.removeBatchByIds(relations)) {
            caches.record(CacheTypeEnum.ROLE, CacheTypeEnum.USER);
        }
    }

    private static QueryWrapper<RoleDto> getQueryWrapper(RoleParam roleParam) {
        QueryWrapper<RoleDto> wrapper = new QueryWrapper<>();
        wrapper.eq(Objects.nonNull(roleParam.getId()), "id", roleParam.getId());
        wrapper.eq(CharSequenceUtil.isNotBlank(roleParam.getRoleCode()), RolePo.COL_ROLE_CODE, roleParam.getRoleCode());
        wrapper.eq(CharSequenceUtil.isNotBlank(roleParam.getRoleName()), RolePo.COL_ROLE_NAME, roleParam.getRoleName());
        wrapper.eq(Objects.nonNull(roleParam.getStatus()), RolePo.COL_STATUS, roleParam.getStatus());
        wrapper.eq(CharSequenceUtil.isNotBlank(roleParam.getCreateBy()), BaseDto.COL_CREATE_BY, roleParam.getCreateBy());
        wrapper.ge(Objects.nonNull(roleParam.getCreateTimeFloor()), BaseDto.COL_CREATE_TIME, roleParam.getCreateTimeFloor());
        wrapper.le(Objects.nonNull(roleParam.getCreateTimeCeil()), BaseDto.COL_CREATE_TIME, roleParam.getCreateTimeCeil());
        return wrapper;
    }
}
