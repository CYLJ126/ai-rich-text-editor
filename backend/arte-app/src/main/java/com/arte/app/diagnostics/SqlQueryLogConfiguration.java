package com.arte.app.diagnostics;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.r2dbc.autoconfigure.ProxyConnectionFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Set;

/**
 * 绑定 SQL 日志配置，并在开关开启时向 R2DBC Proxy 注册查询监听器。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/08 21:28 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("arte.observability.sql-log.enabled")
@EnableConfigurationProperties(SqlQueryLogConfiguration.Settings.class)
public class SqlQueryLogConfiguration {

    @Bean
    ProxyConnectionFactoryCustomizer sqlQueryLogCustomizer(Settings settings) {
        var listener = new SqlQueryLog(settings);
        return builder -> builder.listener(listener);
    }

    @ConfigurationProperties("arte.observability.sql-log")
    record Settings(@DefaultValue("0ms") Duration slowThreshold,
                    @DefaultValue("") String traceId,
                    boolean logBindValues,
                    @DefaultValue("") String bindValueSql,
                    Set<Integer> bindValueIndexes) {
        Settings {
            if (slowThreshold.isNegative()) {
                throw new IllegalArgumentException("SQL log slow-threshold must be non-negative");
            }
            bindValueIndexes = bindValueIndexes == null ? Set.of() : Set.copyOf(bindValueIndexes);
        }
    }
}
