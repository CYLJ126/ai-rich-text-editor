package com.arte.app;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.app.config.ElasticsearchConfig;
import com.arte.app.config.R2dbcTransactionConfiguration;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.elasticsearch.autoconfigure.DataElasticsearchAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.TransactionManager;

import javax.sql.DataSource;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AIRichTextEditorApplicationTest {

    @Test
    void configuresAndClosesOnlyTheReactiveDatabasePool() {
        var closedPool = new AtomicReference<ConnectionPool>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(R2dbcAutoConfiguration.class, R2dbcTransactionManagerAutoConfiguration.class))
                .withUserConfiguration(R2dbcTransactionConfiguration.class)
                .withPropertyValues("spring.r2dbc.url=r2dbc:mysql://127.0.0.1:1/single_app_source",
                        "spring.r2dbc.username=pool-test", "spring.r2dbc.pool.initial-size=0")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(DataSource.class).isEmpty());
                    assertEquals(1, context.getBeansOfType(ConnectionFactory.class).size());
                    assertEquals(1, context.getBeansOfType(TransactionManager.class).size());
                    var pool = assertInstanceOf(ConnectionPool.class, context.getBean(ConnectionFactory.class));
                    var manager = assertInstanceOf(R2dbcTransactionManager.class, context.getBean(TransactionManager.class));
                    assertSame(pool, manager.getConnectionFactory());
                    assertSame(pool, context.getBean(DatabaseClient.class).getConnectionFactory());
                    closedPool.set(pool);
                });
        assertTrue(closedPool.get().isDisposed());
    }

    @Test
    void elasticsearchHasOneReactiveClientAndOneTransport() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataElasticsearchAutoConfiguration.class))
                .withUserConfiguration(ElasticsearchConfig.class)
                .withPropertyValues("elasticsearch.pool.max-conn-total=4", "elasticsearch.pool.max-conn-per-route=4")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBeansOfType(ElasticsearchClient.class).isEmpty());
                    assertEquals(1, context.getBeansOfType(ReactiveElasticsearchClient.class).size());
                    assertEquals(1, context.getBeansOfType(Rest5ClientTransport.class).size());
                    assertEquals(1, context.getBeansOfType(Rest5Client.class).size());
                    var reactive = context.getBean(ReactiveElasticsearchClient.class);
                    assertSame(context.getBean(Rest5ClientTransport.class), reactive._transport());
                });
    }
}
