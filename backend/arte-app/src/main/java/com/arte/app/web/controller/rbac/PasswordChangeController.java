package com.arte.app.web.controller.rbac;

import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.PasswordChangeUnavailable;
import com.arte.app.api.rbac.TokenService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.i18n.MessageUtils;
import com.arte.core.pojo.ResultContext;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * 验证当前会话和旧密码后提交账号改密。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 12:26 ✾
 */
@RestController
@RequestMapping("/auth")
public class PasswordChangeController {

    private final ReactiveAuthenticationManager authenticationManager;
    private final TokenService tokenService;
    private final UserService userService;

    public PasswordChangeController(ReactiveAuthenticationManager authenticationManager, TokenService tokenService, UserService userService) {
        this.authenticationManager = authenticationManager;
        this.tokenService = tokenService;
        this.userService = userService;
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
                .flatMap(password -> AuthorizationController.authenticateDecoded(authenticationManager, current.getName(), password))
                .onErrorMap(error -> error instanceof BadCredentialsException || error instanceof UsernameNotFoundException,
                        error -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, operationId)))
                .onErrorMap(PasswordChangeUnavailable::isAvailabilityFailure, error -> new PasswordChangeUnavailable(error, false))
                .flatMap(verified -> passwordInput(param.getNewPassword(), operationId)
                        .onErrorMap(PasswordChangeUnavailable::isAvailabilityFailure, error -> new PasswordChangeUnavailable(error, false))
                        .flatMap(password -> userService.changePassword(current, verified, password, operationId)))
                .thenReturn(ResultContext.success(true, ResultCodeEnum.SUCCESS, locale));
    }

    private Mono<String> passwordInput(String encrypted, String operationId) {
        return AuthorizationController.decrypt(tokenService, encrypted).filter(CharSequenceUtil::isNotBlank)
                .onErrorMap(AuthorizationController::isInvalidCiphertext,
                        error -> new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, operationId))
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, operationId)));
    }
}
