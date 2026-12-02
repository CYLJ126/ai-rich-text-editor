package com.arte.app.service.rbac;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.pojo.rbac.MenuOperationDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.cache.CacheTypeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.spi.platform.PublicOutboxStore;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.*;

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
public class MenuOperationServiceImpl implements MenuOperationService {

    @Resource
    private RbacCaches caches;

    private final R2dbcRbacMenuOperationStore store;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    public MenuOperationServiceImpl(DatabaseClient databaseClient) {
        this.store = new R2dbcRbacMenuOperationStore(databaseClient);
    }

    @Override
    public Mono<PageView<MenuOperationDto>> selectMenuOperations(MenuOperationParam param, Locale locale) {
        Mono<PageView<MenuOperationDto>> page = store.page(param, locale);
        return publicTransactionRunner.readOnly(() -> page);
    }

    @Override
    public Mono<PageView<MenuOperationDto>> listMenuOperationsBySource(RbacRelationParam param, Locale locale) {
        return publicTransactionRunner.readOnly(() -> store.assignments(param, locale));
    }

    @Override
    public Mono<MenuOperationDto> getMenuOperation(MenuOperationParam param) {
        if (param.getId() != null || param.getStatus() != null || CharSequenceUtil.isNotBlank(param.getOperationName())) {
            return store.detail(param);
        }
        String key = getCacheKey(param);
        return caches.read(CacheTypeEnum.MENU_OPERATION, key, MenuOperationDto.class, store.detail(param));
    }

    @Override
    public Mono<Boolean> addMenuOperation(String actor, MenuOperationDto operation) {
        Mono<Boolean> exists = store.exists(operation);
        return publicTransactionRunner.required(() -> exists.flatMap(found -> found ? Mono.just(false)
                : recordOperationWrite(store.insert(actor, operation))));
    }

    @Override
    public Mono<Boolean> updateMenuOperation(String actor, MenuOperationDto operation) {
        Mono<Long> update = store.update(actor, operation);
        return publicTransactionRunner.required(() -> recordOperationWrite(update));
    }

    private Mono<Boolean> recordOperationWrite(Mono<Long> rowsUpdated) {
        return rowsUpdated.flatMap(changed -> changed != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.MENU_OPERATION, CacheTypeEnum.ROLE, CacheTypeEnum.USER)
                        .thenReturn(true));
    }

    @Override
    public Mono<Boolean> deactivateMenuOperation(String actor, MenuOperationParam param) {
        StatusEnum status = param.getStatus();
        if (status != StatusEnum.CLOSED && status != StatusEnum.DOING) {
            return Mono.just(false);
        }
        long offset = Math.multiplyExact(Math.max(1L, param.getCurrent()) - 1, 999999L);
        return publicTransactionRunner.required(() -> store.lockOperations(param, offset).flatMap(operations -> {
                    if (operations.isEmpty()) {
                        return Mono.just(true);
                    }
                    return Flux.fromIterable(CollUtil.split(operations, 1000))
                            .concatMap(batch -> store.changeOperationStatus(actor, status, batch), 1)
                            .then(Mono.defer(() -> caches.record(publicTransactionRunner, publicOutboxStore,
                                    CacheTypeEnum.MENU_OPERATION, CacheTypeEnum.ROLE, CacheTypeEnum.USER))).thenReturn(true);
                }));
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
