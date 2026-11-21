package com.arte.app.config;

import com.arte.app.platform.persistence.R2dbcPublicTransactionRunner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.r2dbc.autoconfigure.ConnectionFactoryOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.connection.init.ConnectionFactoryInitializer;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.util.Objects;

/**
 * Boot 单连接工厂上的公共响应式事务配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:16 ✾
 */
@Configuration(proxyBeanMethods = false)
public class R2dbcTransactionConfiguration {

    @Bean
    ConnectionFactoryOptionsBuilderCustomizer sharedMySqlTarget(
            @Value("${spring.datasource.druid.app.url}") String jdbcUrl) {
        // Remove when the remaining independent JDBC transactions migrate in R4.
        return builder -> {
            var options = builder.build();
            URI jdbc;
            try {
                jdbc = URI.create(jdbcUrl.substring("jdbc:".length()));
            } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
                throw new IllegalStateException("Invalid app JDBC target");
            }
            int jdbcPort = jdbc.getPort() < 0 ? 3306 : jdbc.getPort();
            String r2dbcPort = Objects.toString(options.getValue(ConnectionFactoryOptions.PORT), "3306");
            String r2dbcHost = Objects.toString(options.getValue(ConnectionFactoryOptions.HOST), "");
            String jdbcPath = jdbc.getPath();
            String r2dbcDatabase = Objects.toString(options.getValue(ConnectionFactoryOptions.DATABASE), "");
            if (!jdbcUrl.startsWith("jdbc:mysql://") || jdbc.getHost() == null
                    || !jdbc.getHost().equalsIgnoreCase(r2dbcHost)
                    || !Integer.toString(jdbcPort).equals(r2dbcPort)
                    || r2dbcDatabase.isBlank()
                    || !Objects.equals(jdbcPath, "/" + r2dbcDatabase)) {
                throw new IllegalStateException("R2DBC and transitional JDBC must target the same MySQL database");
            }
        };
    }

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
