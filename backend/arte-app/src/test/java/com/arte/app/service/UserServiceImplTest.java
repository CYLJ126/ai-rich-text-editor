package com.arte.app.service;

import com.arte.app.api.base.TagService;
import com.arte.app.api.rbac.RbacRelationService;
import com.arte.app.common.enums.RbacRelationEnum;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.mapper.rbac.UserMapper;
import com.arte.app.pojo.rbac.UserDto;
import com.arte.app.service.rbac.UserServiceImpl;
import com.arte.app.service.rbac.RbacCaches;
import com.arte.core.enums.StatusEnum;
import com.arte.core.spi.platform.JdbcOutboxStore;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UserServiceImplTest {

    @Test
    void addUser() throws Exception {
        var inserted = new AtomicReference<UserDto>();
        var users = (UserMapper) Proxy.newProxyInstance(UserMapper.class.getClassLoader(),
                new Class<?>[] {UserMapper.class}, (proxy, method, args) -> {
                    if (!"insert".equals(method.getName()) || args.length != 1
                            || !(args[0] instanceof UserDto user) || !inserted.compareAndSet(null, user)) {
                        throw new AssertionError("Unexpected mapper call: " + method.getName());
                    }
                    return 1;
                });
        var security = new WebSecurityProperties();
        security.setDefaultPassword("rbac-test-default");
        var encoder = new BCryptPasswordEncoder(4);
        var userService = new UserServiceImpl();
        ReflectionTestUtils.setField(userService, "baseMapper", users);
        ReflectionTestUtils.setField(userService, "webSecurityProperties", security);
        ReflectionTestUtils.setField(userService, "bCryptPasswordEncoder", encoder);
        var tags = (TagService) Proxy.newProxyInstance(TagService.class.getClassLoader(),
                new Class<?>[] {TagService.class}, (proxy, method, args) -> {
                    if ("saveBatch".equals(method.getName())) return true;
                    throw new AssertionError("Unexpected tag service call: " + method.getName());
                });
        ReflectionTestUtils.setField(userService, "tagService", tags);
        var granted = new CompletableFuture<List<?>>();
        var relations = (RbacRelationService) Proxy.newProxyInstance(RbacRelationService.class.getClassLoader(),
                new Class<?>[] {RbacRelationService.class}, (proxy, method, args) -> {
                    if (!"bind".equals(method.getName())) {
                        throw new AssertionError("Unexpected relation service call: " + method.getName());
                    }
                    if (args[2] == RbacRelationEnum.USER_TO_OPERATION) {
                        granted.complete(List.of(args[0], args[1]));
                    }
                    return true;
                });
        ReflectionTestUtils.setField(userService, "rbacRelationService", relations);
        var beanFactory = new StaticListableBeanFactory();
        var store = beanFactory.getBeanProvider(JdbcOutboxStore.class);
        ReflectionTestUtils.setField(userService, "caches", new RbacCaches(null, store,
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
        assertTrue(userService.addUser(user));
        assertTrue(encoder.matches(security.getDefaultPassword(), user.getPassword()));
        assertSame(user, inserted.get());
        assertEquals(List.of(user.getUserName(), List.of("tag:list", "menu:list", "website:list", "website:refresh")),
                granted.get(2, TimeUnit.SECONDS));
    }
}
