package com.arte.app.platform.persistence;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 租户和工作空间目录的分页游标在 Redis 中的有效期配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:03 ✾
 */
@ConfigurationProperties(prefix = "arte.platform.directory-cursor", ignoreUnknownFields = false)
public record DirectoryCursorProperties(@DefaultValue("10m") Duration ttl) {
    public DirectoryCursorProperties {
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("Directory cursor TTL must be positive");
        }
    }
}
