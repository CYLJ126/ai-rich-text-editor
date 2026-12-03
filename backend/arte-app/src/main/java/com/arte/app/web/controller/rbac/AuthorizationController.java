package com.arte.app.web.controller.rbac;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.TokenService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.config.bean.LoginProperties;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.pojo.rbac.UserPo;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.app.service.rbac.ReactiveOnlineSessions;
import com.arte.core.annotations.AnonymousAccess;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.i18n.MessageUtils;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.UserOnlineInfo;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Locale;

/**
 * 认证相关 Controller
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2025/2/4 15:35 ✾
 */
@Slf4j
@RestController
@RequestMapping("/auth")
public class AuthorizationController {

    @Resource
    private LoginProperties loginProperties;

    @Resource
    private ReactiveOnlineSessions onlineSessions;

    @Resource
    private ReactiveAuthenticationManager authenticationManager;

    @Resource
    private TokenService tokenService;

    @Resource
    private OnlineService onlineService;

    @Resource
    private UserService userService;

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @AnonymousAccess
    public Mono<ResultContext<String>> login(@RequestBody UserPo param, @RequestHeader HttpHeaders headers, Locale locale) {
        return authenticate(param.getUserName(), param.getPassword()).filterWhen(userService::confirmLogin).flatMap(authentication -> {
                    String token = tokenService.createToken(authentication);
                    Mono<Void> store = onlineService.saveOnlineInfo(authentication, token, headers.getFirst(HttpHeaders.USER_AGENT));
                    if (loginProperties.isSingleLogin()) {
                        store = store.then(Mono.defer(() -> onlineService.ensureSingleOnline(authentication, token)))
                                .onErrorResume(error -> onlineSessions.revoke(token).onErrorComplete().then(Mono.error(error)));
                    }
                    return store.thenReturn(ResultContext.success(token, ResultCodeEnum.SUCCESS, locale));
                }).defaultIfEmpty(ResultContext.fail(ResultCodeEnum.FAIL_AUTH, locale))
                .onErrorResume(error -> {
                    log.warn("Login failed, type={}", error.getClass().getSimpleName());
                    return Mono.just(ResultContext.fail(ResultCodeEnum.FAIL_AUTH, locale));
                });
    }

    @PostMapping("/logout")
    @AnonymousAccess
    public Mono<ResultContext<Void>> logout(@RequestHeader HttpHeaders headers, Locale locale) {
        return onlineSessions.revoke(tokenService.getToken(headers))
                .map(deleted -> deleted ? ResultContext.success(null, ResultCodeEnum.SUCCESS, locale)
                        : ResultContext.fail(ResultCodeEnum.FAIL, "error.auth.logout", locale));
    }

    @PostMapping("/onlineInfo")
    @AnonymousAccess
    public Mono<ResultContext<UserOnlineInfo>> getOnlineInfo(Authentication authentication, Locale locale) {
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof JwtUserDto user)) {
            return Mono.just(ResultContext.fail(ResultCodeEnum.FAIL_AUTH, locale));
        }
        UserOnlineInfo info = BeanUtil.copyProperties(user.userOnlineInfo(), UserOnlineInfo.class, "securityEpoch", "password");
        info.setPassword(CharSequenceUtil.EMPTY);
        info.setAvatar("https://gw.alipayobjects.com/zos/antfincdn/XAosXuNZyF/BiazfanxmamNRoxxVxka.png");
        return Mono.just(ResultContext.success(info, ResultCodeEnum.SUCCESS, locale));
    }

    @PostMapping("/changePassword")
    @AnonymousAccess
    public Mono<ResultContext<Boolean>> changePassword(@RequestHeader HttpHeaders headers, @RequestBody UserParam param, Locale locale) {
        Assert.notBlank(param.getUserName(), MessageUtils.get(locale, "error.field.userNameRequired"));
        Assert.notBlank(param.getOldPassword(), MessageUtils.get(locale, "error.field.oldPasswordRequired"));
        Assert.notBlank(param.getNewPassword(), MessageUtils.get(locale, "error.field.newPasswordRequired"));
        return authenticate(param.getUserName(), param.getOldPassword())
                .flatMap(verified -> onlineSessions.revoke(tokenService.getToken(headers)).flatMap(deleted -> {
                    if (!deleted) return Mono.just(ResultContext.<Boolean>fail(ResultCodeEnum.FAIL, "error.auth.logout", locale));
                    return decrypt(param.getNewPassword()).flatMap(password -> userService.changePassword(verified, password)
                            .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                            .onErrorResume(error -> {
                                log.warn("Password update failed, type={}", error.getClass().getSimpleName());
                                return Mono.just(ResultContext.exception(error, locale));
                            }));
                })).defaultIfEmpty(ResultContext.fail(ResultCodeEnum.FAIL, "error.auth.wrongOldPassword", locale))
                .onErrorResume(error -> {
                    log.warn("Previous password verification failed, type={}", error.getClass().getSimpleName());
                    return Mono.just(ResultContext.fail(ResultCodeEnum.FAIL, "error.auth.verifyOldPassword", locale));
                });
    }

    private Mono<Authentication> authenticate(String username, String password) {
        return decrypt(password).flatMap(plain -> authenticationManager
                .authenticate(UsernamePasswordAuthenticationToken.unauthenticated(username, plain)))
                .filter(Authentication::isAuthenticated);
    }

    private Mono<String> decrypt(String password) {
        return Mono.fromCallable(() -> tokenService.decrypt(password)).subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping("/getPubKey")
    @AnonymousAccess
    public ResultContext<String> getPubKey() {
        return ResultContext.wrap(() -> onlineService.getPublicKey());
    }
}
