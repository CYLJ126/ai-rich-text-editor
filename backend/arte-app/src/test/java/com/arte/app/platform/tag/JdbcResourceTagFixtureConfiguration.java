package com.arte.app.platform.tag;

import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.tag.ResourceTagService;
import com.arte.core.application.tag.DefaultResourceTagService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.tag.ResourceTagAdapter;
import com.arte.core.spi.tag.TagDictionaryListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * 为 JDBC 兼容测试装配平台标签存储和命令服务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform", name = {"identity.enabled", "persistence.enabled",
        "workspace.enabled"}, havingValue = "true")
public class JdbcResourceTagFixtureConfiguration {

    @Bean
    ResourceTagService resourceTagService(@Qualifier("appDataSource") DataSource source,
                                          @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx,
                                          @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                          @Qualifier("platformWorkspaceClock") Clock clock,
                                          WorkspaceWriteGuard guard, IdentityProvider identities,
                                          CommandReceiptStore receipts, JdbcOutboxStore outbox, AuditSink audit,
                                          PlatformIdGenerator ids, ObjectProvider<ResourceTagAdapter> adapters,
                                          ObjectProvider<TagDictionaryListener> listeners) {
        var store = new JdbcResourceTagStore(source, tx);
        store.verifySchema();
        return new DefaultResourceTagService(store, adapters.orderedStream().toList(), authorization, guard, tx,
                identities, receipts, outbox, audit, ids, clock, listeners.orderedStream().toList());
    }
}
