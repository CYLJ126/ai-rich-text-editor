package com.arte.app.service.rbac;

import reactor.core.publisher.Mono;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.api.rbac.MenuService;
import com.arte.app.pojo.rbac.MenuDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.MenuParam;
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
public class MenuServiceImpl implements MenuService {

    @Resource
    private MenuOperationService menuOperationService;

    @Resource
    private RbacCaches caches;

    private final R2dbcRbacMenuStore store;

    @Resource
    private PublicTransactionRunner publicTransactionRunner;

    @Resource
    private PublicOutboxStore publicOutboxStore;

    public MenuServiceImpl(DatabaseClient databaseClient) {
        this.store = new R2dbcRbacMenuStore(databaseClient);
    }

    @Override
    public Mono<List<MenuDto>> listRecursive(MenuDto param) {
        return store.flatTree(param).map(MenuServiceImpl::menuTree);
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
        Mono<Long> insert = store.insert(actor, menu);
        return publicTransactionRunner.required(() -> recordMenuWrite(insert));
    }

    @Override
    public Mono<Boolean> updateMenu(String actor, MenuDto menu) {
        Mono<Long> update = store.update(actor, menu);
        return publicTransactionRunner.required(() -> recordMenuWrite(update));
    }

    private Mono<Boolean> recordMenuWrite(Mono<Long> rowsUpdated) {
        return rowsUpdated.flatMap(changed -> changed != 1 ? Mono.just(false)
                : caches.record(publicTransactionRunner, publicOutboxStore, CacheTypeEnum.MENU, CacheTypeEnum.ROLE, CacheTypeEnum.USER)
                        .thenReturn(true));
    }

    @Override
    public Mono<Boolean> deactivateMenu(String actor, MenuParam param) {
        return publicTransactionRunner.required(() -> recordMenuWrite(store.deactivate(actor, param)).flatMap(changed -> changed
                        ? menuOperationService.deactivateMenuOperation(actor,
                                new MenuOperationParam().setMenuCodes(Set.of(param.getMenuCode())).setStatus(StatusEnum.CLOSED))
                        : Mono.just(false)));
    }

    @Override
    public Mono<MenuDto> getDisplayByCode(String menuCode) {
        if (CharSequenceUtil.isBlank(menuCode)) {
            return Mono.empty();
        }
        return caches.read(CacheTypeEnum.MENU, menuCode, MenuDto.class, store.detailByCode(menuCode));
    }

    @Override
    public Mono<MenuDto> getDisplay(MenuParam param) {
        if (CharSequenceUtil.isNotBlank(param.getMenuCode())) {
            return getDisplayByCode(param.getMenuCode());
        }
        return store.detail(param);
    }

    @Override
    public Mono<PageView<MenuDto>> selectMenus(MenuParam param, Locale locale) {
        Mono<PageView<MenuDto>> page = store.page(param, locale);
        return publicTransactionRunner.readOnly(() -> page);
    }

    @Override
    public Mono<PageView<MenuDto>> listMenusBySource(RbacRelationParam param, Locale locale) {
        return publicTransactionRunner.readOnly(() -> store.assignments(param, locale));
    }

}
