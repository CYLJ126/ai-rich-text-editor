package com.arte.app.service.rbac;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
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
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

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

    @Override
    public PageView<RoleDto> selectRoles(RoleParam param) {
        return this.page(param, getQueryWrapper(param));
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
        if (CharSequenceUtil.isBlank(roleCode) || param.getId() != null || CharSequenceUtil.isNotBlank(param.getRoleName())
                || param.getStatus() != null || CharSequenceUtil.isNotBlank(param.getCreateBy())
                || param.getCreateTimeFloor() != null || param.getCreateTimeCeil() != null) {
            return Mono.fromCallable(() -> getRole(param)).subscribeOn(Schedulers.boundedElastic());
        }
        return caches.read(CacheTypeEnum.ROLE, roleCode, RoleDto.class, () -> getRoleByCode(roleCode));
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean addRole(RoleDto param) {
        if (this.exists(getQueryWrapper(new RoleParam().setRoleCode(param.getRoleCode())))) return false;
        boolean created = this.save(param);
        if (created) caches.record(CacheTypeEnum.ROLE, CacheTypeEnum.USER);
        return created;
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean updateRole(RoleDto param) {
        boolean updated = this.updateById(param);
        if (updated) caches.record(CacheTypeEnum.ROLE, CacheTypeEnum.USER);
        return updated;
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public Boolean deactivateRole(RoleParam param) {
        UpdateWrapper<RoleDto> wrapper = new UpdateWrapper<>();
        wrapper.set(RolePo.COL_STATUS, StatusEnum.CLOSED);
        wrapper.eq(RolePo.COL_ROLE_CODE, param.getRoleCode());
        wrapper.eq(RolePo.COL_ID, param.getId());
        boolean result = this.update(wrapper);
        if (result) caches.record(CacheTypeEnum.ROLE, CacheTypeEnum.USER);
        return result;
    }

    @Override
    public Collection<String> getAuthorities(RoleParam param) {
        RoleDto role = getRoleByCode(param.getRoleCode());
        return role == null || !StatusEnum.isNormal(role.getStatus()) ? Set.of() : Set.copyOf(role.getMenuOperations());
    }

    @Override
    public Boolean assignOperationsToRole(RoleParam param) {
        return rbacRelationService.bind(param.getRoleCode(), param.getMenuOperations(), RbacRelationEnum.ROLE_TO_OPERATION);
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

    @Override
    public Boolean assignMenusToRole(RoleParam roleParam) {
        return rbacRelationService.bind(roleParam.getRoleCode(), roleParam.getMenus(), RbacRelationEnum.ROLE_TO_MENU);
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
