package com.arte.app.web.controller.rbac;

import com.arte.app.api.rbac.MenuOperationService;
import com.arte.app.pojo.rbac.MenuOperationDto;
import com.arte.app.pojo.rbac.param.MenuOperationParam;
import com.arte.app.pojo.rbac.param.RbacRelationParam;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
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
    @PreAuthorize("@pcs.check('menuOperation:list')")
    public Mono<PageView<MenuOperationDto>> listMenuOperations(@RequestBody MenuOperationParam param, Locale locale) {
        return Mono.defer(() -> menuOperationService.selectMenuOperations(param, locale))
                .onErrorResume(failure -> Mono.just(PageView.exception(failure, locale)));
    }

    @PostMapping("/listMenuOperationsBySource")
    @PreAuthorize("@pcs.check('menuOperation:list')")
    public Mono<PageView<MenuOperationDto>> listMenuOperationsBySource(@RequestBody RbacRelationParam param, Locale locale) {
        return menuOperationService.listMenuOperationsBySource(param, locale);
    }

    @PostMapping("/addMenuOperation")
    @PreAuthorize("@pcs.check('menuOperation:add')")
    public ResultContext<Boolean> addMenuOperation(@RequestBody MenuOperationDto param) {
        return ResultContext.wrap(param, menuOperationService::addMenuOperation);
    }

    @PostMapping("/updateMenuOperation")
    @PreAuthorize("@pcs.check('menuOperation:update')")
    public ResultContext<Boolean> updateMenuOperation(@RequestBody MenuOperationDto param) {
        return ResultContext.wrap(param, menuOperationService::updateMenuOperation);
    }

    @PostMapping("/deactivateMenuOperation")
    @PreAuthorize("@pcs.check('menuOperation:update')")
    public ResultContext<Boolean> deactivateMenuOperation(@RequestBody MenuOperationParam param) {
        return ResultContext.wrap(param, menuOperationService::deactivateMenuOperation);
    }
}
