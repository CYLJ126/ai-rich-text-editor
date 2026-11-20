package com.arte.app.platform.identity;

import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.service.rbac.OnlineServiceImpl;
import com.arte.app.service.rbac.TokenServiceImpl;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RbacSessionIdentityTest {
    private static <T> T subclassMock(Class<T> type) {
        return mock(type, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    }

    private OnlineServiceImpl online;
    private UserService users;
    private UserOnlineInfo session;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        online = new OnlineServiceImpl();
        users = subclassMock(UserService.class);
        var redis = subclassMock(RedissonClient.class);
        RBucket<Object> bucket = subclassMock(RBucket.class);
        session = new UserOnlineInfo().setId(1L).setUserName("alice").setStatus(StatusEnum.DOING);
        session.setAccountCreatedAt(LocalDateTime.of(2026, 10, 10, 10, 0));
        when(redis.getBucket("online:token")).thenReturn(bucket);
        when(bucket.get()).thenAnswer(ignored -> session);
        var properties = new WebSecurityProperties();
        properties.setOnlineKey("online:");
        ReflectionTestUtils.setField(online, "userService", users);
        ReflectionTestUtils.setField(online, "redissonClient", redis);
        ReflectionTestUtils.setField(online, "webSecurityProperties", properties);
    }

    @Test
    void servletOnlineLookupReturnsOnlyTheVerifiedSession() {
        when(users.refreshSessionPermissions(session)).thenReturn(Mono.just(session));
        assertSame(session, online.getOnlineInfo("token"));
        when(users.refreshSessionPermissions(session)).thenReturn(Mono.empty());
        assertNull(online.getOnlineInfo("token"));
    }

    @Test
    void tokenUserDetailsUseTheSameVerifiedOnlineIdentity() {
        var tokens = new TokenServiceImpl();
        var service = subclassMock(OnlineService.class);
        ReflectionTestUtils.setField(tokens, "onlineService", service);
        when(service.getOnlineInfo("token")).thenReturn(session);
        assertSame(session, ((JwtUserDto) tokens.getUserDetailsByToken("token")).userOnlineInfo());
        when(service.getOnlineInfo("token")).thenReturn(null);
        assertNull(tokens.getUserDetailsByToken("token"));
    }

    @Test
    void separateLoginsNeverRecreateOldTokenAndMalformedJwtIsRejected() {
        var tokens = new TokenServiceImpl();
        ReflectionTestUtils.setField(tokens, "key", new byte[32]);
        var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(new JwtUserDto(session), null, List.of());
        String first = tokens.createToken(authentication);
        String second = tokens.createToken(authentication);
        assertNotEquals(first, second);
        assertTrue(tokens.verifyToken(first));
        assertFalse(tokens.verifyToken("invalid.jwt"));
        String oldNumericToken = cn.hutool.jwt.JWT.create().setPayload("accountId", 1)
                .setKey(new byte[32]).sign();
        assertTrue(tokens.verifyToken(oldNumericToken));
    }

    @Test
    void longAccountIdSurvivesSessionAuthorizationAndTokenCreation() {
        long id = Long.MAX_VALUE;
        session.setId(id);
        when(users.refreshSessionPermissions(session)).thenReturn(Mono.just(session));
        assertEquals(id, online.getOnlineInfo("token").getId());
        var tokens = new TokenServiceImpl();
        ReflectionTestUtils.setField(tokens, "key", new byte[32]);
        var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                new JwtUserDto(session), null, List.of());
        String token = tokens.createToken(authentication);
        assertTrue(tokens.verifyToken(token));
        assertEquals(Long.toString(id), cn.hutool.jwt.JWTUtil.parseToken(token).getPayload("accountId"));
    }
}
