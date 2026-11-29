package com.arte.app.platform.persistence;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 平台 Redis 键前缀配置，供目录游标、Outbox 发布锁和事件流共用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
@ConfigurationProperties(prefix = "arte.platform.redis", ignoreUnknownFields = false)
public record PlatformRedisProperties(@DefaultValue("arte:platform:") String keyPrefix) {
    public PlatformRedisProperties {
        if (keyPrefix.isBlank()) {
            throw new IllegalArgumentException("Platform Redis key prefix must not be blank");
        }
    }
}
