package com.arte.app.web.controller.rbac;

import com.arte.app.web.platform.PlatformHttpContext;
import org.springframework.web.server.ServerWebExchange;

import com.arte.core.i18n.MessageUtils;

import cn.hutool.core.lang.Assert;
import com.arte.app.api.rbac.UserService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.platform.identity.R2dbcRbacAccountService;
import com.arte.app.service.rbac.RbacGrantAdministration;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.pojo.rbac.param.UserParam;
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

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 用户相关 Controller
 *
 * @author zhangsc
 * @since 2025/1/2 11:38
 */
@Slf4j
@RestController
@RequestMapping("/rbac/user")
public class UserController {

    @Resource
    private UserService userService;

    @Resource
    private R2dbcRbacAccountService r2dbcAccounts;

    @Resource
    private RbacGrantAdministration grants;

    @PostMapping("/addUser")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> addUser(Authentication authentication, @RequestBody UserDto param, Locale locale,
            ServerWebExchange exchange) {
        return write(() -> grants.change(authentication, "rbac:grant", "rbac.account.created", PlatformHttpContext.traceId(exchange),
                Map.of("target", Objects.toString(param.getUserName(), "")), () -> userService.addUser(authentication.getName(), param)), locale);
    }

    @PostMapping("/updateUser")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> updateUser(Authentication authentication, @RequestBody UserDto param, Locale locale,
            ServerWebExchange exchange) {
        Assert.notNull(param.getId(), MessageUtils.get("error.field.userIdRequired"));
        return write(() -> grants.maintainIdentity(authentication,
                () -> userService.updateUser(authentication, param, PlatformHttpContext.traceId(exchange))), locale);
    }

    @PostMapping("/deactivateUser")
    @PreAuthorize("hasAnyAuthority('admin','user:delete')")
    public Mono<ResultContext<Boolean>> deactivateUser(@RequestBody UserParam param, Authentication authentication, ServerWebExchange exchange) {
        String targetName = param.getUserName();
        Assert.notBlank(targetName, MessageUtils.get("error.field.userNameRequired"));
        return r2dbcAccounts.deactivate(authentication, targetName, PlatformHttpContext.traceId(exchange)).map(ResultContext::success);
    }

    @PostMapping("/getUserByName")
    @PreAuthorize("hasAnyAuthority('admin','user:list')")
    public Mono<ResultContext<UserDto>> getUserByName(@RequestBody UserParam param) {
        Assert.notBlank(param.getUserName(), MessageUtils.get("error.field.userNameRequired"));
        return userService.getDisplayByName(param.getUserName()).map(ResultContext::success)
                .defaultIfEmpty(ResultContext.success());
    }

    @PostMapping("/listUser")
    @PreAuthorize("hasAnyAuthority('admin','user:list')")
    public Mono<PageView<UserDto>> listUser(@RequestBody UserParam param, Locale locale) {
        return userService.selectUsers(param, false, locale);
    }

    @PostMapping("/listUserByTarget")
    @PreAuthorize("hasAnyAuthority('admin','user:list')")
    public Mono<PageView<UserDto>> listUserByTarget(@RequestBody UserParam param, Locale locale) {
        Assert.notBlank(param.getTarget(), MessageUtils.get("error.field.bindTargetRequired"));
        Assert.notNull(param.getRelationType(), MessageUtils.get("error.field.relationTypeRequired"));
        return userService.selectUsers(param, true, locale);
    }

    @PostMapping("/assignRolesToUser")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> assignRolesToUser(Authentication authentication, @RequestBody UserParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notBlank(param.getUserName(), MessageUtils.get("error.field.userNameRequired"));
        return replaceBindings(authentication, param.getUserName(), param.getRoles(), RbacRelationEnum.USER_TO_ROLE, locale, exchange);
    }

    @PostMapping("/assignMenusToUser")
    @PreAuthorize("hasAnyAuthority('admin','user:update')")
    public Mono<ResultContext<Boolean>> assignMenusToUser(Authentication authentication, @RequestBody UserParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notBlank(param.getUserName(), MessageUtils.get("error.field.userNameRequired"));
        return replaceBindings(authentication, param.getUserName(), param.getMenus(), RbacRelationEnum.USER_TO_MENU, locale, exchange);
    }

    @PostMapping("/assignOperationsToUser")
    @PreAuthorize("hasAnyAuthority('admin','rbac:grant')")
    public Mono<ResultContext<Boolean>> assignOperationsToUser(Authentication authentication, @RequestBody UserParam param, Locale locale, ServerWebExchange exchange) {
        Assert.notBlank(param.getUserName(), MessageUtils.get("error.field.userNameRequired"));
        return replaceBindings(authentication, param.getUserName(), param.getMenuOperations(), RbacRelationEnum.USER_TO_OPERATION, locale, exchange);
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
