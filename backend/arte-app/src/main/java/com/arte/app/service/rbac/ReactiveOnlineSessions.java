package com.arte.app.service.rbac;

import cn.hutool.core.bean.BeanUtil;
import com.arte.app.config.bean.WebSecurityProperties;
import com.arte.core.pojo.UserOnlineInfo;
import org.redisson.api.RBucketReactive;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.api.options.KeysScanOptions;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 既有在线会话键的响应式读写与撤销。返回的记录仅提供会话证据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:57 ✾
 */
@Component
public final class ReactiveOnlineSessions {

    private final RedissonReactiveClient redis;
    private final WebSecurityProperties properties;

    public ReactiveOnlineSessions(RedissonReactiveClient redis, WebSecurityProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    public Mono<Void> save(String token, UserOnlineInfo session) {
        return Mono.defer(() -> {
            if (session.getId() == null || session.getAccountCreatedAt() == null
                    || session.getUserName() == null || session.getUserName().isBlank()) {
                return Mono.error(new IllegalArgumentException("Verified account session required"));
            }
            UserOnlineInfo stored = BeanUtil.copyProperties(session, UserOnlineInfo.class, "password");
            return bucket(key(token)).set(stored, ttl());
        });
    }

    public Mono<UserOnlineInfo> find(String token) {
        return Mono.defer(() -> hasToken(token) ? bucket(key(token)).get() : Mono.empty());
    }

    public Mono<Boolean> renew(String token) {
        return Mono.defer(() -> hasToken(token) ? bucket(key(token)).expire(ttl()) : Mono.just(false));
    }

    public Mono<Boolean> revoke(String token) {
        return Mono.defer(() -> hasToken(token) ? bucket(key(token)).delete() : Mono.just(false));
    }

    public Mono<Void> revokeOtherSessions(String currentToken, long accountId, LocalDateTime accountCreatedAt) {
        Objects.requireNonNull(accountCreatedAt);
        return Mono.defer(() -> {
            String currentKey = key(currentToken);
            String prefix = properties.getOnlineKey();
            var scan = KeysScanOptions.defaults().pattern(prefix + "*").chunkSize(64);
            return redis.getKeys().getKeys(scan)
                    .filter(candidate -> candidate.startsWith(prefix) && !currentKey.equals(candidate))
                    .flatMap(candidate -> {
                        var sessionBucket = bucket(candidate);
                        return sessionBucket.get()
                                .filter(session -> Objects.equals(session.getId(), accountId)
                                        && accountCreatedAt.equals(session.getAccountCreatedAt()))
                                .flatMap(ignored -> sessionBucket.delete());
                    }, 8, 1)
                    .then();
        });
    }

    private Duration ttl() {
        return Duration.ofSeconds(properties.getTokenValidityInSeconds());
    }

    private String key(String token) {
        if (!hasToken(token)) throw new IllegalArgumentException("Non-empty session token required");
        return properties.getOnlineKey() + token;
    }

    private static boolean hasToken(String token) {
        return token != null && !token.isBlank() && token.chars().noneMatch(Character::isWhitespace);
    }

    private RBucketReactive<UserOnlineInfo> bucket(String key) {
        return redis.getBucket(key);
    }
}
