package com.arte.app.api.rbac;

import reactor.core.publisher.Mono;
import com.baomidou.mybatisplus.extension.service.IService;
import com.arte.app.pojo.rbac.MenuDto;
import com.arte.app.pojo.rbac.param.MenuParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.pojo.PageView;

import java.util.List;
import java.util.Locale;

/**
 * <p>
 * 菜单表 服务类
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-15
 */
public interface MenuService extends IService<MenuDto> {

    Mono<List<MenuDto>> listRecursive(MenuDto param);

    Mono<Boolean> addMenu(String actor, MenuDto param);

    Mono<Boolean> updateMenu(String actor, MenuDto param);

    Mono<Boolean> deactivateMenu(String actor, MenuParam param);

    MenuDto getMenu(MenuParam param);

    MenuDto getMenuByCode(String menuCode);

    Mono<MenuDto> getDisplayByCode(String menuCode);

    Mono<MenuDto> getDisplay(MenuParam param);

    Mono<PageView<MenuDto>> selectMenus(MenuParam param, Locale locale);

    Mono<PageView<MenuDto>> listMenusBySource(RbacRelationParam param, Locale locale);
}
