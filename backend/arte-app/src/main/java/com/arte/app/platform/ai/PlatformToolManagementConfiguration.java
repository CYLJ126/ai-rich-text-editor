package com.arte.app.platform.ai;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Clock;

/**
 * TOOL 管理必须使用现有公共身份／空间和 app 物理库，缺失基础时启动失败，不注册允许式兜底。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 12:52 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte", name = {"ai.enabled", "ai-tool.enabled"}, havingValue = "true")
public class PlatformToolManagementConfiguration {
    @Bean
    PlatformToolManagementAccess toolManagementAccess(R2dbcToolUseAuthorization authorization, @Qualifier("aiClock") Clock clock,
                                                      Environment environment) {
        for (var module : java.util.List.of("identity", "persistence", "workspace")) {
            if (!environment.getProperty("arte.platform." + module + ".enabled", Boolean.class, false))
                throw new IllegalStateException("Tool management requires public " + module);
        }
        return new R2dbcToolManagementAccess(authorization, clock);
    }
}
