package com.arte.app.web.controller.rbac;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.PasswordChangeUnavailable;
import com.arte.app.api.rbac.TokenService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.pojo.rbac.UserPo;
import com.arte.app.service.rbac.ReactiveOnlineSessions;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.core.annotations.AnonymousAccess;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.UserOnlineInfo;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.util.encoders.DecoderException;
import org.springframework.http.HttpHeaders;
import org.redisson.client.RedisException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AccountStatusException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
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
    public Mono<ResponseEntity<ResultContext<String>>> login(@RequestBody UserPo param, @RequestHeader HttpHeaders headers,
            Locale locale, ServerWebExchange exchange) {
        var rejected = ResponseEntity.ok(ResultContext.<String>fail(ResultCodeEnum.FAIL_AUTH, locale));
        if (CharSequenceUtil.isBlank(param.getUserName()) || CharSequenceUtil.isBlank(param.getPassword())) {
            return Mono.just(rejected);
        }
        return decrypt(tokenService, param.getPassword())
                .onErrorResume(AuthorizationController::isInvalidCiphertext, invalid -> Mono.empty())
                .filter(CharSequenceUtil::isNotBlank)
                .flatMap(password -> authenticateDecoded(authenticationManager, param.getUserName(), password))
                .filterWhen(userService::confirmLogin)
                .flatMap(authentication -> {
                    String token = tokenService.createToken(authentication);
                    return onlineService.saveOnlineInfo(authentication, token, headers.getFirst(HttpHeaders.USER_AGENT))
                            .thenReturn(ResponseEntity.ok(ResultContext.success(token, ResultCodeEnum.SUCCESS, locale)));
                })
                .defaultIfEmpty(rejected)
                .onErrorReturn(AuthorizationController::isLoginRejection, rejected)
                .onErrorResume(error -> PasswordChangeUnavailable.isAvailabilityFailure(error) || error instanceof RedisException,
                        error -> {
                            String traceId = PlatformHttpContext.traceId(exchange);
                            log.warn("Login dependency unavailable, traceId={}, type={}", traceId, error.getClass().getSimpleName());
                            var code = PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
                            return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                                    .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Trace-Id", traceId)
                                    .body(ResultContext.<String>fail(ResultCodeEnum.FAIL, code.getDescription(), locale)
                                            .setCode("PLATFORM_" + code.name())));
                        });
    }

    private static boolean isLoginRejection(Throwable error) {
        return error instanceof BadCredentialsException || error instanceof UsernameNotFoundException
                || error instanceof AccountStatusException || error instanceof ReactiveOnlineSessions.SessionSuperseded;
    }

    static boolean isInvalidCiphertext(Throwable error) {
        return error instanceof IllegalArgumentException || error.getCause() instanceof IllegalArgumentException
                || error.getCause() instanceof InvalidCipherTextException || error.getCause() instanceof DecoderException;
    }

    static Mono<Authentication> authenticateDecoded(ReactiveAuthenticationManager manager, String username, String password) {
        return manager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(username, password))
                .filter(Authentication::isAuthenticated);
    }

    static Mono<String> decrypt(TokenService tokens, String password) {
        return Mono.fromCallable(() -> tokens.decrypt(password)).subscribeOn(Schedulers.boundedElastic());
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

    @PostMapping("/getPubKey")
    @AnonymousAccess
    public ResultContext<String> getPubKey() {
        return ResultContext.wrap(() -> onlineService.getPublicKey());
    }
}
