package com.arte.app.platform.persistence;

import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.ExecutionEventService;
import com.arte.ai.application.execution.InvocationBudgetStatusResolver;
import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.application.tool.approval.ToolApprovalService;
import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.application.tool.management.ToolManagementService;
import com.arte.ai.config.*;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.persistence.r2dbc.R2dbcToolObservationStore;
import com.arte.ai.spi.auth.ToolManagementAccess;
import com.arte.ai.spi.persistence.ToolCatalogStore;
import com.arte.ai.spi.persistence.ToolDiscoveryManagementStore;
import com.arte.ai.spi.persistence.ToolObservationStore;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.ai.web.ToolManagementExceptionHandler;
import com.arte.ai.web.controller.*;
import com.arte.app.platform.ai.*;
import com.arte.app.platform.ai.tool.LocalTextTools;
import com.arte.app.platform.ai.tool.LocalToolWriteProperties;
import com.arte.app.platform.ai.tool.LocalWorkspaceTools;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.core.i18n.MessageUtils;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import io.r2dbc.spi.Connection;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.ExecuteFunction;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本机验收使用正式 Spring 装配、当前平台授权与独立测试数据库；不替换 TOOL 实现或授权端口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/19 11:18 ✾
 */
final class ToolAcceptanceRig implements AutoCloseable {
    static final Duration DB_WAIT = Duration.ofSeconds(15);

    final DatabaseAiControlIntegrationTest base = new DatabaseAiControlIntegrationTest();
    final JsonMapper json = JsonMapper.builder().build();
    final Scope scope;
    final AiR2dbcTestDatabase database;
    final Connection ddl;
    final LocalTextTools tools = new LocalTextTools(Clock.systemUTC());
    private final List<ManagementHttpHarness> clients = new ArrayList<>();

    ToolAcceptanceRig() throws Exception {
        base.f.setup();
        database = AiR2dbcTestDatabase.connect(base.f.source);
        ddl = Mono.from(database.client().getConnectionFactory().create()).block(DB_WAIT);
        // H2 约束表达式持有建表会话；验收期间保持此连接存活，MySQL 仍执行原始 DDL。
        for (String file : List.of("../arte-ai/scripts/arte-ai-ddl-mysql.sql", "scripts/arte-platform-ai-control-ddl-mysql.sql", "scripts/arte-ai-model-egress-policy-ddl-mysql.sql")) {
            String sql = Files.readString(Path.of(file));
            if (base.f.mysql == null) sql = sql.replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "")
                    .replaceAll("(?i)ENGINE\\s*=\\s*InnoDB", "").replaceAll("(?im)^SET\\s+[^;]*;", "");
            new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)))
                    .populate(ddl).block(DB_WAIT);
        }
        if (base.f.mysql == null) {
            database.execute("ALTER TABLE arte_rbac_user ALTER COLUMN status VARCHAR(4)");
            database.execute("ALTER TABLE arte_platform_principal_identity ALTER COLUMN created_at TIMESTAMP(6) WITH TIME ZONE");
            database.execute("ALTER TABLE arte_platform_principal_identity ALTER COLUMN retired_at TIMESTAMP(6) WITH TIME ZONE");
        } else {
            database.execute("ALTER TABLE arte_rbac_user MODIFY COLUMN status CHAR NOT NULL");
        }
        database.execute("CREATE TABLE arte_rbac_relation(id BIGINT AUTO_INCREMENT PRIMARY KEY,source VARCHAR(64),binding_type VARCHAR(32),target VARCHAR(64), UNIQUE(source,binding_type,target))");
        database.execute("CREATE TABLE arte_rbac_role(role_code VARCHAR(64) PRIMARY KEY,status VARCHAR(4))");
        for (var permission : List.of("aiTool:list", "aiTool:invoke", "aiTool:manage", "aiConfiguration:manage"))
            database.execute("INSERT INTO arte_rbac_relation(source,binding_type,target) VALUES('alice','user_to_operation',?)", permission);
        scope = base.f.initialize().value().workspace().scope();
        setAiEnabled(true);
        var messages = new ResourceBundleMessageSource();
        messages.setBasename("i18n/messages");
        MessageUtils.setMessageSource(messages);
    }

    ApplicationContextRunner context() {
        return context(base.f.source);
    }

    ApplicationContextRunner context(DataSource source) {
        return context(source, io.r2dbc.spi.Statement::execute);
    }

    ApplicationContextRunner context(DataSource source, ExecuteFunction observationQueries) {
        return base.context(source).withUserConfiguration(ToolAuthorizationJdbcFixtures.class,
                        PlatformToolExecutionConfiguration.class, AiReactiveTestStorageConfiguration.Tools.class, ManualDispatch.class)
                .withBean(ToolObservationStore.class, () -> {
                    var connection = database.client().getConnectionFactory();
                    return new R2dbcToolObservationStore(DatabaseClient.builder().connectionFactory(connection).executeFunction(observationQueries).build(),
                            new R2dbcPublicTransactionRunner(new R2dbcTransactionManager(connection), 10),
                            new com.arte.ai.persistence.codec.JacksonExecutionRecordCodec());
                })
                .withBean(AiR2dbcTestDatabase.class, () -> database)
                .withBean(ToolDiscoveryManagementStore.class, () -> {
                    var codec = new com.arte.ai.persistence.codec.JacksonExecutionRecordCodec();
                    var clock = Clock.systemUTC();
                    var catalog = new R2dbcToolCatalogStore(database.client(), database.transactions(), codec, clock);
                    return new R2dbcToolDiscoveryManagementStore(database.client(), database.transactions(), catalog, codec, clock);
                })
                .withConfiguration(AutoConfigurations.of(AiToolConfiguration.class, AiToolGatewayConfiguration.class,
                        AiToolExecutionConfiguration.class, AiToolManagementConfiguration.class, AiExecutionConfiguration.class))
                .withPropertyValues("test.arte.tools=true",
                        "arte.ai-execution.scheduling.tool-manifest=" + manifest());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ManualDispatch {
        @Bean
        static BeanPostProcessor manualToolDispatch() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof AiExecutionProperties properties)) return bean;
                    return new AiExecutionProperties(false, properties.concurrency(), properties.pollInterval(),
                            properties.outboxLease(), properties.attemptLease(), properties.reservationRetention(),
                            properties.dispatchLimits(), properties.retry(), properties.scheduling());
                }
            };
        }
    }

    String manifest(StaticToolRegistry.Registration... extra) {
        var registrations = new ArrayList<>(tools.registry().registrations());
        var writes = new LocalWorkspaceTools(new LocalToolWriteProperties(true), new com.arte.ai.persistence.codec.JacksonExecutionRecordCodec(),
                (call, command, result) -> reactor.core.publisher.Mono.error(new IllegalStateException("Manifest fixture cannot execute writes")));
        registrations.add(writes.registration());
        registrations.addAll(List.of(extra));
        var definitions = registrations.stream().map(registration -> registration.source().discover().block()).toList();
        return StaticToolDiscovery.manifest(new ToolCatalogStore.Batch(
                registrations.stream().map(StaticToolRegistry.Registration::provider).toList(),
                definitions.stream().flatMap(value -> value.schemas().stream()).toList(),
                definitions.stream().flatMap(value -> value.tools().stream()).toList()));
    }

    void setAiEnabled(boolean enabled) {
        var value = new AiControlData.WorkspaceConfiguration(scope, enabled, List.of(), 1, 0);
        if (database.scalar("SELECT COUNT(*) FROM arte_ai_workspace_budget_rule WHERE tenant_id=? AND workspace_id=?", Long.class, scope.tenantId(), scope.workspaceId()) == 0) {
            database.execute("INSERT INTO arte_ai_workspace_budget_rule(tenant_id,workspace_id,payload,version) VALUES(?,?,?,0)", scope.tenantId(), scope.workspaceId(), base.f.json.write(new AiControlData.BudgetRules(scope, List.of(), 0)));
        }
        long rows = database.sql("UPDATE arte_ai_workspace_configuration SET payload=? WHERE tenant_id=? AND workspace_id=?",
                base.f.json.write(value), scope.tenantId(), scope.workspaceId()).fetch().rowsUpdated().block(DB_WAIT);
        if (rows == 0)
            database.execute("INSERT INTO arte_ai_workspace_configuration(tenant_id,workspace_id,payload,version) VALUES(?,?,?,0)",
                    scope.tenantId(), scope.workspaceId(), base.f.json.write(value));
    }

    ManagementHttpHarness client(ApplicationContext c) {
        return client(c, false);
    }

    ManagementHttpHarness client(ApplicationContext c, boolean observed) {
        var http = new AiHttpContext(c.getBean(ExecutionContextFactory.class), c.getBean(AiProperties.class));
        var builder = WebTestClient.bindToController(new com.arte.ai.web.controller.AiToolObservationController(c.getBean(com.arte.ai.application.tool.observation.ToolObservationService.class), http, c.getBean(AiProperties.class)),
                new AiToolReconciliationController(c.getBeanProvider(com.arte.ai.application.tool.outcome.ToolReconciliationService.class), c.getBean(ToolManagementAccess.class)), new AiToolApprovalController(c.getBeanProvider(ToolApprovalService.class), http, c.getBean(AiProperties.class)), new AiToolController(c.getBean(ToolManagementService.class),
                        managementAccess(c)),
                new AiToolSubmissionController(c.getBeanProvider(ToolAdmissionService.class), http, c.getBean(AiProperties.class)),
                new AiInvocationController(c.getBean(ExecutionControl.class),
                        c.getBean(ExecutionEventService.class), http, c.getBean(AiProperties.class),
                        c.getBean(InvocationBudgetStatusResolver.class), c.getBean(com.arte.ai.application.conversation.ConversationExecutionPolicy.class)),
                new AiToolInvocationController(c.getBean(ExecutionControl.class), http, c.getBean(AiProperties.class)))
                .controllerAdvice(new ToolManagementExceptionHandler(), new ConversationExceptionHandler());
        if (observed) {
            builder.webFilter(new com.arte.app.diagnostics.AiHttpObservationWebFilter());
        }
        ManagementHttpHarness client = new ManagementHttpHarness(builder);
        clients.add(client);
        return client;
    }

    private ToolManagementAccess managementAccess(ApplicationContext context) {
        var jdbcAccess = context.getBean(ToolManagementAccess.class);
        var database = context.getBean(AiR2dbcTestDatabase.class);
        var identities = new R2dbcRbacIdentityService(database.client(), database.transactions());
        var discoveryAccess = new R2dbcToolManagementAccess(new R2dbcToolUseAuthorization(
                database.client(), database.transactions(), identities, base.f.json, Clock.systemUTC()), Clock.systemUTC());
        return login -> {
            var jdbcSession = jdbcAccess.capture(login);
            var discoverySession = discoveryAccess.capture(login);
            return (scope, operation) -> jdbcSession.authorize(scope, operation).map(permit -> new ToolManagementAccess.Permit() {
                public TrustedActor actor() { return permit.actor(); }
                public ExecutionOwner owner() { return permit.owner(); }
                public ToolManagementAccess.Operation operation() { return permit.operation(); }
                public Set<String> executionScopes() { return permit.executionScopes(); }

                public void requireInCurrentTransaction(Set<String> required) {
                    permit.requireInCurrentTransaction(required);
                }

                @Override
                public Mono<Void> requireInReactiveTransaction(Set<String> required) {
                    return discoverySession.authorize(scope, operation).flatMap(current -> {
                        if (!current.actor().principal().equals(permit.actor().principal()) || !current.executionScopes().containsAll(required))
                            return Mono.error(new AccessDeniedException("Discovery permission changed"));
                        return Mono.empty();
                    });
                }
            });
        };
    }

    JsonNode post(ManagementHttpHarness client, String path, Map<String, ?> body, String key, int expectedStatus) {
        EntityExchangeResult<String> result = request(client, path, json.writeValueAsString(body), key);
        assertEquals(expectedStatus, result.getStatus().value(), result.getResponseBody());
        return json.readTree(result.getResponseBody()).get("data");
    }

    EntityExchangeResult<String> request(ManagementHttpHarness client, String path, String body, String key) {
        return requestAs(client, path, body, key, 1L, "alice");
    }

    EntityExchangeResult<String> requestAs(ManagementHttpHarness client, String path, String body, String key, long userId, String userName) {
        var created = database.scalar("SELECT create_time FROM arte_rbac_user WHERE id=?", LocalDateTime.class, userId);
        return client.execute("/ai/" + path, body, key, ManagementHttpHarness.login(userId, userName, created));
    }

    void publish(ManagementHttpHarness client) throws Exception {
        var refresh = post(client, "tool/refreshLocalCatalog", Map.of("scope", scope, "reason", "本机验收发现"), UUID.randomUUID().toString(), 200);
        assertTrue(refresh.get("nodeDiscoveryHealthy").asBoolean());
        assertEquals(manifest(), refresh.get("nodeChecksum").asString());
        var review = Map.of("examples", List.of(Map.of("input", Map.of("text", "A😀中"), "output", Map.of("codePoints", 3))),
                "riskEvidence", "仅处理本次文本；无文件、网络、模型或业务资源访问；固定本地免费策略", "minimumApproval", "NONE");
        var result = post(client, "tool/publishTool", Map.of("scope", scope, "tool", LocalTextTools.TOOL, "expectedVersion", "0",
                "reason", "本机验收显式发布", "review", review), "publish", 200);
        assertNotNull(result);
    }

    String prepare(ManagementHttpHarness client) throws Exception {
        return post(client, "tool/prepareDefaultBinding", Map.of("scope", scope, "tool", LocalTextTools.TOOL, "configuration", Map.of()),
                UUID.randomUUID().toString(), 200).get("bindingId").asString();
    }

    Map<String, Object> command(ManagementHttpHarness client, String binding, String text) throws Exception {
        var input = Map.of("bindingId", binding, "arguments", Map.of("text", text), "timeoutSeconds", 30);
        var preview = post(client, "tool/previewInvocation", Map.of("scope", scope, "input", input), null, 200);
        return Map.of("scope", scope, "input", input, "expectedPlanDigest", preview.get("planDigest").asString());
    }

    @Override
    public void close() throws Exception {
        clients.forEach(ManagementHttpHarness::close);
        if (base.f.mysql == null) database.execute("DROP ALL OBJECTS");
        Mono.from(ddl.close()).block(DB_WAIT);
        base.cleanup();
    }
}
