package com.arte.ai.config;

import com.arte.ai.api.conversation.ConversationSearchService;
import com.arte.ai.application.search.DefaultConversationSearchService;
import com.arte.ai.application.search.SearchReadAuthorization;
import com.arte.ai.infrastructure.search.RedisConversationSearchSessions;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ai.spi.search.ConversationSearchIndex;
import com.arte.ai.spi.search.ConversationSearchReads;
import com.arte.ai.spi.search.ConversationSearchSessions;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;

/**
 * 组装会话搜索查询、Redis 会话和可见性校验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
@AutoConfiguration(after = AiSearchConfiguration.class)
@ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-search.enabled", "arte.ai-new-search.query-enabled"}, havingValue = "true")
public class AiSearchQueryConfiguration {

    @Bean(name = "aiSearchApplicationScheduler", destroyMethod = "dispose")
    Scheduler applicationScheduler(AiSearchProperties p) {
        return Schedulers.newBoundedElastic(p.limits().ioThreads(), p.limits().queuedTasks(), "arte-search-query");
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSearchSessions.class)
    ConversationSearchSessions searchSessions(RedissonClient redis, AiSearchProperties p) {
        return new RedisConversationSearchSessions(redis, p);
    }

    @Bean
    @ConditionalOnMissingBean(com.arte.ai.spi.conversation.ConversationContentVisibility.class)
    com.arte.ai.spi.conversation.ConversationContentVisibility searchContentVisibility(ConversationSearchReads reads,
                                                                                          @Qualifier("aiSearchApplicationScheduler") Scheduler scheduler) {
        return (owner, invocations) -> reads.readableInvocations(owner, invocations, scheduler);
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSearchService.class)
    ConversationSearchService searchService(ConversationSearchIndex index, ConversationSearchSessions sessions, ConversationSearchReads reads,
                                            ExecutionAuthorizationResolver resolver, AiSearchProperties p, @Qualifier("aiClock") Clock clock,
                                            @Qualifier("aiSearchApplicationScheduler") Scheduler scheduler) {
        return new DefaultConversationSearchService(index, sessions, reads, new SearchReadAuthorization(resolver, clock), p, scheduler, clock);
    }
}
