package com.arte.app.platform.ai;

import com.arte.ai.spi.auth.ToolInvocationAccess;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.core.DatabaseClient;

import java.time.Clock;

/**
 * TOOL 新调用关闭后，仍提供已有记录的当前读取／控制资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 20:47 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte", name = {"ai.enabled", "ai-execution.enabled", "platform.identity.enabled",
        "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public class PlatformToolInvocationConfiguration {

    /**
     * 历史及停止资格不依赖执行端口；工具执行关闭后仍可对已有记录收尾。
     */
    @Bean
    ToolInvocationAccess toolInvocationAccess(DatabaseClient database, PublicTransactionRunner transactions,
                                              R2dbcRbacIdentityService identities, PlatformJson json,
                                              @Qualifier("aiClock") Clock clock) {
        return new PlatformToolInvocationAccess(transactions, identities,
                new R2dbcWorkspaceAccessStore(database, transactions, json, clock), new R2dbcCurrentOperations(database), clock);
    }
}
