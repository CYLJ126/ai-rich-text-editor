package com.arte.app.platform.article;

import com.arte.article.infrastructure.ArticlePersistenceContext;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.connection.init.ConnectionFactoryInitializer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.sql.DataSource;

/**
 * 文章协作表使用应用 R2DBC 工厂核验。过渡期的其他文章业务共用平台 JDBC 事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public class ArticlePersistenceConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "arte.article", name = {"writing.enabled", "organization.enabled", "collaboration.enabled"}, havingValue = "true")
    ConnectionFactoryInitializer articleCollaborationSchemaCheck(ConnectionFactory connectionFactory) {
        var initializer = new ConnectionFactoryInitializer();
        initializer.setConnectionFactory(connectionFactory);
        initializer.setDatabasePopulator(connection -> Flux.just("comment_thread", "comment", "attachment", "attachment_link", "delivery_policy",
                        "delivery", "delivery_item", "delivery_asset", "link_session", "delivery_candidate", "export", "public_copy_source")
                .concatMap(table -> probe(connection, "SELECT * FROM arte_article_" + table + " WHERE 1 = 0"), 1)
                .then(Mono.defer(() -> probe(connection, "SELECT allow_copy FROM arte_article_delivery WHERE 1 = 0"))));
        return initializer;
    }

    private static Mono<Void> probe(Connection connection, String sql) {
        return Flux.from(connection.createStatement(sql).execute()).concatMap(result -> result.map((row, metadata) -> 1), 1).then();
    }

    @Bean("articlePersistenceContext")
    ArticlePersistenceContext articlePersistenceContext(
            @Qualifier("appDataSource") DataSource source,
            @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions) {
        return new ArticlePersistenceContext(source, transactions);
    }
}
