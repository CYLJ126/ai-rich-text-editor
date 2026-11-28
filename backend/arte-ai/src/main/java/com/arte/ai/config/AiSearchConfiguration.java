package com.arte.ai.config;

import com.arte.ai.api.conversation.ConversationArchiveCommands;
import com.arte.ai.application.conversation.NoopConversationArchiveReader;
import com.arte.ai.application.conversation.UnsupportedConversationArchiveCommands;
import com.arte.ai.infrastructure.search.ConversationSearchBootstrap;
import com.arte.ai.infrastructure.search.ElasticsearchConversationSearchIndex;
import com.arte.ai.spi.conversation.ConversationArchiveReader;
import com.arte.ai.spi.search.ConversationSearchIndex;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * 默认仅装配可替换归档端口；只有显式开启初始化才在 ApplicationReady 后访问远端。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
@AutoConfiguration(after = AiAdmissionConfiguration.class)
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(AiSearchProperties.class)
public class AiSearchConfiguration {
    @Bean
    @ConditionalOnMissingBean(ConversationArchiveReader.class)
    ConversationArchiveReader conversationArchiveReader() {
        return new NoopConversationArchiveReader();
    }

    @Bean
    @ConditionalOnMissingBean(ConversationArchiveCommands.class)
    ConversationArchiveCommands conversationArchiveCommands() {
        return new UnsupportedConversationArchiveCommands();
    }

    @Bean(name = "aiSearchScheduler", destroyMethod = "dispose")
    @ConditionalOnProperty(prefix = "arte.ai-new-search", name = "enabled", havingValue = "true")
    Scheduler searchScheduler(AiSearchProperties p) {
        return Schedulers.newBoundedElastic(p.limits().ioThreads(), p.limits().queuedTasks(), "arte-ainew-search");
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSearchIndex.class)
    @ConditionalOnProperty(prefix = "arte.ai-new-search", name = "enabled", havingValue = "true")
    ConversationSearchIndex conversationSearchIndex(ReactiveElasticsearchClient es, RedissonClient requiredRedis,
                                                    AiSearchProperties p,
                                                    ObjectProvider<ConversationSearchBootstrap> bootstrap) {
        // 声明 Redis 为搜索依赖；会话持久化和查询应用服务在第三阶段交付。
        return new ElasticsearchConversationSearchIndex(es, p, () -> !p.initializeOnStartup()
                || bootstrap.getIfAvailable() != null && bootstrap.getObject().isReady());
    }
}
