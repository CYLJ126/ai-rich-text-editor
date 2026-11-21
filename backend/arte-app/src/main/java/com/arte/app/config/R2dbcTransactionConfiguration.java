package com.arte.app.config;

import com.arte.app.platform.persistence.R2dbcPublicTransactionRunner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.connection.init.ConnectionFactoryInitializer;
import reactor.core.publisher.Flux;

/**
 * Boot 单连接工厂上的公共响应式事务配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:16 ✾
 */
@Configuration(proxyBeanMethods = false)
public class R2dbcTransactionConfiguration {

    @Bean
    PublicTransactionRunner publicTransactionRunner(
            R2dbcTransactionManager manager,
            @Value("${arte.platform.persistence.transaction-timeout-seconds:10}") int timeoutSeconds) {
        // MySQL's R2DBC driver applies READ_ONLY when it starts the transaction.
        return new R2dbcPublicTransactionRunner(manager, timeoutSeconds);
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-execution.enabled", "arte.ai-new.automation.enabled"}, havingValue = "true")
    ConnectionFactoryInitializer aiAutomationSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just(
                        "SELECT owner_key, version_no FROM arte_ai_skill_version WHERE 1 = 0",
                        "SELECT owner_key, target_key, revision FROM arte_ai_automation_run WHERE 1 = 0")
                .concatMap(sql -> Flux.from(connection.createStatement(sql).execute())
                        .concatMap(result -> result.map((row, metadata) -> 1)), 1).then());
        return initializer;
    }
}
