package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.RoleService;
import com.arte.app.pojo.rbac.RoleDto;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PublicOutboxStore;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * @author zhangsc
 * @since 2026/3/6 13:39
 */
@Slf4j
@Service
public class RoleServiceImpl implements RoleService {

    @Resource
    private RbacCaches caches;

    private final R2dbcRbacRoleStore store;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    public RoleServiceImpl(DatabaseClient databaseClient) {
        this.store = new R2dbcRbacRoleStore(databaseClient);
    }

    @Override
    public Mono<PageView<RoleDto>> selectRoles(RoleParam param, Locale locale) {
        Mono<PageView<RoleDto>> page = store.page(param, locale);
        return publicTransactionRunner.readOnly(() -> page);
    }

    @Override
    public Mono<PageView<RoleDto>> listRolesByUser(String userName, Locale locale) {
        return publicTransactionRunner.readOnly(() -> store.assignments(userName, locale));
    }

    @Override
    public Mono<RoleDto> getDisplayByCode(RoleParam param) {
        String roleCode = param.getRoleCode();
        Mono<RoleDto> source = store.detail(param);
        if (CharSequenceUtil.isBlank(roleCode) || param.getId() != null || CharSequenceUtil.isNotBlank(param.getRoleName())
                || param.getStatus() != null || CharSequenceUtil.isNotBlank(param.getCreateBy())
                || param.getCreateTimeFloor() != null || param.getCreateTimeCeil() != null) {
            return source;
        }
        return caches.read(CacheTypeEnum.ROLE, roleCode, RoleDto.class, source);
    }

    @Override
    public Mono<Boolean> addRole(String actor, RoleDto role) {
        Mono<Boolean> exists = store.exists(role);
        return publicTransactionRunner.required(() -> exists.flatMap(found -> found ? Mono.just(false)
                : recordRoleWrite(store.insert(actor, role))));
    }

    @Override
    public Mono<Boolean> updateRole(String actor, RoleDto role) {
        Mono<Long> update = store.update(actor, role);
        return publicTransactionRunner.required(() -> recordRoleWrite(update));
    }

    @Override
    public Mono<Boolean> deactivateRole(String actor, RoleParam param) {
        return publicTransactionRunner.required(() -> recordRoleWrite(store.deactivate(actor, param)));
    }

    private Mono<Boolean> recordRoleWrite(Mono<Long> rowsUpdated) {
        return rowsUpdated.flatMap(changed -> changed != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.ROLE, CacheTypeEnum.USER).thenReturn(true));
    }

}
