package com.arte.app.platform.persistence;

import com.arte.app.api.platform.OutboxDeliveryService;
import com.arte.core.cache.CacheManager;
import com.arte.core.spi.platform.PlatformIdGenerator;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.UUID;

/**
 * 公共平台的持久化基础设施与可选的 Outbox 投递器。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({DirectoryCursorProperties.class, PlatformRedisProperties.class, PlatformOutboxProperties.class})
public class PlatformPersistenceConfiguration {
    @Bean
    PlatformJson platformJson() {
        return new PlatformJson();
    }

    @Bean
    PlatformIdGenerator platformIdGenerator() {
        return () -> UUID.randomUUID().toString();
    }

    @Bean
    WorkspaceCursorStore workspaceCursorStore(
            RedissonClient redis, PlatformJson json, DirectoryCursorProperties cursor, PlatformRedisProperties keys) {
        return new RedisWorkspaceCursorStore(redis.reactive(), json, cursor.ttl(), keys.keyPrefix() + "cursor:v3:");
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "arte.platform.outbox", name = "enabled", havingValue = "true")
    RedisOutboxPublisher platformOutboxPublisher(
            RedissonClient redis,
            OutboxDeliveryService outbox,
            PlatformJson json,
            PlatformOutboxProperties settings,
            PlatformRedisProperties keys,
            CacheManager caches) {
        return new RedisOutboxPublisher(redis, outbox, json, settings, keys.keyPrefix(), caches);
    }
}
