package com.arte.app.api.rbac;


import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.UserOnlineInfo;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.Locale;

/**
 * @author zhangsc
 * @since 2025/1/15 13:40
 */
public interface UserService {

    Mono<Boolean> addUser(String actor, UserDto user);

    Mono<Boolean> updateUser(Authentication actor, UserDto user, String operationId);

    Mono<UserDto> getDisplayByName(String userName);

    Mono<Boolean> confirmLogin(Authentication verified);

    Mono<UserOnlineInfo> refreshSessionPermissions(UserOnlineInfo session);

    Mono<PageView<UserDto>> selectUsers(UserParam userParam, boolean includeAssignment, Locale locale);

    /**
     * 更改密码
     *
     * 验证两次认证的账号与代次，在同事务更新密码、代次和审计。
     */
    Mono<Void> changePassword(Authentication current, Authentication verified, String newPassword, String operationId);
}
