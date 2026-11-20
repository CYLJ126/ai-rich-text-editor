package com.arte.app.web.controller.rbac;

import reactor.core.publisher.Mono;

import com.arte.core.i18n.MessageUtils;

import cn.hutool.core.lang.Assert;
import com.arte.app.api.rbac.RoleService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.pojo.rbac.RoleDto;
import com.arte.app.pojo.rbac.param.RoleParam;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * <p>
 * 角色表 前端控制器
 * </p>
 *
 * @author zhangsc
 * @since 2026-03-06
 */
@Slf4j
@RestController
@RequestMapping("/rbac/role")
public class RoleController {

    @Resource
    private RoleService roleService;

    @Resource
    private UserService userService;

    @PostMapping("/addRole")
    @PreAuthorize("@pcs.check('role:add')")
    public ResultContext<Boolean> addRole(@RequestBody RoleDto param) {
        return ResultContext.wrap(param, roleService::addRole);
    }

    @PostMapping("/updateRole")
    @PreAuthorize("@pcs.check('role:update')")
    public ResultContext<Boolean> updateRole(@RequestBody RoleDto param) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.roleIdRequired"));
        return ResultContext.wrap(param, roleService::updateRole);
    }

    @PostMapping("/deactivateRole")
    @PreAuthorize("@pcs.check('role:delete')")
    public ResultContext<Boolean> deactivateRole(@RequestBody RoleParam param) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.roleIdRequired"));
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return ResultContext.wrap(param, roleService::deactivateRole);
    }

    @PostMapping("/getRole")
    @PreAuthorize("@pcs.check('role:list')")
    public Mono<ResultContext<RoleDto>> getRole(@RequestBody RoleParam param, Locale locale) {
        return roleService.getDisplayByCode(param).map(role -> ResultContext.success(role, ResultCodeEnum.SUCCESS, locale))
                .defaultIfEmpty(ResultContext.success(null, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/getRoleByCode")
    @PreAuthorize("@pcs.check('role:list')")
    public Mono<ResultContext<RoleDto>> getRoleByCode(@RequestBody RoleParam param) {
        return roleService.getDisplayByCode(param).map(ResultContext::success)
                .defaultIfEmpty(ResultContext.success());
    }

    @PostMapping("/listRole")
    @PreAuthorize("@pcs.check('role:list')")
    public Mono<PageView<RoleDto>> listRole(@RequestBody RoleParam param, Locale locale) {
        return roleService.selectRoles(param, locale);
    }

    @PostMapping("/assignRoleToUsers")
    @PreAuthorize("@pcs.check('role:update')")
    public ResultContext<Boolean> assignRoleToUsers(@RequestBody RoleParam param) {
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return ResultContext.wrap(param, userService::assignRoleToUsers);
    }

    @PostMapping("/assignMenusToRole")
    @PreAuthorize("@pcs.check('role:update')")
    public ResultContext<Boolean> assignMenusToRole(@RequestBody RoleParam param) {
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return ResultContext.wrap(param, roleService::assignMenusToRole);
    }

    @PostMapping("/assignOperationsToRole")
    @PreAuthorize("@pcs.check('role:update')")
    public ResultContext<Boolean> assignOperationsToRole(@RequestBody RoleParam param) {
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return ResultContext.wrap(param, roleService::assignOperationsToRole);
    }

    @PostMapping("/listRolesByUser")
    @PreAuthorize("@pcs.check('role:list')")
    public Mono<PageView<RoleDto>> listRolesByUser(@RequestBody RoleParam param, Locale locale) {
        String userName = Optional.ofNullable(param.getUserNames())
                .filter(list -> !list.isEmpty())
                .map(List::getFirst)
                .orElse(null);
        Assert.notBlank(userName, MessageUtils.get("error.field.userNameRequired"));
        return roleService.listRolesByUser(userName, locale);
    }

}
