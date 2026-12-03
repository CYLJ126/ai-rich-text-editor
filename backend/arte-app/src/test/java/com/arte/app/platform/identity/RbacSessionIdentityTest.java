package com.arte.app.platform.identity;

import com.arte.app.api.rbac.OnlineService;
import com.arte.app.api.rbac.UserService;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.app.config.bean.LoginProperties;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.service.rbac.OnlineServiceImpl;
import com.arte.app.service.rbac.ReactiveOnlineSessions;
import com.arte.app.service.rbac.TokenServiceImpl;
import com.arte.app.web.controller.rbac.AuthorizationController;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.StatusEnum;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.serialize.SerializerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucketReactive;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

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
        var redis = subclassMock(RedissonReactiveClient.class);
        RBucketReactive<String> bucket = subclassMock(RBucketReactive.class);
        session = new UserOnlineInfo().setId(1L).setUserName("alice").setStatus(StatusEnum.DOING).setSecurityEpoch(0L);
        session.setAccountCreatedAt(LocalDateTime.of(2026, 10, 10, 10, 0));
        String digest = cn.hutool.crypto.digest.DigestUtil.sha256Hex("token");
        when(redis.<String>getBucket("online:v2:token:" + digest, StringCodec.INSTANCE)).thenReturn(bucket);
        var json = SerializerFactory.buildJsonMapperWithoutTypeProperty();
        when(bucket.get()).thenAnswer(ignored -> Mono.just("0".repeat(19) + digest + json.writeValueAsString(session)));
        var properties = new WebSecurityProperties();
        properties.setOnlineKey("online:");
        ReflectionTestUtils.setField(online, "userService", users);
        ReflectionTestUtils.setField(online, "onlineSessions", new ReactiveOnlineSessions(redis, properties, new LoginProperties()));
    }

    @Test
    void onlineLookupReturnsOnlyTheVerifiedSession() {
        when(users.refreshSessionPermissions(session)).thenReturn(Mono.just(session));
        assertSame(session, online.getOnlineInfo("token").block());
        when(users.refreshSessionPermissions(session)).thenReturn(Mono.empty());
        assertNull(online.getOnlineInfo("token").block());
    }

    @Test
    void onlineEndpointReturnsTheVerifiedSessionWithoutAnotherLookup() {
        var controller = new AuthorizationController();
        var authenticated = UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(session), null, List.of());
        var result = controller.getOnlineInfo(authenticated, Locale.ROOT).block();
        assertNotNull(result);
        assertTrue(result.getSuccess());
        assertEquals(session.getId(), result.getData().getId());
        assertEquals(session.getUserName(), result.getData().getUserName());
        assertNull(result.getData().getSecurityEpoch());
        assertEquals("", result.getData().getPassword());
        assertEquals(ResultCodeEnum.FAIL_AUTH.getCode(), controller.getOnlineInfo(null, Locale.ROOT).block().getCode());
        verifyNoInteractions(users);
    }

    @Test
    void tokenUserDetailsUseTheSameVerifiedOnlineIdentity() {
        var tokens = new TokenServiceImpl();
        var service = subclassMock(OnlineService.class);
        ReflectionTestUtils.setField(tokens, "onlineService", service);
        when(service.getOnlineInfo("token")).thenReturn(Mono.just(session));
        assertSame(session, tokens.getUserDetailsByToken("token").block().userOnlineInfo());
        when(service.getOnlineInfo("token")).thenReturn(Mono.empty());
        assertNull(tokens.getUserDetailsByToken("token").block());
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
        assertEquals(id, online.getOnlineInfo("token").block().getId());
        var tokens = new TokenServiceImpl();
        ReflectionTestUtils.setField(tokens, "key", new byte[32]);
        var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                new JwtUserDto(session), null, List.of());
        String token = tokens.createToken(authentication);
        assertTrue(tokens.verifyToken(token));
        assertEquals(Long.toString(id), cn.hutool.jwt.JWTUtil.parseToken(token).getPayload("accountId"));
    }
}
