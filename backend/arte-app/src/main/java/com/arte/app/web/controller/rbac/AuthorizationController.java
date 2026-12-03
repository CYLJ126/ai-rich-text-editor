package com.arte.app.web.controller.rbac;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.PasswordChangeUnavailable;
import com.arte.app.api.rbac.TokenService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.pojo.rbac.UserPo;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.app.service.rbac.ReactiveOnlineSessions;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.core.annotations.AnonymousAccess;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.i18n.MessageUtils;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.UserOnlineInfo;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.util.encoders.DecoderException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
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
                    return onlineService.saveOnlineInfo(authentication, token, headers.getFirst(HttpHeaders.USER_AGENT))
                            .thenReturn(ResultContext.success(token, ResultCodeEnum.SUCCESS, locale));
                }).defaultIfEmpty(ResultContext.fail(ResultCodeEnum.FAIL_AUTH, locale))
                .onErrorResume(error -> {
                    log.warn("Login failed, type={}", error.getClass().getSimpleName());
                    return Mono.just(ResultContext.fail(ResultCodeEnum.FAIL_AUTH, locale));
                });
    }

    @PostMapping("/logout")
    @AnonymousAccess
    public Mono<ResultContext<Void>> logout(@RequestHeader HttpHeaders headers, Locale locale) {
        String token = tokenService.getToken(headers);
        return Mono.defer(() -> tokenService.verifyToken(token) ? onlineSessions.revoke(token) : Mono.just(false))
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
    @PreAuthorize("isAuthenticated()")
    public Mono<ResultContext<Boolean>> changePassword(Authentication current, @RequestBody UserParam param, Locale locale,
            ServerWebExchange exchange) {
        Assert.notBlank(param.getUserName(), MessageUtils.get(locale, "error.field.userNameRequired"));
        Assert.notBlank(param.getOldPassword(), MessageUtils.get(locale, "error.field.oldPasswordRequired"));
        Assert.notBlank(param.getNewPassword(), MessageUtils.get(locale, "error.field.newPasswordRequired"));
        String operationId = PlatformHttpContext.traceId(exchange);
        if (current == null || !(current.getPrincipal() instanceof JwtUserDto session) || session.userOnlineInfo().getSecurityEpoch() == null) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.UNAUTHENTICATED, operationId));
        }
        if (!current.getName().equals(param.getUserName())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId));
        }
        return passwordInput(param.getOldPassword(), operationId)
                .flatMap(password -> authenticateDecoded(current.getName(), password))
                .onErrorMap(error -> error instanceof BadCredentialsException || error instanceof UsernameNotFoundException,
                        error -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId)))
                .onErrorMap(PasswordChangeUnavailable::isAvailabilityFailure, error -> new PasswordChangeUnavailable(error, false))
                .flatMap(verified -> passwordInput(param.getNewPassword(), operationId)
                        .onErrorMap(PasswordChangeUnavailable::isAvailabilityFailure, error -> new PasswordChangeUnavailable(error, false))
                        .flatMap(password -> userService.changePassword(current, verified, password, operationId)))
                .thenReturn(ResultContext.success(true, ResultCodeEnum.SUCCESS, locale));
    }

    private Mono<Authentication> authenticate(String username, String password) {
        return decrypt(password).flatMap(plain -> authenticateDecoded(username, plain));
    }

    private Mono<Authentication> authenticateDecoded(String username, String password) {
        return authenticationManager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(username, password))
                .filter(Authentication::isAuthenticated);
    }

    private Mono<String> passwordInput(String encrypted, String operationId) {
        return decrypt(encrypted).filter(CharSequenceUtil::isNotBlank)
                .onErrorMap(error -> error instanceof IllegalArgumentException || error.getCause() instanceof IllegalArgumentException
                                || error.getCause() instanceof InvalidCipherTextException || error.getCause() instanceof DecoderException,
                        error -> new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, operationId))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, operationId)));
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
