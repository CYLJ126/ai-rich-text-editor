package com.arte.ainew.config;

import com.arte.ainew.api.conversation.ConversationSearchService;
import com.arte.ainew.application.search.DefaultConversationSearchService;
import com.arte.ainew.application.search.SearchReadAuthorization;
import com.arte.ainew.infrastructure.search.RedisConversationSearchSessions;
import com.arte.ainew.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ainew.spi.search.ConversationSearchIndex;
import com.arte.ainew.spi.search.ConversationSearchReads;
import com.arte.ainew.spi.search.ConversationSearchSessions;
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
@AutoConfiguration(after = NewAiSearchConfiguration.class)
@ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-search.enabled", "arte.ai-new-search.query-enabled"}, havingValue = "true")
public class NewAiSearchQueryConfiguration {

    @Bean(name = "newAiSearchApplicationScheduler", destroyMethod = "dispose")
    Scheduler applicationScheduler(NewAiSearchProperties p) {
        return Schedulers.newBoundedElastic(p.limits().ioThreads(), p.limits().queuedTasks(), "arte-search-query");
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSearchSessions.class)
    ConversationSearchSessions searchSessions(RedissonClient redis, NewAiSearchProperties p) {
        return new RedisConversationSearchSessions(redis, p);
    }

    @Bean
    @ConditionalOnMissingBean(com.arte.ainew.spi.conversation.ConversationContentVisibility.class)
    com.arte.ainew.spi.conversation.ConversationContentVisibility searchContentVisibility(ConversationSearchReads reads,
                                                                                          @Qualifier("newAiSearchApplicationScheduler") Scheduler scheduler) {
        return (owner, invocations) -> reads.readableInvocations(owner, invocations, scheduler);
    }

    @Bean
    @ConditionalOnMissingBean(ConversationSearchService.class)
    ConversationSearchService searchService(ConversationSearchIndex index, ConversationSearchSessions sessions, ConversationSearchReads reads,
                                            ExecutionAuthorizationResolver resolver, NewAiSearchProperties p, @Qualifier("newAiClock") Clock clock,
                                            @Qualifier("newAiSearchApplicationScheduler") Scheduler scheduler) {
        return new DefaultConversationSearchService(index, sessions, reads, new SearchReadAuthorization(resolver, clock), p, scheduler, clock);
    }
}
