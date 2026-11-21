package com.arte.app.api.rbac;

import com.arte.core.pojo.UserOnlineInfo;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

/**
 * 用户在线管理
 *
 * @author zhangsc
 * @since 2025/2/5 17:35
 */
public interface OnlineService extends SecurityService {

    /**
     * 登录时缓存在线信息
     *
     * @param authentication 认证信息
     * @param token          当前活跃 token
     * @param userAgent      客户端标识
     */
    Mono<Void> saveOnlineInfo(Authentication authentication, String token, String userAgent);

    /**
     * 登录时保证单点登录，踢掉其他在线登录
     *
     * @param authentication 认证信息
     * @param currentToken   当前活跃 token，这个不踢
     */
    Mono<Void> ensureSingleOnline(Authentication authentication, String currentToken);

    /**
     * 根据会话令牌读取在线信息，并从当前账号复核角色、菜单和操作权限。
     *
     * @param token Token
     * @return 在线信息
     */
    Mono<UserOnlineInfo> getOnlineInfo(String token);
}
