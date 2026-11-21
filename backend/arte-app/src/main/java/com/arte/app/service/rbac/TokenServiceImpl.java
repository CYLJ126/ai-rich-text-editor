package com.arte.app.service.rbac;

import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.jwt.JWT;
import cn.hutool.jwt.JWTUtil;
import com.arte.app.api.rbac.AbstractSecurityService;
import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.TokenService;
import com.arte.app.common.constant.RbacConstant;
import com.arte.app.pojo.rbac.JwtUserDto;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import org.springframework.http.HttpHeaders;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.Base64;
import java.util.UUID;

/**
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2025/2/4 15:47 ✾
 */
@Slf4j
@Service
public class TokenServiceImpl extends AbstractSecurityService implements TokenService {

    @Resource
    private ReactiveOnlineSessions onlineSessions;

    @Resource
    private OnlineService onlineService;

    private byte[] key;

    @Override
    public String createToken(Authentication authentication) {
        if (!authentication.isAuthenticated() || !(authentication.getPrincipal() instanceof JwtUserDto session)
                || session.userOnlineInfo().getId() == null || session.userOnlineInfo().getAccountCreatedAt() == null) {
            throw new IllegalArgumentException("Verified account session required");
        }
        return JWT.create()
                .setPayload(RbacConstant.ARTE_USER_NAME, authentication.getName())
                .setPayload("accountId", session.userOnlineInfo().getId().toString())
                .setPayload("accountCreatedAt", session.userOnlineInfo().getAccountCreatedAt().toString())
                // 同名重注册或重新登录不能复用旧 token／Redis key。
                .setPayload("jti", UUID.randomUUID().toString())
                .setKey(key)
                .sign();
    }

    @Override
    public boolean verifyToken(String token) {
        try {
            return JWTUtil.verify(token, key);
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    @Override
    public String getToken(HttpHeaders headers) {
        String header = headers.getFirst(webSecurityProperties.getHeader());
        String prefix = webSecurityProperties.getTokenStartWith();
        if (!CharSequenceUtil.startWith(header, prefix)) return CharSequenceUtil.EMPTY;
        String token = header.substring(prefix.length()).trim();
        return token.chars().anyMatch(Character::isWhitespace) ? CharSequenceUtil.EMPTY : token;
    }

    @Override
    public Mono<JwtUserDto> getUserDetailsByToken(String token) {
        return onlineService.getOnlineInfo(token).map(online -> new JwtUserDto(online.setPassword(null)));
    }

    @Override
    public Mono<Boolean> renewal(String token) {
        return onlineSessions.renew(token);
    }

    @Override
    @PostConstruct
    public void init() throws Exception {
        super.init();
        this.key = Base64.getDecoder().decode(webSecurityProperties.getBase64SecretKey());
    }

}
