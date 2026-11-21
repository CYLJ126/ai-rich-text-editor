package com.arte.app.web.controller.rbac;

import cn.hutool.core.lang.Assert;
import cn.hutool.core.text.CharSequenceUtil;
import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.TokenService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.config.bean.LoginProperties;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.pojo.rbac.UserPo;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.app.service.rbac.ReactiveOnlineSessions;
import com.arte.core.annotations.AnonymousAccess;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.i18n.MessageUtils;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.UserOnlineInfo;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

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
    protected WebSecurityProperties webSecurityProperties;

    @Resource
    private LoginProperties loginProperties;

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private ReactiveOnlineSessions onlineSessions;

    @Resource
    private AuthenticationManager authenticationManager;

    @Resource
    private TokenService tokenService;

    @Resource
    private OnlineService onlineService;

    @Resource
    private UserService userService;

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @AnonymousAccess
    public ResultContext<String> login(@RequestBody UserPo param, HttpServletRequest request) throws Exception {
        // 密码解密
        String password = tokenService.decrypt(param.getPassword());
        // TODO 查询、验证、清除验证码
        try {
            UsernamePasswordAuthenticationToken authenticationToken = new UsernamePasswordAuthenticationToken(param.getUserName(), password);
            Authentication authentication = authenticationManager.authenticate(authenticationToken);
            // 生成令牌
            String token = tokenService.createToken(authentication);
            // 保存在线信息
            onlineService.saveOnlineInfo(authentication, token, request);
            if (loginProperties.isSingleLogin()) {
                // 确保单点登录
                onlineService.ensureSingleOnline(authentication, token);
            }
            return ResultContext.success(token);
        } catch (Exception e) {
            log.error("认证失败", e);
            return ResultContext.fail(ResultCodeEnum.FAIL_AUTH);
        }
    }

    @PostMapping("/logout")
    @AnonymousAccess
    public Mono<ResultContext<Void>> logout(HttpServletRequest request) {
        return onlineSessions.revoke(tokenService.getToken(request))
                .map(deleted -> deleted ? ResultContext.success() : ResultContext.fail("error.auth.logout"));
    }

    @PostMapping("/onlineInfo")
    @AnonymousAccess
    public Mono<ResultContext<UserOnlineInfo>> getOnlineInfo(HttpServletRequest request) {
        var locale = LocaleContextHolder.getLocale();
        return onlineService.getOnlineInfo(tokenService.getToken(request))
                .map(info -> {
                    info.setPassword(CharSequenceUtil.EMPTY);
                    info.setAvatar("https://gw.alipayobjects.com/zos/antfincdn/XAosXuNZyF/BiazfanxmamNRoxxVxka.png");
                    return ResultContext.success(info, ResultCodeEnum.SUCCESS, locale);
                })
                .defaultIfEmpty(ResultContext.fail(ResultCodeEnum.FAIL_AUTH, locale));
    }

    @PostMapping("/changePassword")
    @AnonymousAccess
    public Mono<ResultContext<Boolean>> changePassword(HttpServletRequest request, @RequestBody UserParam param) {
        Assert.notBlank(param.getUserName(), MessageUtils.get("error.field.userNameRequired"));
        Assert.notBlank(param.getOldPassword(), MessageUtils.get("error.field.oldPasswordRequired"));
        Assert.notBlank(param.getNewPassword(), MessageUtils.get("error.field.newPasswordRequired"));
        Authentication verified;
        String newPassword;
        try {
            UsernamePasswordAuthenticationToken authenticationToken = new UsernamePasswordAuthenticationToken(param.getUserName(), tokenService.decrypt(param.getOldPassword()));
            verified = authenticationManager.authenticate(authenticationToken);
            if (!verified.isAuthenticated()) {
                return Mono.just(ResultContext.fail("error.auth.wrongOldPassword"));
            }
            // 让当前用户登录信息失效
            boolean delete = redissonClient.getBucket(webSecurityProperties.getOnlineKey() + tokenService.getToken(request)).delete();
            if (!delete) {
                return Mono.just(ResultContext.fail("error.auth.logout"));
            }
            newPassword = tokenService.decrypt(param.getNewPassword());
        } catch (Exception e) {
            log.error("验证旧密码异常", e);
            return Mono.just(ResultContext.fail("error.auth.verifyOldPassword"));
        }
        var locale = LocaleContextHolder.getLocale();
        return userService.changePassword(verified, newPassword)
                .map(result -> ResultContext.success(result, ResultCodeEnum.SUCCESS, locale))
                .onErrorResume(error -> {
                    log.error("更新密码失败", error);
                    return Mono.just(ResultContext.exception(error, locale));
                });
    }

    @PostMapping("/getPubKey")
    @AnonymousAccess
    public ResultContext<String> getPubKey() {
        return ResultContext.wrap(() -> onlineService.getPublicKey());
    }
}
