package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import jakarta.annotation.Resource;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * <p>
 * RBAC 关系表服务实现类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-13
 */
@Service
public class RbacRelationServiceImpl implements RbacRelationService {

    @Resource
    private RbacCaches caches;

    private final R2dbcRbacRelationStore store;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    public RbacRelationServiceImpl(DatabaseClient databaseClient) {
        this.store = new R2dbcRbacRelationStore(databaseClient);
    }

    @Override
    public Mono<Boolean> replaceBindings(String actor, String source, List<String> targets, RbacRelationEnum type) {
        List<String> requested = targets == null ? List.<String>of() : targets.stream().distinct().toList();
        boolean roleSource = type == RbacRelationEnum.ROLE_TO_MENU || type == RbacRelationEnum.ROLE_TO_OPERATION;
        CacheTypeEnum[] invalidations = roleSource ? new CacheTypeEnum[]{CacheTypeEnum.ROLE, CacheTypeEnum.USER}
                : new CacheTypeEnum[]{CacheTypeEnum.USER};
        return publicTransactionRunner.required(() -> store.lockSource(source, roleSource)
                .flatMap(sourceExists -> {
                    if (type == RbacRelationEnum.USER_TO_ROLE && !sourceExists) {
                        return Mono.just(false);
                    }
                    return store.clear(source, type)
                            .flatMap(removed -> Flux.fromIterable(requested).concatMap(target -> store.insert(actor, source, target, type), 1)
                                    .then(removed == 0 && requested.isEmpty() ? Mono.empty() : Mono.defer(() ->
                                            caches.record(publicTransactionRunner, publicOutboxStore, invalidations)))
                                    .thenReturn(true));
                }));
    }

    @Override
    public Mono<Boolean> assignRoleToUsers(String actor, RoleParam param) {
        boolean assign = param.getAssignOrCancel();
        String role = param.getRoleCode();
        List<String> requested = param.getUserNames().stream().filter(CharSequenceUtil::isNotBlank).distinct().toList();
        if (requested.isEmpty()) {
            return Mono.just(false);
        }
        return publicTransactionRunner.required(() -> store.lockUsers(requested)
                .filter(names -> !names.isEmpty()).flatMap(names -> store.lockActiveRole(role)
                        .flatMap(enabled -> assign ? addRoleBindings(actor, role, names, enabled) : removeRoleBindings(role, names, enabled)))
                .defaultIfEmpty(false));
    }

    private Mono<Boolean> addRoleBindings(String actor, String role, List<String> users, boolean enabled) {
        // 停用的角色保留绑定记录，沿用唯一键约束，避免重复记录或部分提交。
        Mono<List<String>> candidates = enabled ? store.lockUnassignedUsers(role, users) : Mono.just(users);
        return candidates.flatMap(names -> names.isEmpty() ? Mono.just(false) : Flux.fromIterable(names)
                .concatMap(name -> store.insert(actor, name, role, RbacRelationEnum.USER_TO_ROLE), 1)
                .then(Mono.defer(() -> caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER))).thenReturn(true));
    }

    private Mono<Boolean> removeRoleBindings(String role, List<String> users, boolean enabled) {
        if (!enabled) {
            return Mono.just(false);
        }
        return store.removeRole(role, users).flatMap(removed -> removed == 0 ? Mono.just(false)
                        : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER).thenReturn(true));
    }

}
