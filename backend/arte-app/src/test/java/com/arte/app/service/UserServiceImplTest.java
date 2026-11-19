package com.arte.app.service;

import com.arte.app.api.base.TagService;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.mapper.rbac.UserMapper;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.service.rbac.UserServiceImpl;
import com.arte.core.cache.Cache;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class UserServiceImplTest {

    @Test
    @SuppressWarnings("unchecked")
    void addUser() {
        var users = mock(UserMapper.class);
        var cache = (Cache<String, UserDto>) mock(Cache.class);
        var security = new WebSecurityProperties();
        security.setDefaultPassword("rbac-test-default");
        var encoder = new BCryptPasswordEncoder(4);
        var userService = new UserServiceImpl();
        ReflectionTestUtils.setField(userService, "baseMapper", users);
        ReflectionTestUtils.setField(userService, "webSecurityProperties", security);
        ReflectionTestUtils.setField(userService, "bCryptPasswordEncoder", encoder);
        ReflectionTestUtils.setField(userService, "tagService", mock(TagService.class));
        ReflectionTestUtils.setField(userService, "rbacRelationService", mock(RbacRelationService.class));
        ReflectionTestUtils.setField(userService, "userCache", cache);
        doAnswer(call -> {
            UserContext.clear();
            return null;
        }).when(cache).put(anyString(), any(UserDto.class));

        var user = new UserDto();
        user.setId(1L);
        user.setUserName("rbac-fixture");
        user.setStatus(StatusEnum.DOING);
        user.setCreateBy("1");
        user.setUpdateBy("1");
        user.setCreateTime(LocalDateTime.now());
        user.setUpdateTime(LocalDateTime.now());
        user.setRowVersion(1);
        when(users.insert(user)).thenReturn(1);

        assertTrue(userService.addUser(user));
        assertTrue(encoder.matches(security.getDefaultPassword(), user.getPassword()));
        verify(users).insert(user);
        verify(cache, timeout(2000)).put(user.getUserName(), user);
    }
}
