package com.arte.app.web.controller.rbac;

import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.pojo.rbac.MenuOperationDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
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
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * <p>
 * 菜单操作表 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2025-03-15
 */
@Slf4j
@RestController
@RequestMapping("/rbac/menuOperation")
public class MenuOperationController {

    @Resource
    private MenuOperationService menuOperationService;

    @PostMapping("/listMenuOperations")
    @PreAuthorize("hasAnyAuthority('admin','menuOperation:list')")
    public Mono<PageView<MenuOperationDto>> listMenuOperations(@RequestBody MenuOperationParam param, Locale locale) {
        return Mono.defer(() -> menuOperationService.selectMenuOperations(param, locale))
                .onErrorResume(failure -> Mono.just(PageView.exception(failure, locale)));
    }

    @PostMapping("/listMenuOperationsBySource")
    @PreAuthorize("hasAnyAuthority('admin','menuOperation:list')")
    public Mono<PageView<MenuOperationDto>> listMenuOperationsBySource(@RequestBody RbacRelationParam param, Locale locale) {
        return menuOperationService.listMenuOperationsBySource(param, locale);
    }

    @PostMapping("/addMenuOperation")
    @PreAuthorize("hasAnyAuthority('admin','menuOperation:add')")
    public Mono<ResultContext<Boolean>> addMenuOperation(Authentication authentication, @RequestBody MenuOperationDto param, Locale locale) {
        return Mono.defer(() -> menuOperationService.addMenuOperation(authentication.getName(), param))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/updateMenuOperation")
    @PreAuthorize("hasAnyAuthority('admin','menuOperation:update')")
    public Mono<ResultContext<Boolean>> updateMenuOperation(Authentication authentication, @RequestBody MenuOperationDto param, Locale locale) {
        return Mono.defer(() -> menuOperationService.updateMenuOperation(authentication.getName(), param))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/deactivateMenuOperation")
    @PreAuthorize("hasAnyAuthority('admin','menuOperation:update')")
    public Mono<ResultContext<Boolean>> deactivateMenuOperation(Authentication authentication, @RequestBody MenuOperationParam param, Locale locale) {
        return Mono.defer(() -> menuOperationService.deactivateMenuOperation(authentication.getName(), param))
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }
}
