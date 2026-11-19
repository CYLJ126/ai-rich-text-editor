package com.arte.core.cache;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Duration;

/**
 * 缓存配置
 *
 * @author zhangsc
 * @since 2026/3/5 10:31
 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class CacheConfig {

    private String keyPrefix;

    @Builder.Default
    private Duration defaultTtl = Duration.ofSeconds(60);

    @Builder.Default
    private Duration negativeTtl = Duration.ofSeconds(5);

    @Builder.Default
    private Duration loadDeadline = Duration.ofSeconds(5);

    private boolean cacheMissing;

}
