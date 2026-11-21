package com.arte.app.service.rbac;

import cn.hutool.http.useragent.UserAgent;
import cn.hutool.http.useragent.UserAgentUtil;
import com.arte.app.api.rbac.AbstractSecurityService;
import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.utils.IpUtil;
import jakarta.annotation.Resource;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Date;

/**
 * 用户在线信息服务
 *
 * @author zhangsc
 * @since 2025/2/5 17:36
 */
@Service
public class OnlineServiceImpl extends AbstractSecurityService implements OnlineService {

    @Resource
    private UserService userService;

    @Resource
    private ReactiveOnlineSessions onlineSessions;

    @Override
    public Mono<Void> saveOnlineInfo(Authentication authentication, String token, String userAgent) {
        var session = ((JwtUserDto) authentication.getPrincipal()).userOnlineInfo();
        return Mono.fromCallable(() -> {
                    UserAgent agent = UserAgentUtil.parse(userAgent);
                    return session.setIp(IpUtil.getHostIp())
                            .setBrowser(agent == null ? "" : agent.getBrowser().getName()).setLoginTime(new Date());
                }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(online -> onlineSessions.save(token, online));
    }

    @Override
    public Mono<Void> ensureSingleOnline(Authentication authentication, String token) {
        var session = ((JwtUserDto) authentication.getPrincipal()).userOnlineInfo();
        return onlineSessions.revokeOtherSessions(token, session.getId(), session.getAccountCreatedAt());
    }

    @Override
    public Mono<UserOnlineInfo> getOnlineInfo(String token) {
        return onlineSessions.find(token).flatMap(userService::refreshSessionPermissions);
    }
}
