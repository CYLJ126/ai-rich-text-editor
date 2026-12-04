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
        if (requested.stream().anyMatch(CharSequenceUtil::isBlank)) {
            return Mono.just(false);
        }
        return publicTransactionRunner.required(() -> store.lockSource(source, roleSource, !requested.isEmpty())
                .flatMap(canonical -> Flux.fromIterable(requested.stream().sorted().toList())
                        .concatMap(target -> store.lockTarget(target, type), 1).all(Boolean::booleanValue).flatMap(valid -> {
                    if (!valid) {
                        return Mono.just(false);
                    }
                    return store.clear(canonical, type)
                            .flatMap(removed -> Flux.fromIterable(requested).concatMap(target -> store.insert(actor, canonical, target, type), 1)
                                    .then(removed == 0 && requested.isEmpty() ? Mono.empty() : Mono.defer(() ->
                                            caches.record(publicTransactionRunner, publicOutboxStore, invalidations)))
                                    .thenReturn(true));
                })).defaultIfEmpty(false));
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
                .filter(names -> names.size() == requested.size()).flatMap(names -> store.lockActiveRole(role)
                        .filter(Boolean::booleanValue)
                        .flatMap(enabled -> assign ? addRoleBindings(actor, role, names) : removeRoleBindings(role, names)))
                .defaultIfEmpty(false));
    }

    private Mono<Boolean> addRoleBindings(String actor, String role, List<String> users) {
        return store.lockUnassignedUsers(role, users).flatMap(names -> names.isEmpty() ? Mono.just(false) : Flux.fromIterable(names)
                .concatMap(name -> store.insert(actor, name, role, RbacRelationEnum.USER_TO_ROLE), 1)
                .then(Mono.defer(() -> caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER))).thenReturn(true));
    }

    private Mono<Boolean> removeRoleBindings(String role, List<String> users) {
        return store.removeRole(role, users).flatMap(removed -> removed == 0 ? Mono.just(false)
                        : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.USER).thenReturn(true));
    }

}
