package com.arte.ai.config;

import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import com.arte.ai.application.search.ConversationSearchMaintenance;
import com.arte.ai.application.search.ConversationSearchSyncWorker;
import com.arte.ai.infrastructure.search.ConversationSearchBootstrap;
import com.arte.ai.infrastructure.search.ElasticsearchConversationSearchWriter;
import com.arte.ai.spi.search.ConversationSearchIndexLock;
import com.arte.ai.spi.search.ConversationSearchSource;
import com.arte.ai.spi.search.ConversationSearchSyncStore;
import com.arte.ai.spi.search.ConversationSearchWriter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;


/**
 * 初始化和扫描均关闭时不创建存储适配器；构造阶段不访问远端。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
@AutoConfiguration(after = AiSearchConfiguration.class)
@ConditionalOnProperty(prefix = "arte.ai-new-search", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
@ConditionalOnExpression("${arte.ai-new-search.initialize-on-startup:false} || ${arte.ai-new-search.scan-enabled:false} || ${arte.ai-new-search.backfill-enabled:false} || ${arte.ai-new-search.reconcile-enabled:false}")
public class AiSearchSyncConfiguration {

    @Bean
    @ConditionalOnMissingBean(ConversationSearchWriter.class)
    ConversationSearchWriter searchWriter(ReactiveElasticsearchClient client, AiSearchProperties p) {
        return new ElasticsearchConversationSearchWriter(client, p);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-search", name = "initialize-on-startup", havingValue = "true")
    ConversationSearchBootstrap searchBootstrap(ReactiveElasticsearchClient client, ObjectProvider<ConversationSearchIndexLock> lock,
                                                AiSearchProperties p, ObjectProvider<ConversationSearchSyncStore> store,
                                                ObjectProvider<ConversationSearchIndexLock.Reactive> reactiveLock,
                                                ObjectProvider<ConversationSearchSyncStore.Reactive> reactiveStore,
                                                ConversationSearchWriter writer) {
        var nativeStore = reactiveStore.getIfAvailable();
        return nativeStore == null ? new ConversationSearchBootstrap(client, lock.getObject(), store.getObject(), writer, p)
                : new ConversationSearchBootstrap(client, null, null, reactiveLock.getObject(), nativeStore, writer, p);
    }

    @Bean
    ConversationSearchSyncWorker searchSyncWorker(ObjectProvider<ConversationSearchSource> source, ObjectProvider<ConversationSearchSyncStore> store,
                                                  ObjectProvider<ConversationSearchSource.Reactive> reactiveSource,
                                                  ObjectProvider<ConversationSearchSyncStore.Reactive> reactiveStore,
                                                  ConversationSearchWriter writer, AiSearchProperties p,
                                                  @Qualifier("aiSearchScheduler") Scheduler scheduler) {
        var nativeStore = reactiveStore.getIfAvailable();
        return nativeStore == null ? new ConversationSearchSyncWorker(source.getObject(), store.getObject(), writer, p)
                : new ConversationSearchSyncWorker(reactiveSource.getObject(), nativeStore, writer, p, scheduler);
    }

    @Bean
    ConversationSearchMaintenance searchMaintenance(ConversationSearchWriter writer, ObjectProvider<ConversationSearchSyncStore> store,
                                                     AiSearchProperties p, @Qualifier("aiSearchScheduler") Scheduler scheduler,
                                                     ConversationSearchSyncWorker worker, ObjectProvider<ConversationSearchIndexLock> lock,
                                                     ObjectProvider<ConversationSearchSyncStore.Reactive> reactiveStore,
                                                     ObjectProvider<ConversationSearchIndexLock.Reactive> reactiveLock) {
        var nativeStore = reactiveStore.getIfAvailable();
        return nativeStore == null ? new ConversationSearchMaintenance(writer, store.getObject(), p, scheduler, worker, lock.getObject())
                : new ConversationSearchMaintenance(writer, null, p, scheduler, worker, null, nativeStore, reactiveLock.getObject());
    }

    @Bean
    ConversationSearchScanLifecycle searchScanLifecycle(ConversationSearchSyncWorker worker, AiSearchProperties p, @Qualifier("aiSearchScheduler") Scheduler scheduler,
                                                        ObjectProvider<ConversationSearchBootstrap> bootstrap) {
        return new ConversationSearchScanLifecycle(worker, p, scheduler, bootstrap.getIfAvailable());
    }
}
