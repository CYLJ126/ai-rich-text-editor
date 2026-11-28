package com.arte.app.platform.ai;

import com.arte.ai.spi.auth.ToolInvocationAccess;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.platform.identity.RbacToolPermissionReader;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformAiControlRows;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.time.Clock;

/** 同步平台事务测试显式装配 JDBC 授权夹具。 */
@TestConfiguration(proxyBeanMethods = false)
public class ToolAuthorizationJdbcFixtures {

    @Bean
    PlatformToolManagementAccess toolManagementAccess(RbacIdentityProvider identities, @Qualifier("appDataSource") DataSource source,
                                                      RbacToolPermissionReader.Factory readers,
                                                      @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
                                                      WorkspaceWriteGuard guard, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                      PlatformAiControlRows configuration, PlatformJson json,
                                                      @Qualifier("aiPersistenceScheduler") Scheduler scheduler, @Qualifier("aiClock") Clock clock,
                                                      ObjectProvider<R2dbcToolUseAuthorization> reactive, Environment environment) {
        var current = reactive.getIfAvailable();
        if (current != null) return new PlatformToolManagementConfiguration().toolManagementAccess(current, clock, environment);
        return new JdbcToolManagementAccess(identities, readers.create(source), transactions, guard, authorization, configuration, json, scheduler, clock);
    }

    @Bean
    ToolInvocationAccess toolInvocationAccess(RbacIdentityProvider identities, @Qualifier("appDataSource") DataSource source,
                                              RbacToolPermissionReader.Factory readers,
                                              @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
                                              WorkspaceWriteGuard guard, @Qualifier("aiPersistenceScheduler") Scheduler scheduler,
                                              @Qualifier("aiClock") Clock clock, ObjectProvider<R2dbcRbacIdentityService> reactive,
                                              ObjectProvider<DatabaseClient> database, ObjectProvider<PublicTransactionRunner> reactiveTransactions,
                                              PlatformJson json) {
        var current = reactive.getIfAvailable();
        if (current != null) return new PlatformToolInvocationConfiguration()
                .toolInvocationAccess(database.getObject(), reactiveTransactions.getObject(), current, json, clock);
        return new JdbcToolInvocationAccess(identities, readers.create(source), transactions, guard, scheduler, clock);
    }
}
