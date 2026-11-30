package com.arte.app;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.control.CapabilityCatalog;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.GenerationDispatcher;
import com.arte.ai.application.execution.LocalDispatchNotifier;
import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.config.AiExecutionConfiguration;
import com.arte.ai.config.AiProperties;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.persistence.r2dbc.R2dbcToolObservationStore;
import com.arte.ai.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ai.spi.control.AiExecutionPolicyProvider;
import com.arte.ai.spi.control.BudgetDefinitionProvider;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.persistence.*;
import com.arte.app.config.ElasticsearchConfig;
import com.arte.app.config.R2dbcTransactionConfiguration;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.ai.R2dbcProviderContinuationStore;
import com.arte.app.platform.ai.R2dbcThinkingSnapshotStore;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.elasticsearch.autoconfigure.DataElasticsearchAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.TransactionManager;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

class AIRichTextEditorApplicationTest {

    @Test
    void aiDispatcherStartsWithOnlyR2dbcIncludingWhenContinuationIsEnabled() {
        var runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(R2dbcAutoConfiguration.class, R2dbcTransactionManagerAutoConfiguration.class,
                        AiExecutionConfiguration.class))
                .withUserConfiguration(AiTestProperties.class, R2dbcTransactionConfiguration.class, R2dbcBudgetSettlementService.class,
                        R2dbcThinkingSnapshotStore.class, R2dbcProviderContinuationStore.class)
                .withPropertyValues("spring.r2dbc.url=r2dbc:mysql://127.0.0.1:1/single_app_source",
                        "spring.r2dbc.username=pool-test", "spring.r2dbc.pool.initial-size=0",
                        "arte.ai.enabled=true", "arte.ai.release-ref=fixture")
                .withBean("aiClock", Clock.class, Clock::systemUTC)
                .withBean(ExecutionRecordCodec.class, JacksonExecutionRecordCodec::new)
                .withBean(LocalDispatchNotifier.class, LocalDispatchNotifier::new)
                .withBean(LocalExecutionEventNotifier.class, LocalExecutionEventNotifier::new)
                .withBean(ExecutionAttemptStore.class, () -> mock(ExecutionAttemptStore.class,
                        withSettings().extraInterfaces(ExecutionAttemptStore.ReactiveDispatch.class)))
                .withBean(ExecutionOutboxStore.class, () -> mock(ExecutionOutboxStore.class, withSettings()
                        .extraInterfaces(com.arte.ai.spi.persistence.DispatchSchedulingStore.class)));
        for (var dependency : List.of(AdmissionAuthorization.class, CapabilityCatalog.class, BindingManager.class,
                PublishedAiCatalog.class, ExecutionLookupStore.class, ExecutionCompletionStore.class, ExecutionEventStore.class,
                ExecutionRecoveryStore.class, ContextSnapshotReader.class, ExecutionResultStore.class,
                ModelGateway.class, AiExecutionPolicyProvider.class, AiAdmissionAuthorizationGuard.class, BudgetDefinitionProvider.class,
                GenerationAdmissionStore.class, InvocationControlStore.class, ConversationStateStore.class, ExecutionReadStore.class)) {
            runner = withMock(runner, dependency);
        }
        for (boolean continuation : List.of(false, true)) {
            var configured = continuation ? runner.withPropertyValues(
                    "arte.ai-continuation.active-key-id=fixture", "arte.ai-continuation.keys.fixture=AAAAAAAAAAAAAAAAAAAAAA==") : runner;
            configured.run(context -> {
                if (context.getStartupFailure() != null)
                    throw new AssertionError("AI dispatcher context failed to start", context.getStartupFailure());
                assertTrue(context.getBeansOfType(org.springframework.transaction.PlatformTransactionManager.class).isEmpty());
                assertEquals(1, context.getBeansOfType(GenerationDispatcher.class).size());
                assertTrue(context.getBean(com.arte.ai.application.execution.InvocationDispatchWorker.class).isRunning());
                assertEquals(1, context.getBeansOfType(ThinkingSnapshotStore.class).size());
                assertInstanceOf(R2dbcThinkingSnapshotStore.class, context.getBean(ThinkingSnapshotStore.class));
                assertInstanceOf(R2dbcToolObservationStore.class, context.getBean(ToolObservationStore.class));
                assertEquals(continuation ? 1 : 0, context.getBeansOfType(ProviderContinuationStore.class).size());
                if (continuation)
                    assertInstanceOf(R2dbcProviderContinuationStore.class, context.getBean(ProviderContinuationStore.class));
            });
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AiProperties.class)
    static class AiTestProperties {
    }

    private static <T> ApplicationContextRunner withMock(ApplicationContextRunner runner, Class<T> type) {
        return runner.withBean(type, () -> mock(type));
    }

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
                    assertTrue(context.getBeansOfType(org.springframework.transaction.PlatformTransactionManager.class).isEmpty());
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
