package com.arte.app.web.controller.rbac;

import reactor.core.publisher.Mono;

import com.arte.core.i18n.MessageUtils;
import com.arte.app.web.platform.PlatformHttpContext;

import cn.hutool.core.lang.Assert;
import com.arte.app.api.rbac.RoleService;
import com.arte.app.service.rbac.RbacGrantAdministration;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.pojo.rbac.RoleDto;
import com.arte.app.pojo.rbac.param.RoleParam;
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
import java.util.Optional;
import java.util.function.Supplier;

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
    private RbacGrantAdministration grants;

    @PostMapping("/addRole")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> addRole(Authentication authentication, @RequestBody RoleDto param, Locale locale, ServerWebExchange exchange) {
        return write(() -> grants.change(authentication, "rbac:grant", "rbac.role.created", PlatformHttpContext.traceId(exchange),
                Map.of("target", Objects.toString(param.getRoleCode(), "")), () -> roleService.addRole(authentication.getName(), param)), locale);
    }

    @PostMapping("/updateRole")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> updateRole(Authentication authentication, @RequestBody RoleDto param, Locale locale, ServerWebExchange exchange) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.roleIdRequired"));
        return write(() -> grants.change(authentication, "rbac:grant", "rbac.role.updated", PlatformHttpContext.traceId(exchange),
                Map.of("target", Objects.toString(param.getId(), "")), () -> roleService.updateRole(authentication.getName(), param)), locale);
    }

    @PostMapping("/deactivateRole")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> deactivateRole(Authentication authentication, @RequestBody RoleParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.roleIdRequired"));
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return write(() -> grants.change(authentication, "rbac:grant", "rbac.role.deactivated", PlatformHttpContext.traceId(exchange),
                Map.of("target", Objects.toString(param.getRoleCode(), "")), () -> roleService.deactivateRole(authentication.getName(), param)), locale);
    }

    @PostMapping("/getRole")
    @PreAuthorize("hasAnyAuthority('admin','role:list')")
    public Mono<ResultContext<RoleDto>> getRole(@RequestBody RoleParam param, Locale locale) {
        return roleService.getDisplayByCode(param).map(role -> ResultContext.success(role, ResultCodeEnum.SUCCESS, locale))
                .defaultIfEmpty(ResultContext.success(null, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }

    @PostMapping("/getRoleByCode")
    @PreAuthorize("hasAnyAuthority('admin','role:list')")
    public Mono<ResultContext<RoleDto>> getRoleByCode(@RequestBody RoleParam param) {
        return roleService.getDisplayByCode(param).map(ResultContext::success)
                .defaultIfEmpty(ResultContext.success());
    }

    @PostMapping("/listRole")
    @PreAuthorize("hasAnyAuthority('admin','role:list')")
    public Mono<PageView<RoleDto>> listRole(@RequestBody RoleParam param, Locale locale) {
        return roleService.selectRoles(param, locale);
    }

    @PostMapping("/assignRoleToUsers")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> assignRoleToUsers(Authentication authentication, @RequestBody RoleParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return write(() -> grants.assignRole(authentication, param, PlatformHttpContext.traceId(exchange)), locale);
    }

    @PostMapping("/assignMenusToRole")
    @PreAuthorize("hasAnyAuthority('admin','role:update')")
    public Mono<ResultContext<Boolean>> assignMenusToRole(Authentication authentication, @RequestBody RoleParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return replaceBindings(authentication, param.getRoleCode(), param.getMenus(), RbacRelationEnum.ROLE_TO_MENU, locale, exchange);
    }

    @PostMapping("/assignOperationsToRole")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> assignOperationsToRole(Authentication authentication, @RequestBody RoleParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notBlank(param.getRoleCode(), MessageUtils.get("error.field.roleCodeRequired"));
        return replaceBindings(authentication, param.getRoleCode(), param.getMenuOperations(), RbacRelationEnum.ROLE_TO_OPERATION, locale, exchange);
    }

    @PostMapping("/listRolesByUser")
    @PreAuthorize("hasAnyAuthority('admin','role:list')")
    public Mono<PageView<RoleDto>> listRolesByUser(@RequestBody RoleParam param, Locale locale) {
        String userName = Optional.ofNullable(param.getUserNames())
                .filter(list -> !list.isEmpty())
                .map(List::getFirst)
                .orElse(null);
        Assert.notBlank(userName, MessageUtils.get("error.field.userNameRequired"));
        return roleService.listRolesByUser(userName, locale);
    }


    private Mono<ResultContext<Boolean>> replaceBindings(Authentication authentication, String source, List<String> targets,
                                                         RbacRelationEnum type, Locale locale, ServerWebExchange exchange) {
        return write(() -> grants.replace(authentication, source, targets, type, PlatformHttpContext.traceId(exchange)), locale);
    }

    private static Mono<ResultContext<Boolean>> write(Supplier<Mono<Boolean>> operation, Locale locale) {
        return Mono.defer(operation).map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(failure -> Mono.just(ResultContext.exception(failure, locale)));
    }
}
