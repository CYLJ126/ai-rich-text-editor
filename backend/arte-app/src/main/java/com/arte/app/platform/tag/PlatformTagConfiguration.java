package com.arte.app.platform.tag;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.connection.init.ConnectionFactoryInitializer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 使用 Boot 的 R2DBC 连接工厂核验已安装的公共标签表结构。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 11:14 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform", name = {"identity.enabled", "persistence.enabled", "workspace.enabled"}, havingValue = "true")
public class PlatformTagConfiguration {
    @Bean
    ConnectionFactoryInitializer platformTagSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> probe(connection, """
                SELECT id, parent_id, sort_rank, name, normalized_name, state, version, created_by, created_at, archived_at
                FROM arte_platform_tag WHERE 1 = 0
                """).then(Mono.defer(() -> probe(connection, """
                SELECT binding_key, tenant_id, workspace_id, resource_type, resource_id, tag_id, bound_by, bound_at
                FROM arte_platform_resource_tag WHERE 1 = 0
                """))));
        return initializer;
    }

    private static Mono<Void> probe(Connection connection, String sql) {
        return Flux.from(connection.createStatement(sql).execute()).concatMap(result -> result.map((row, metadata) -> 1), 1).then();
    }
}
