package com.arte.app.service;

import com.arte.app.api.base.TagService;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.mapper.rbac.UserMapper;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.service.rbac.UserServiceImpl;
import com.arte.app.service.rbac.RbacCaches;
import com.arte.core.cache.CacheManager;
import com.arte.core.enums.StatusEnum;
import com.arte.core.spi.platform.JdbcOutboxStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class UserServiceImplTest {

    @Test
    void addUser() {
        var users = mock(UserMapper.class);
        var security = new WebSecurityProperties();
        security.setDefaultPassword("rbac-test-default");
        var encoder = new BCryptPasswordEncoder(4);
        var userService = new UserServiceImpl();
        ReflectionTestUtils.setField(userService, "baseMapper", users);
        ReflectionTestUtils.setField(userService, "webSecurityProperties", security);
        ReflectionTestUtils.setField(userService, "bCryptPasswordEncoder", encoder);
        ReflectionTestUtils.setField(userService, "tagService", mock(TagService.class));
        var relations = mock(RbacRelationService.class);
        ReflectionTestUtils.setField(userService, "rbacRelationService", relations);
        var beanFactory = new StaticListableBeanFactory();
        var store = beanFactory.getBeanProvider(JdbcOutboxStore.class);
        ReflectionTestUtils.setField(userService, "caches", new RbacCaches(mock(CacheManager.class), store,
                beanFactory.getBeanProvider(JdbcTransactionRunner.class), false, false));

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
        verify(relations, timeout(2000)).bind(user.getUserName(),
                java.util.List.of("tag:list", "menu:list", "website:list", "website:refresh"),
                com.arte.app.common.enums.RbacRelationEnum.USER_TO_OPERATION);
    }
}
