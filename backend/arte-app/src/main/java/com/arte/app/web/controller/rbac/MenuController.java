package com.arte.app.web.controller.rbac;

import reactor.core.publisher.Mono;
import com.arte.core.i18n.MessageUtils;

import cn.hutool.core.lang.Assert;
import com.arte.app.api.rbac.MenuService;
import com.arte.app.pojo.rbac.MenuDto;
import com.arte.app.pojo.rbac.param.MenuParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.app.service.rbac.RbacGrantAdministration;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * <p>
 * 菜单表 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-15
 */
@Slf4j
@RestController
@RequestMapping("/rbac/menu")
public class MenuController {

    @Resource
    private MenuService menuService;

    @Resource
    private RbacGrantAdministration grants;

    @PostMapping("/listRecursiveMenus")
    @PreAuthorize("hasAnyAuthority('admin','menu:list')")
    public Mono<ResultContext<List<MenuDto>>> listRecursiveMenus(@RequestBody MenuDto param, Locale locale) {
        return menuService.listRecursive(param).map(menus -> ResultContext.success(menus, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/addMenu")
    @PreAuthorize("hasAnyAuthority('admin','menu:add')")
    public Mono<ResultContext<Boolean>> addMenu(Authentication authentication, @RequestBody MenuDto param, Locale locale, ServerWebExchange exchange) {
        return Mono.defer(() -> grants.change(authentication, "menu:add", "rbac.menu.created",
                        PlatformHttpContext.traceId(exchange), Map.of("target", Objects.toString(param.getMenuCode(), "")),
                        () -> menuService.addMenu(authentication.getName(), param)))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/updateMenu")
    @PreAuthorize("hasAnyAuthority('admin','menu:update')")
    public Mono<ResultContext<Boolean>> updateMenu(Authentication authentication, @RequestBody MenuDto param, Locale locale, ServerWebExchange exchange) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.menuIdRequired"));
        return Mono.defer(() -> grants.change(authentication, "menu:update", "rbac.menu.updated",
                        PlatformHttpContext.traceId(exchange), Map.of("target", Objects.toString(param.getId(), "")),
                        () -> menuService.updateMenu(authentication.getName(), param)))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/deactivateMenu")
    @PreAuthorize("hasAnyAuthority('admin','menu:delete')")
    public Mono<ResultContext<Boolean>> deactivateMenu(Authentication authentication, @RequestBody MenuParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.menuIdRequired"));
        Assert.notBlank(param.getMenuCode(), MessageUtils.get("error.field.menuCodeRequired"));
        return Mono.defer(() -> grants.change(authentication, "menu:delete", "rbac.menu.deactivated",
                        PlatformHttpContext.traceId(exchange), Map.of("target", Objects.toString(param.getMenuCode(), "")),
                        () -> menuService.deactivateMenu(authentication.getName(), param)))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/getMenu")
    @PreAuthorize("hasAnyAuthority('admin','menu:list')")
    public Mono<ResultContext<MenuDto>> getMenu(@RequestBody MenuParam param, Locale locale) {
        return menuService.getDisplay(param).map(menu -> ResultContext.success(menu, ResultCodeEnum.SUCCESS, locale))
                .defaultIfEmpty(ResultContext.success(null, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/getMenuByCode")
    @PreAuthorize("hasAnyAuthority('admin','menu:list')")
    public Mono<ResultContext<MenuDto>> getMenuByCode(@RequestBody MenuParam param) {
        Assert.notBlank(param.getMenuCode(), MessageUtils.get("error.field.menuCodeRequired"));
        return menuService.getDisplayByCode(param.getMenuCode()).map(ResultContext::success)
                .defaultIfEmpty(ResultContext.success());
    }

    @PostMapping("/listMenu")
    @PreAuthorize("hasAnyAuthority('admin','menu:list')")
    public Mono<PageView<MenuDto>> listMenu(@RequestBody MenuParam param, Locale locale) {
        return menuService.selectMenus(param, locale);
    }

    @PostMapping("/listMenusBySource")
    @PreAuthorize("hasAnyAuthority('admin','menu:list')")
    public Mono<PageView<MenuDto>> listMenusBySource(@RequestBody RbacRelationParam param, Locale locale) {
        return menuService.listMenusBySource(param, locale);
    }
}
