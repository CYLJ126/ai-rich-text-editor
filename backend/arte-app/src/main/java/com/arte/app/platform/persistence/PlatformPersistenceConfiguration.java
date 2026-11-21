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
 * Storage infrastructure only. Default services and HTTP are assembled in subsequent batches.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform.persistence", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(PlatformPersistenceProperties.class)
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
            RedissonClient r, PlatformJson j, PlatformPersistenceProperties p) {
        return new RedisWorkspaceCursorStore(r.reactive(), j, p.cursorTtl(), p.redisPrefix() + "cursor:v3:");
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(
            prefix = "arte.platform.persistence",
            name = "outbox-enabled",
            havingValue = "true")
    RedisOutboxPublisher platformOutboxPublisher(
            RedissonClient r,
            OutboxDeliveryService o,
            PlatformJson j,
            PlatformPersistenceProperties p,
            CacheManager caches) {
        return new RedisOutboxPublisher(r, o, j, p, caches);
    }
}
