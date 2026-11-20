package com.arte.app.api.rbac;


import com.baomidou.mybatisplus.extension.service.IService;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.pojo.rbac.param.UserParam;
import com.arte.core.pojo.PageView;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.Locale;

/**
 * @author zhangsc
 * @since 2025/1/15 13:40
 */
public interface UserService extends IService<UserDto> {

    Mono<Boolean> addUser(String actor, UserDto user);

    Mono<Boolean> updateUser(String actor, UserDto user);

    UserDto getUser(UserParam user);

    Mono<UserDto> getDisplayByName(String userName);

    UserDto getByName(String name);

    Mono<PageView<UserDto>> selectUsers(UserParam userParam, boolean includeAssignment, Locale locale);

    Collection<String> getMenus(UserParam userParam);

    Collection<String> getAuthorities(UserParam user);

    Collection<String> getRoles(UserParam user);

    Collection<String> getDepartments(UserParam user);

    Collection<String> getGroups(UserParam user);

    /**
     * 更改密码
     *
     * @param verified 通过旧密码验证的账户
     * @param newPassword 新密码
     * @return 更新成功与否
     */
    Mono<Boolean> changePassword(Authentication verified, String newPassword);
}
