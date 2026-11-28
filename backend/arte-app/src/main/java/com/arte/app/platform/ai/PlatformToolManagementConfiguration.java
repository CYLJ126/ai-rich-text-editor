package com.arte.app.platform.ai;

import com.arte.ai.config.AiProperties;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformAiControlRows;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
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
    PlatformToolManagementAccess toolManagementAccess(ObjectProvider<RbacIdentityProvider> identities,
                                              @Qualifier("appDataSource") ObjectProvider<DataSource> source,
                                              ObjectProvider<RbacToolPermissionReader.Factory> permissionReaders,
                                              @Qualifier("platformTransactionRunner") ObjectProvider<JdbcTransactionRunner> transactions,
                                              ObjectProvider<WorkspaceWriteGuard> guard,
                                              @Qualifier("platformAuthorizationService") ObjectProvider<AuthorizationService> authorization,
                                              ObjectProvider<PlatformAiControlRows> configuration, ObjectProvider<PlatformJson> json, AiProperties properties,
                                              @Qualifier("aiPersistenceScheduler") ObjectProvider<Scheduler> scheduler, @Qualifier("aiClock") Clock clock,
                                              Environment environment, ObjectProvider<R2dbcToolUseAuthorization> reactive) {
        for (var module : java.util.List.of("identity", "persistence", "workspace"))
            if (!environment.getProperty("arte.platform." + module + ".enabled", Boolean.class, false))
                throw new IllegalStateException("Tool management requires public " + module);
        if (!"appDataSource".equals(properties.dataSourceBean()))
            throw new IllegalStateException("Tool management requires appDataSource");
        var current = reactive.getIfAvailable();
        return current != null ? new PlatformToolManagementAccess(current, clock)
                : new PlatformToolManagementAccess(identities.getObject(), permissionReaders.getObject().create(source.getObject()),
                        transactions.getObject(), guard.getObject(), authorization.getObject(), configuration.getObject(), json.getObject(),
                        scheduler.getObject(), clock);
    }
}
