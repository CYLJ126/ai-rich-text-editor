package com.arte.app.service.rbac;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.mapper.rbac.RbacRelationMapper;
import com.arte.app.pojo.rbac.MenuDto;
import com.arte.app.pojo.rbac.RbacRelationDto;
import com.arte.app.pojo.rbac.RbacRelationPo;
import com.arte.app.pojo.rbac.RoleDto;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.cache.CacheTypeEnum;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.util.List;
import java.util.Objects;

/**
 * <p>
 * RBAC 关系表服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-13
 */
@Service
public class RbacRelationServiceImpl extends ServiceImpl<RbacRelationMapper, RbacRelationDto> implements RbacRelationService {

    @Resource
    private RbacCaches caches;

    @Override
    public List<RoleDto> listRolesByUserName(String userName) {
        return baseMapper.listRolesByUserName(userName);
    }

    @Override
    public List<MenuDto> listMenusByUserName(String userName) {
        return baseMapper.listMenusByUserName(userName);
    }

    @Override
    public List<RbacRelationDto> listOperationsBySource(RbacRelationParam param) {
        return baseMapper.listBySourceName(param.getBindingType(), param.getSource());
    }

    @Transactional(rollbackFor = Throwable.class)
    @Override
    public Boolean bind(String source, List<String> targets, RbacRelationEnum type) {
        boolean removed = removeRelations(source, type);
        List<String> safeTargets = Objects.requireNonNullElse(targets, List.of());
        if (safeTargets.isEmpty()) {
            if (removed) recordInvalidation(type);
            return true;
        }
        List<RbacRelationDto> relations = safeTargets.stream().distinct().map(targetCode -> {
            RbacRelationDto relation = new RbacRelationDto();
            relation.setBindingType(type);
            relation.setSource(source);
            relation.setTarget(targetCode);
            return relation;
        }).toList();
        if (!this.saveBatch(relations)) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return false;
        }
        recordInvalidation(type);
        return true;
    }

    @Transactional(rollbackFor = Throwable.class)
    @Override
    public Boolean deleteBySource(String source, RbacRelationEnum type) {
        boolean removed = removeRelations(source, type);
        if (removed) recordInvalidation(type);
        return removed;
    }

    private boolean removeRelations(String source, RbacRelationEnum type) {
        QueryWrapper<RbacRelationDto> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq(RbacRelationPo.COL_BINDING_TYPE, type)
                .eq(RbacRelationPo.COL_SOURCE, source);
        return this.remove(queryWrapper);
    }

    private void recordInvalidation(RbacRelationEnum type) {
        if (type == RbacRelationEnum.ROLE_TO_MENU || type == RbacRelationEnum.ROLE_TO_OPERATION) {
            caches.record(CacheTypeEnum.ROLE, CacheTypeEnum.USER);
        } else {
            caches.record(CacheTypeEnum.USER);
        }
    }

    @Override
    public List<RbacRelationDto> listBySource(String source, RbacRelationEnum type) {
        QueryWrapper<RbacRelationDto> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq(RbacRelationPo.COL_BINDING_TYPE, type)
                .eq(RbacRelationPo.COL_SOURCE, source);
        return this.list(queryWrapper);
    }

    @Override
    public List<RbacRelationDto> listByTarget(String target, RbacRelationEnum type) {
        QueryWrapper<RbacRelationDto> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq(RbacRelationPo.COL_BINDING_TYPE, type)
                .eq(RbacRelationPo.COL_TARGET, target);
        return this.list(queryWrapper);
    }
}
