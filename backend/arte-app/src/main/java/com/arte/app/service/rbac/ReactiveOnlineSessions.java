package com.arte.app.service.rbac;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.jwt.JWT;
import cn.hutool.jwt.JWTUtil;
import com.arte.app.config.bean.LoginProperties;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.serialize.SerializerFactory;
import org.redisson.api.RScript;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

/**
 * 响应式读写 Redis 在线会话，账号状态和安全代次以 MySQL 为准。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 13:28 ✾
 */
@Component
public final class ReactiveOnlineSessions {

    private static final JsonMapper JSON = SerializerFactory.buildJsonMapperWithoutTypeProperty();

    // Fixed-width decimal epochs are compared as strings to retain the full BIGINT precision.
    // Redis stores [19 decimal digits][64 hex digest characters][session JSON] in one expiring key.
    private static final int EPOCH_WIDTH = 19;
    private static final int HEADER_WIDTH = EPOCH_WIDTH + 64;
    private static final String INSTALL = """
            local current = redis.call('GET', KEYS[1])
            if current and string.sub(current, 1, 19) > string.sub(ARGV[1], 1, 19) then return 0 end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            return 1
            """;
    private static final String MODIFY = """
            local current = redis.call('GET', KEYS[1])
            if not current or string.sub(current, 20, 83) ~= ARGV[1] then return 0 end
            if ARGV[2] == '' then return redis.call('DEL', KEYS[1]) end
            return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            """;
    private static final String PROBE = """
            redis.call('GET', KEYS[1])
            redis.call('SET', KEYS[1], 'ready', 'PX', 5000)
            return redis.call('DEL', KEYS[1])
            """;

    private final RedissonReactiveClient redis;
    private final WebSecurityProperties properties;
    private final LoginProperties login;

    public ReactiveOnlineSessions(RedissonReactiveClient redis, WebSecurityProperties properties, LoginProperties login) {
        this.redis = redis;
        this.properties = properties;
        this.login = login;
    }

    public Mono<Void> save(String token, UserOnlineInfo session) {
        return Mono.defer(() -> {
            Reference reference = reference(token);
            if (reference == null || session.getId() == null || session.getAccountCreatedAt() == null
                    || session.getUserName() == null || session.getUserName().isBlank()
                    || session.getSecurityEpoch() == null || session.getSecurityEpoch() < 0
                    || !reference.matchesAccount(session)) {
                return Mono.error(new IllegalArgumentException("Verified account session required"));
            }
            UserOnlineInfo stored = BeanUtil.copyProperties(session, UserOnlineInfo.class, "password", "token", "key");
            String epoch = String.format(Locale.ROOT, "%019d", stored.getSecurityEpoch());
            String value = epoch + reference.digest() + JSON.writeValueAsString(stored);
            return execute(INSTALL, reference, value, ttl())
                    .flatMap(installed -> installed ? Mono.empty() : Mono.error(new SessionSuperseded()));
        });
    }

    public static final class SessionSuperseded extends IllegalStateException {
        private SessionSuperseded() {
            super("Session was superseded");
        }
    }

    public Mono<UserOnlineInfo> find(String token) {
        return Mono.defer(() -> {
            Reference reference = reference(token);
            if (reference == null) {
                return Mono.empty();
            }
            return redis.<String>getBucket(reference.key(), StringCodec.INSTANCE).get()
                    .flatMap(value -> decode(reference, value));
        });
    }

    public Mono<Boolean> renew(String token) {
        return modify(token, true);
    }

    public Mono<Boolean> revoke(String token) {
        return modify(token, false);
    }

    public Mono<Boolean> ready() {
        return redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, PROBE,
                RScript.ReturnType.BOOLEAN, List.of(properties.getOnlineKey() + "v2:readiness"));
    }

    private Mono<Boolean> modify(String token, boolean renew) {
        return Mono.defer(() -> {
            Reference reference = reference(token);
            return reference == null ? Mono.just(false)
                    : execute(MODIFY, reference, reference.digest(), renew ? ttl() : "");
        });
    }

    private Mono<Boolean> execute(String script, Reference reference, String value, String option) {
        return redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, script,
                RScript.ReturnType.BOOLEAN, List.of(reference.key()), value, option);
    }

    private Mono<UserOnlineInfo> decode(Reference reference, String value) {
        if (value.length() <= HEADER_WIDTH || !value.regionMatches(EPOCH_WIDTH, reference.digest(), 0, 64)) {
            return Mono.empty();
        }
        try {
            long epoch = Long.parseLong(value.substring(0, EPOCH_WIDTH));
            UserOnlineInfo session = JSON.readValue(value.substring(HEADER_WIDTH), UserOnlineInfo.class);
            if (session != null && session.getSecurityEpoch() != null && session.getSecurityEpoch() == epoch
                    && epoch >= 0 && reference.matchesAccount(session)) {
                return Mono.just(session);
            }
        } catch (JacksonException | NumberFormatException invalid) {
            // Treat unreadable session evidence as absent without logging the stored payload.
        }
        return Mono.empty();
    }

    private String ttl() {
        return Long.toString(Math.max(1L, properties.getSessionTtl().toMillis()));
    }

    private Reference reference(String token) {
        if (token == null || token.isBlank() || token.chars().anyMatch(Character::isWhitespace)) {
            return null;
        }
        String digest = DigestUtil.sha256Hex(token);
        String prefix = properties.getOnlineKey() + "v2:";
        if (!login.isSingleLogin()) {
            return new Reference(prefix + "token:" + digest, digest, null, null);
        }
        try {
            // HTTP callers verify the JWT before looking up the account slot; its digest still has to match the record.
            JWT jwt = JWTUtil.parseToken(token);
            long id = Long.parseLong((String) jwt.getPayload("accountId"));
            LocalDateTime createdAt = LocalDateTime.parse((String) jwt.getPayload("accountCreatedAt"));
            return id > 0 ? new Reference(prefix + "account:" + id + ":" + createdAt, digest, id, createdAt) : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private record Reference(String key, String digest, Long id, LocalDateTime createdAt) {
        boolean matchesAccount(UserOnlineInfo session) {
            return id == null || (id.equals(session.getId()) && createdAt.equals(session.getAccountCreatedAt()));
        }
    }
}
