package com.arte.app.config;

import com.arte.ai.persistence.r2dbc.R2dbcToolObservationStore;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.persistence.R2dbcPublicTransactionRunner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.asyncer.r2dbc.mysql.MySqlConnectionFactoryProvider;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.r2dbc.autoconfigure.ConnectionFactoryOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.connection.init.ConnectionFactoryInitializer;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.netty.resources.LoopResources;
import reactor.netty.tcp.TcpResources;
import reactor.netty.transport.NameResolverProvider;

import java.time.Duration;

/**
 * Boot 单连接工厂上的公共响应式事务配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:16 ✾
 */
@Configuration(proxyBeanMethods = false)
public class R2dbcTransactionConfiguration {

    @Bean(destroyMethod = "close")
    DnsAddressResolverGroup mysqlDnsResolver() {
        // 容器重建后服务名可能指向新地址，限制新建数据库连接使用旧地址的时间。
        return NameResolverProvider.builder()
                .cacheMaxTimeToLive(Duration.ofSeconds(1))
                .cacheNegativeTimeToLive(Duration.ZERO)
                .build()
                .newNameResolverGroup(TcpResources.get(), LoopResources.DEFAULT_NATIVE);
    }

    @Bean
    ConnectionFactoryOptionsBuilderCustomizer mysqlResolverCustomizer(DnsAddressResolverGroup mysqlDnsResolver) {
        return builder -> builder.option(MySqlConnectionFactoryProvider.RESOLVER, mysqlDnsResolver);
    }

    @Bean
    PublicTransactionRunner publicTransactionRunner(
            R2dbcTransactionManager manager,
            @Value("${arte.platform.transaction.timeout-seconds:15}") int timeoutSeconds) {
        if (timeoutSeconds < 1) {
            throw new IllegalArgumentException("Platform transaction timeout must be positive");
        }
        // MySQL's R2DBC driver applies READ_ONLY when it starts the transaction.
        return new R2dbcPublicTransactionRunner(manager, timeoutSeconds);
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.ai.enabled", "arte.ai-execution.enabled"}, havingValue = "true")
    R2dbcToolObservationStore aiToolObservationStore(DatabaseClient database, PublicTransactionRunner transactions,
                                                      ExecutionRecordCodec codec) {
        return new R2dbcToolObservationStore(database, transactions, codec);
    }

    @Bean
    @ConditionalOnProperty(name = {"arte.ai.enabled", "arte.ai-execution.enabled", "arte.ai.automation.enabled"}, havingValue = "true")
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
