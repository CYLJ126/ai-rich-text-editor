package com.arte.ai.testing;

import com.arte.ai.config.AiProperties;
import com.arte.ai.persistence.mybatis.JdbcChatCommandStore;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;

/** 测试中用同一物理事务验证聊天登记、会话门控和受理的原子性。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.ai-chat-command", name = "gate-enabled", havingValue = "true")
public class JdbcChatCommandFixtureConfiguration {

    @Bean(initMethod = "verifySchema")
    JdbcChatCommandStore jdbcChatCommands(AiProperties properties, ListableBeanFactory beans, ExecutionRecordCodec codec,
                                         @Qualifier("aiPersistenceScheduler") Scheduler scheduler) {
        return new JdbcChatCommandStore(beans.getBean(properties.dataSourceBean(), DataSource.class), codec, scheduler);
    }
}
