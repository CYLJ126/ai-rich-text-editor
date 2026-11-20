package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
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
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import jakarta.annotation.Resource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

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

    @Resource
    private DatabaseClient databaseClient;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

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

    @Override
    public Mono<Boolean> replaceBindings(String actor, String source, List<String> targets, RbacRelationEnum type) {
        var requested = targets == null ? List.<String>of() : targets.stream().distinct().toList();
        boolean roleSource = type == RbacRelationEnum.ROLE_TO_MENU || type == RbacRelationEnum.ROLE_TO_OPERATION;
        var invalidations = roleSource ? new CacheTypeEnum[]{CacheTypeEnum.ROLE, CacheTypeEnum.USER}
                : new CacheTypeEnum[]{CacheTypeEnum.USER};
        String lock = roleSource ? "SELECT id FROM arte_rbac_role WHERE role_code = :source FOR UPDATE"
                : "SELECT id FROM arte_rbac_user WHERE user_name = :source FOR UPDATE";
        return publicTransactionRunner.required(() -> databaseClient.sql(lock).bind("source", source).mapValue(Long.class).one().hasElement()
                .flatMap(sourceExists -> {
                    if (type == RbacRelationEnum.USER_TO_ROLE && !sourceExists) return Mono.just(false);
                    return databaseClient.sql("""
                                    DELETE FROM arte_rbac_relation WHERE source = :source AND binding_type = :type
                                    """).bind("source", source).bind("type", type.getValue()).fetch().rowsUpdated()
                            .flatMap(removed -> Flux.fromIterable(requested).concatMap(target -> insertBinding(actor, source, target, type), 1)
                                    .then(removed == 0 && requested.isEmpty() ? Mono.empty() : Mono.defer(() ->
                                            caches.record(publicTransactionRunner, publicOutboxStore, invalidations)))
                                    .thenReturn(true));
                }));
    }

    private Mono<Void> insertBinding(String actor, String source, String target, RbacRelationEnum type) {
        return databaseClient.sql("""
                        INSERT INTO arte_rbac_relation (source, target, binding_type, create_by, create_time)
                        VALUES (:source, :target, :type, :actor, CURRENT_TIMESTAMP)
                        """).bind("source", source).bind("target", target).bind("type", type.getValue()).bind("actor", actor)
                .fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("RBAC binding was not saved"))).then();
    }

    @Override
    public Mono<Boolean> assignRoleToUsers(String actor, RoleParam param) {
        boolean assign = param.getAssignOrCancel();
        String role = param.getRoleCode();
        var requested = param.getUserNames().stream().filter(CharSequenceUtil::isNotBlank).distinct().toList();
        if (requested.isEmpty()) return Mono.just(false);
        return publicTransactionRunner.required(() -> databaseClient.sql("""
                        SELECT user_name FROM arte_rbac_user WHERE user_name IN (:names) ORDER BY id FOR UPDATE
                        """).bind("names", requested).mapValue(String.class).all().collectList()
                .filter(names -> !names.isEmpty()).flatMap(names -> databaseClient.sql("""
                                SELECT status FROM arte_rbac_role WHERE role_code = :role FOR UPDATE
                                """).bind("role", role).mapValue(String.class).one()
                        .map(status -> StatusEnum.DOING.getValue().toString().equals(status)).defaultIfEmpty(false)
                        .flatMap(enabled -> assign ? addRoleBindings(actor, role, names, enabled) : removeRoleBindings(role, names, enabled)))
                .defaultIfEmpty(false));
    }

    private Mono<Boolean> addRoleBindings(String actor, String role, List<String> users, boolean enabled) {
        // 停用的角色保留绑定记录，沿用唯一键约束，避免重复记录或部分提交。
        var candidates = enabled ? databaseClient.sql("""
                        SELECT u.user_name FROM arte_rbac_user u WHERE u.user_name IN (:names) AND NOT EXISTS (
                            SELECT 1 FROM arte_rbac_relation b
                            WHERE b.source = u.user_name AND b.target = :role AND b.binding_type = 'user_to_role')
                        ORDER BY u.id FOR UPDATE
                        """).bind("names", users).bind("role", role).mapValue(String.class).all().collectList() : Mono.just(users);
        return candidates.flatMap(names -> names.isEmpty() ? Mono.just(false) : Flux.fromIterable(names)
                .concatMap(name -> insertBinding(actor, name, role, RbacRelationEnum.USER_TO_ROLE), 1)
                .then(Mono.defer(() -> caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER))).thenReturn(true));
    }

    private Mono<Boolean> removeRoleBindings(String role, List<String> users, boolean enabled) {
        if (!enabled) return Mono.just(false);
        return databaseClient.sql("""
                        DELETE FROM arte_rbac_relation WHERE source IN (:names) AND target = :role AND binding_type = 'user_to_role'
                        """).bind("names", users).bind("role", role).fetch().rowsUpdated().flatMap(removed -> removed == 0 ? Mono.just(false)
                        : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER).thenReturn(true));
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
