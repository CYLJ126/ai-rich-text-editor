package com.arte.app.platform.tag;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.tag.ResourceTagService;
import com.arte.core.application.tag.DefaultResourceTagService;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.tag.ResourceTagAdapter;
import com.arte.core.spi.tag.TagDictionaryListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 为 同步业务契约测试装配平台标签存储和命令服务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
@Configuration(proxyBeanMethods = false)
public class ResourceTagFixtureConfiguration {

    @Bean
    ResourceTagService resourceTagService(@Qualifier("platformFixtureDatabase") FixtureDatabase source,
                                          @Qualifier("platformTransactionRunner") SynchronousTransactionRunner tx,
                                          @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                          @Qualifier("platformWorkspaceClock") Clock clock,
                                          WorkspaceWriteGuard guard, IdentityProvider identities,
                                          CommandReceiptStore receipts, SynchronousOutboxStore outbox, AuditSink audit,
                                          PlatformIdGenerator ids, ObjectProvider<ResourceTagAdapter> adapters,
                                          ObjectProvider<TagDictionaryListener> listeners) {
        var store = new ResourceTagFixtureStore(source, tx);
        store.verifySchema();
        return new DefaultResourceTagService(store, adapters.orderedStream().toList(), authorization, guard, tx,
                identities, receipts, outbox, audit, ids, clock, listeners.orderedStream().toList());
    }
}
