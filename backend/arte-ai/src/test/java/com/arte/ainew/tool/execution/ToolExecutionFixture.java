package com.arte.ainew.tool.execution;

import com.arte.ainew.api.execution.InvocationCoordinator;
import com.arte.ainew.application.execution.AdmissionInvocationCoordinator;
import com.arte.ainew.application.execution.DefaultInvocationCoordinator;
import com.arte.ainew.application.execution.GenerationDispatcher;
import com.arte.ainew.application.execution.InvocationDispatchWorker;
import com.arte.ainew.application.gateway.DefaultToolGateway;
import com.arte.ainew.application.tool.admission.ToolAdmissionService;
import com.arte.ainew.application.tool.binding.ToolBindingService;
import com.arte.ainew.application.tool.discovery.StaticToolDiscovery;
import com.arte.ainew.application.tool.discovery.StaticToolRegistry;
import com.arte.ainew.application.tool.execution.ToolDispatcher;
import com.arte.ainew.application.tool.release.StaticToolPublicationValidator;
import com.arte.ainew.application.tool.release.ToolReleaseService;
import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.common.execution.*;
import com.arte.ainew.config.NewAiExecutionProperties;
import com.arte.ainew.context.ExecutionRuntimeContext;
import com.arte.ainew.infrastructure.http.HttpHealthToolAdapter;
import com.arte.ainew.infrastructure.http.McpHealthToolAdapter;
import com.arte.ainew.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ainew.persistence.mybatis.*;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.OutboxMessage;
import com.arte.ainew.pojo.tool.*;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.adapter.BusinessToolAdapter;
import com.arte.ainew.spi.adapter.StaticToolDefinitionSource;
import com.arte.ainew.spi.auth.ToolAdmissionAccess;
import com.arte.ainew.spi.gateway.ToolGateway;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.ainew.spi.persistence.ExecutionStore;
import com.arte.ainew.spi.persistence.ToolAdmissionStore;
import com.arte.ainew.testing.TestAiConfiguration;
import com.arte.ainew.testing.TestControlCatalog;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.TrustedActor;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.arte.ainew.tool.discovery.LocalToolFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 隔离 H2 的真实受理／网关／Worker 链路；本地测试领域查询可控，权限事实不代表真实平台 RBAC。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 20:00 ✾
 */
final class ToolExecutionFixture implements AutoCloseable {

    final ExecutionOwner owner = new ExecutionOwner("tenant", "workspace", "subject");
    final Clock clock = Clock.systemUTC();
    final TrustedActor actor = new TrustedActor(new Principal("subject", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), clock.instant());
    final JacksonExecutionRecordCodec codec = new JacksonExecutionRecordCodec();
    final Scheduler io = Schedulers.newBoundedElastic(8, 128, "tool-admission-db-test");
    final Scheduler metadata = Schedulers.newBoundedElastic(2, 32, "tool-admission-metadata-test");
    final JdbcDataSource source = new JdbcDataSource();
    final Connection ddl;
    final JdbcTemplate jdbc;
    final MybatisToolCatalogStore catalog;
    final MybatisToolReleaseStore releases;
    final MybatisToolBindingStore bindings;
    final MybatisExecutionPersistence executions;
    final MybatisToolAdmissionStore store;
    final StaticToolDiscovery discovery;
    final StaticToolRegistry registry;
    final ToolReleaseService releaseService;
    final ToolBindingService bindingService;
    final ToolAdmissionService service;
    final MybatisPayloadPersistence payloads;
    final ToolGateway gateway;
    final ToolDispatcher dispatcher;
    final NewAiExecutionProperties executionProperties = new NewAiExecutionProperties(true, false, 4,
            Duration.ofMillis(100), Duration.ofSeconds(3), Duration.ofSeconds(3), Duration.ofDays(1));
    final Scheduler toolIo = Schedulers.newBoundedElastic(4, 32, "tool-business-test");
    final Scheduler timer = Schedulers.newSingle("tool-worker-test");
    final AtomicInteger invocations = new AtomicInteger();
    final AtomicBoolean executionAllowed = new AtomicBoolean(true);
    final AtomicReference<LocalToolCall> invoked = new AtomicReference<>();
    Function<LocalToolCall, Mono<ToolResult>> operation = call -> Mono.just(success(call));
    final Fixture v1, v2;
    final ToolExecutionPolicy limits;
    ToolBindingDefinition binding;
    final AtomicInteger authorizations = new AtomicInteger(), guards = new AtomicInteger(), wakeups = new AtomicInteger();
    Consumer<ExecutionContext> authorizationHook = ignored -> {
    };
    Consumer<ToolExecutionSnapshot> commitHook = ignored -> {
    };
    Function<ExecutionAuthorization, ExecutionAuthorization> permissions = value -> value;

    com.arte.ainew.application.tool.billing.ToolBillingService billing;
    private final ToolPrice paidPrice;
    final ToolAdmissionAccess access = new ToolAdmissionAccess() {
        public Mono<Permit> authorizeFreeReadOnly(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
            if (binding.tool().tool().price() != null) return Mono.error(new AccessDeniedException("Not free"));
            return ToolExecutionFixture.this.authorize(input, context, binding);
        }

        public Mono<Permit> authorizeCharged(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
            if (binding.tool().tool().price() == null || input.budgetRef() == null)
                return Mono.error(new AccessDeniedException("Not paid"));
            return ToolExecutionFixture.this.authorize(input, context, binding);
        }
    };

    private Mono<ToolAdmissionAccess.Permit> authorize(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution plan) {
        return Mono.defer(() -> {
            authorizations.incrementAndGet();
            if (!jdbc.queryForObject("SELECT enabled FROM tool_test_permission WHERE subject_id='subject'", Boolean.class))
                return Mono.error(new AccessDeniedException("Test current qualification denied"));
            authorizationHook.accept(context);
            var current = permissions.apply(context.authorization());
            return Mono.just(new ToolAdmissionAccess.Permit() {
                public ExecutionAuthorization authorization() {
                    return current;
                }

                public void requireInCurrentTransaction(ToolExecutionSnapshot actual) {
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                    assertTrue(TransactionSynchronizationManager.hasResource(source));
                    guards.incrementAndGet();
                    if (!jdbc.queryForObject("SELECT enabled FROM tool_test_permission WHERE subject_id='subject' FOR UPDATE", Boolean.class))
                        throw new AccessDeniedException("Test permission revoked before commit");
                    if (!actual.binding().owner().equals(ExecutionOwners.from(context))
                            || !current.scopes().containsAll(actual.binding().tool().tool().risk().requiredScopes()))
                        throw new AccessDeniedException("Test actual snapshot qualification denied");
                    commitHook.accept(actual);
                }
            });
        });
    }

    private static StaticToolRegistry.Registration remoteRegistration(com.arte.ainew.spi.adapter.RemoteToolAdapter tool) {
        return tool instanceof McpHealthToolAdapter mcp ? mcp.registration() : ((HttpHealthToolAdapter) tool).registration();
    }

    private static void remoteFree(com.arte.ainew.spi.adapter.RemoteToolAdapter tool, ToolAdmissionInput input, ToolBindingResolution binding) {
        if (tool instanceof McpHealthToolAdapter mcp) mcp.requireFree(input, binding);
        else ((HttpHealthToolAdapter) tool).requireFree(input, binding);
    }

    ToolExecutionFixture() throws Exception {
        this(new ToolExecutionPolicy(Duration.ofSeconds(30), 3, Duration.ZERO, 1024, 4096, ToolExecutionPolicy.ApprovalMode.NONE),
                new ToolRiskProfile(CapabilityDescriptor.SideEffect.READ_ONLY, false, ToolRiskProfile.Idempotency.NONE, Set.of("resource:read"), Set.of()));
    }

    ToolExecutionFixture(ToolExecutionPolicy policy, ToolRiskProfile risk) throws Exception {
        this(policy, risk, new ToolExecutionPolicy(Duration.ofSeconds(30), 10, Duration.ZERO, 100_000, 100_000, ToolExecutionPolicy.ApprovalMode.NONE));
    }

    ToolExecutionFixture(ToolExecutionPolicy policy, ToolRiskProfile risk, ToolExecutionPolicy limits) throws Exception {
        this(policy, risk, limits, null);
    }

    ToolExecutionFixture(com.arte.ainew.spi.adapter.RemoteToolAdapter remote) throws Exception {
        this(remote.revision().tool().defaultPolicy(), remote.revision().tool().risk(),
                new ToolExecutionPolicy(Duration.ofSeconds(120), 10, Duration.ZERO, 100_000, 100_000, ToolExecutionPolicy.ApprovalMode.NONE), remote);
    }

    ToolExecutionFixture(ToolExecutionPolicy policy, ToolRiskProfile risk, ToolExecutionPolicy limits,
                         com.arte.ainew.spi.adapter.RemoteToolAdapter remote) throws Exception {
        this(policy, risk, limits, remote, null);
    }

    ToolExecutionFixture(ToolPrice price) throws Exception {
        this(new ToolExecutionPolicy(Duration.ofSeconds(30), 1, Duration.ZERO, 1024, 4096, ToolExecutionPolicy.ApprovalMode.NONE),
                new ToolRiskProfile(CapabilityDescriptor.SideEffect.READ_ONLY, false, ToolRiskProfile.Idempotency.NONE, Set.of("resource:read"), Set.of()),
                new ToolExecutionPolicy(Duration.ofSeconds(120), 10, Duration.ZERO, 100_000, 100_000, ToolExecutionPolicy.ApprovalMode.NONE), null, price);
    }

    ToolExecutionFixture(ToolExecutionPolicy policy, ToolRiskProfile risk, ToolExecutionPolicy limits, com.arte.ainew.spi.adapter.RemoteToolAdapter remote, ToolPrice price) throws Exception {
        paidPrice = price;
        this.limits = limits;
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        ddl = source.getConnection();
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-new-ddl-mysql.sql")).populate(ddl);
        jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP TABLE arte_ai_tool_execution_snapshot");
        new ResourceDatabasePopulator(new ClassPathResource("arte-ai-tool-admission-migration.sql")).populate(ddl);
        jdbc.execute("CREATE TABLE tool_test_permission(subject_id VARCHAR(32) PRIMARY KEY, enabled BOOLEAN NOT NULL)");
        jdbc.update("INSERT INTO tool_test_permission VALUES('subject',true)");
        catalog = new MybatisToolCatalogStore(source, codec, io, clock);
        releases = new MybatisToolReleaseStore(source, codec, io, clock);
        bindings = new MybatisToolBindingStore(source, codec, io, clock, limits, catalog, releases);
        executions = new MybatisExecutionPersistence(source, codec, io, wakeups::incrementAndGet, wakeups::incrementAndGet);
        if (paidPrice != null) {
            var limit = new com.arte.ainew.pojo.budget.Money(new java.math.BigDecimal("10"), paidPrice.perCall().currency());
            var properties = new TestAiConfiguration(false, "test", "release", null, null,
                    List.of(new ControlConfiguration.Grant("alice", "subject", ExecutionPrincipal.Kind.USER, "tenant", "workspace", "grant", true,
                            Set.of("ai:invoke", "resource:read", "ai:read", "ai:budget:admin", "ai:conversation"), Set.of(), Set.of("tool-wallet"))), List.of(), List.of(), List.of(),
                    List.of(new ControlConfiguration.Rate(paidPrice.rate(), null, null, paidPrice.perCall())),
                    List.of(new ControlConfiguration.Budget("tool-wallet", owner, limit, paidPrice.rate())));
            var authorization = com.arte.ainew.testing.TestAuthorizations.create(new com.arte.ainew.testing.TestAuthorizationResolver(properties), properties, clock);
            billing = new com.arte.ainew.application.tool.billing.ToolBillingService(authorization, new TestControlCatalog(properties, authorization, clock).readAdapter(), new TestControlCatalog(properties, authorization, clock).readAdapter(), executions, executions, executions);
            executions.createAccount(new com.arte.ainew.pojo.budget.BudgetCommands.Account("tool-wallet", owner, limit,
                    new com.arte.ainew.pojo.budget.Money(java.math.BigDecimal.ZERO, limit.currency()), new com.arte.ainew.pojo.budget.Money(java.math.BigDecimal.ZERO, limit.currency()), paidPrice.rate(), 0)).block(Duration.ofSeconds(10));
        }
        store = new MybatisToolAdmissionStore(source, codec, io, executions, bindings, catalog);
        v1 = tool("v1", policy, risk);
        v2 = tool("v2", policy, risk);
        var definitions = new StaticToolDefinitionSource.Definitions(List.of(v1.schema()), List.of(v1.revision(), v2.revision()));
        var registrations = new java.util.ArrayList<StaticToolRegistry.Registration>();
        // 本地测试契约不声明远端 origin；远端测试分别登记真实 HTTP／MCP 适配器。
        if (remote == null)
            registrations.add(new StaticToolRegistry.Registration(v1.provider(), () -> Mono.just(definitions),
                    Map.of(v1.adapterRef(), implementation(v1), v2.adapterRef(), implementation(v2))));
        else registrations.add(remoteRegistration(remote));
        registry = new StaticToolRegistry(registrations);
        discovery = new StaticToolDiscovery(registry, catalog, new ToolSchemaValidator(), metadata, clock, Duration.ofSeconds(2));
        assertTrue(discovery.refresh().block(Duration.ofSeconds(10)).state().discoveryHealthy());
        var validator = new StaticToolPublicationValidator(discovery, registry, new ToolSchemaValidator(), metadata, clock, Duration.ofSeconds(2));
        releaseService = new ToolReleaseService(releases, validator);
        bindingService = new ToolBindingService(bindings, discovery, registry, metadata, Duration.ofSeconds(2));
        if (remote == null) {
            publish(v1, null);
            binding = createBinding("binding", ToolBindingSettings.VersionPolicy.FOLLOW_COMPATIBLE);
        } else {
            var review = new ToolReleaseCommand.Review(List.of(new ToolReleaseCommand.Example(object(), object("status", text("UP")))),
                    "reviewed anonymous read-only GET; no fees or business arguments", null, ToolExecutionPolicy.ApprovalMode.NONE, null, null);
            var receipt = releaseService.execute(actor, new ToolReleaseCommand(remote.revision().tool().definition(), ToolReleaseCommand.Action.PUBLISH,
                    0, "publish-http", "review", review, null)).block(Duration.ofSeconds(10));
            assertEquals(ToolReleaseReceipt.Rejection.NONE, receipt.value().rejection());
            var settings = new ToolBindingSettings(remote.revision().tool().definition(), ToolBindingSettings.VersionPolicy.PINNED,
                    "HTTP health", true, object(), Map.of(), null, null);
            binding = bindings.execute(actor, owner, new ToolBindingCommand(ToolBindingCommand.Action.SAVE, null, 0, "create-http", "create",
                    settings, null, null, false)).block(Duration.ofSeconds(10)).value().result().value();
            commitHook = snapshot -> remoteFree(remote, snapshot.input(), snapshot.binding());
        }
        service = service(store, access, clock);
        payloads = new MybatisPayloadPersistence(source, codec, io);
        gateway = new DefaultToolGateway(bindingService, catalog, registry, new com.arte.ainew.spi.auth.ToolExecutionAccess() {
            public Mono<ExecutionAuthorization> authorize(LocalToolCall call) {
                return executionAllowed.get() ? Mono.just(call.call().runtime().execution().authorization()) : Mono.error(new AccessDeniedException("Test execution denied"));
            }

            public Mono<ExecutionAuthorization> authorizeCharged(ToolExecutionCall call) {
                return executionAllowed.get() && paidPrice != null ? Mono.just(call.call().runtime().execution().authorization()) : Mono.error(new AccessDeniedException("Paid denied"));
            }
            public Mono<ExecutionAuthorization> authorizeRemote(RemoteToolCall call) {
                if (!executionAllowed.get() || remote == null)
                    return Mono.error(new AccessDeniedException("Remote execution denied"));
                remoteFree(remote, new ToolAdmissionInput(call.binding().definition().id(), call.call().request().input().arguments(), null, null, null), call.binding());
                return Mono.just(call.call().runtime().execution().authorization());
            }
        }, new ToolSchemaValidator(), codec, toolIo, clock);
        dispatcher = dispatcher(executions, payloads, gateway);
    }

    private BusinessToolAdapter implementation(Fixture fixture) {
        return new com.arte.ainew.spi.adapter.PaidToolAdapter() {
            public ToolDefinitionRevision revision() {
                return fixture.revision();
            }

            public void requireCharge(ToolAdmissionInput input, ExecutionContext context, ToolBindingResolution binding) {
                if (paidPrice == null || !binding.tool().equals(fixture.revision()) || input.budgetRef() == null)
                    throw new AccessDeniedException("Unreviewed price");
            }
            public CapabilityDescriptor capability() {
                return fixture.revision().tool().discoveredCapability();
            }

            public Mono<ToolResult> invoke(GatewayCall<ToolInvocation> call) {
                throw new AssertionError("Fixed local configuration required");
            }

            public Mono<ToolResult> invoke(LocalToolCall call) {
                invocations.incrementAndGet();
                invoked.set(call);
                return operation.apply(call);
            }
        };
    }

    static ToolResult success(LocalToolCall call) {
        return new ToolResult(call.call().request().input().callId(), ToolResult.Outcome.SUCCEEDED, object("text", text("result")),
                List.of(), List.of(), ExecutionError.SideEffect.NONE, null);
    }

    ToolDispatcher dispatcher(ExecutionStore storage, ExecutionResultStore results, ToolGateway gateway) {
        return new ToolDispatcher(storage, executions, executions, store, bindingService, access, gateway, results, codec, metadata, clock,
                executionProperties.attemptLease()).paid(billing);
    }

    InvocationCoordinator coordinator(ToolDispatcher tools) {
        var properties = new TestAiConfiguration(false, "appDataSource", "release", null, null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        var authorization = com.arte.ainew.testing.TestAuthorizations.create((name, tenant, workspace, scopes) -> {
            throw new AssertionError("No generation authorization for TOOL");
        }, properties, clock);
        var catalog = new TestControlCatalog(properties, authorization, clock);
        var admission = new AdmissionInvocationCoordinator(authorization, catalog, catalog, executions, payloads, executions, properties.deployment(), clock, catalog.policyProvider(), catalog.admissionGuard(), catalog.readAdapter(), catalog.readAdapter());
        GenerationDispatcher generation = tools == null ? new GenerationDispatcher(authorization, catalog, catalog, catalog.readAdapter(), catalog.policyProvider(), catalog.admissionGuard(), executions, executions, executions, payloads, payloads, executions, call -> {
            throw new AssertionError("TOOL cannot invoke a model");
        }, properties.deployment(), executionProperties, clock, null) : null;
        return new DefaultInvocationCoordinator(admission, generation, executions, tools);
    }

    InvocationDispatchWorker worker(ToolDispatcher tools) {
        return new InvocationDispatchWorker(executions, executions, coordinator(tools), executionProperties, timer);
    }

    void submit(String id) {
        service.submit(input(), context(id, id)).block(Duration.ofSeconds(10));
    }

    Invocation invocation(String id) {
        return executions.find(owner, id).block(Duration.ofSeconds(10));
    }

    OutboxMessage claim(String worker) {
        return executions.claim(OutboxMessage.Kind.DISPATCH, worker, Duration.ofSeconds(3), 1).block(Duration.ofSeconds(10)).getFirst();
    }

    ExecutionRuntimeContext runtime(String id) {
        return ExecutionRuntimeContext.start(invocation(id).request().context());
    }

    Attempt attempt(String id) {
        var invocation = invocation(id);
        return executions.findAttempt(owner, id, invocation.activeAttemptId()).block(Duration.ofSeconds(10));
    }

    void expireAttempt(String id) {
        var value = attempt(id);
        var expired = new Attempt(value.attemptId(), value.invocationId(), value.attemptNumber(), value.workerId(), value.fencingToken(),
                value.createdAt().plusMillis(1), value.version(), value.state(), value.dispatch(), value.remoteRequestId(), value.budgetReservationId(),
                value.usage(), value.error(), value.createdAt(), value.updatedAt());
        jdbc.update("UPDATE arte_ai_attempt SET workspace_snapshot=? WHERE id_key=?", codec.encode(expired), CanonicalJson.key(value.attemptId()));
        // 过期夹具必须等真实时钟越过租约；相邻事务可能仍在 createdAt 的同一毫秒。
        long waitUntil = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (clock.instant().isBefore(expired.leaseExpiresAt()) || jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)", java.sql.Timestamp.class)
                .toInstant().toEpochMilli() < expired.leaseExpiresAt().toEpochMilli()) {
            if (System.nanoTime() >= waitUntil) throw new AssertionError("Fixture clock did not reach lease expiry");
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
        }
    }

    private Fixture tool(String version, ToolExecutionPolicy policy, ToolRiskProfile risk) {
        var base = fixture("text", version);
        var old = base.revision().tool();
        var tool = new ToolDefinition(old.definition(), old.providerId(), old.title(), old.description(), old.tags(), old.capability(),
                old.inputSchema(), old.outputSchema(), old.configurationSchema(), old.defaultConfiguration(), old.capabilities(), risk, policy, "0".repeat(64), paidPrice);
        return new Fixture(base.provider(), base.schema(), new ToolDefinitionRevision(withTitle(tool, tool.title()), base.provider().definition(), base.revision().target()), base.adapterRef());
    }

    void publish(Fixture fixture, Fixture predecessor) {
        var risk = fixture.revision().tool().risk();
        var review = new ToolReleaseCommand.Review(List.of(new ToolReleaseCommand.Example(object(), object())), "review",
                risk.idempotency() == ToolRiskProfile.Idempotency.NONE ? null : "test fixture stable domain operation key",
                fixture.revision().tool().defaultPolicy().approvalMode(), predecessor == null ? null : predecessor.revision().tool().definition(),
                predecessor == null ? null : "compatible");
        var outcome = releaseService.execute(actor, new ToolReleaseCommand(fixture.revision().tool().definition(), ToolReleaseCommand.Action.PUBLISH,
                0, "publish-" + fixture.revision().tool().definition().version(), "review", review, null)).block(Duration.ofSeconds(10));
        assertEquals(ToolReleaseReceipt.Rejection.NONE, outcome.value().rejection());
    }

    ToolBindingDefinition createBinding(String key, ToolBindingSettings.VersionPolicy policy) {
        var settings = new ToolBindingSettings(v1.revision().tool().definition(), policy, key, true, object(), Map.of(), null, null);
        return bindings.execute(actor, owner, new ToolBindingCommand(ToolBindingCommand.Action.SAVE, null, 0, key, "create", settings,
                null, null, false)).block(Duration.ofSeconds(10)).value().result().value();
    }

    ExecutionContext context(String id, String key) {
        return new ExecutionContext(id, "trace-" + id, new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), "alice", ExecutionPrincipal.Kind.USER),
                owner.tenantId(), owner.workspaceId(), Set.of("ai:invoke", "resource:read"), "grant-" + id),
                clock.instant().plusSeconds(30), null, null, "release", key);
    }

    ToolAdmissionInput input() {
        return new ToolAdmissionInput(binding.bindingId(), object(), null, null, null, paidPrice == null ? null : "tool-wallet");
    }

    ToolAdmissionService service(ToolAdmissionStore storage, ToolAdmissionAccess authorization, Clock current) {
        return new ToolAdmissionService(bindingService, catalog, storage, authorization, new ToolSchemaValidator(), limits, metadata, current).paid(billing);
    }

    void disable() {
        binding = bindings.execute(actor, owner, new ToolBindingCommand(ToolBindingCommand.Action.SET_ENABLED, binding.bindingId(), binding.version(),
                "disable-" + binding.version(), "stop", null, false, null, false)).block(Duration.ofSeconds(10)).value().result().value();
    }

    void changeConfiguration() {
        var settings = new ToolBindingSettings(v1.revision().tool().definition(), ToolBindingSettings.VersionPolicy.FOLLOW_COMPATIBLE,
                "updated", true, object("text", text("updated-config")), Map.of(), null, null);
        binding = bindings.execute(actor, owner, new ToolBindingCommand(ToolBindingCommand.Action.SAVE, binding.bindingId(), binding.version(),
                "update-" + binding.version(), "change", settings, null, null, false)).block(Duration.ofSeconds(10)).value().result().value();
    }

    int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Override
    public void close() throws Exception {
        timer.dispose();
        toolIo.dispose();
        metadata.dispose();
        io.dispose();
        jdbc.execute("DROP ALL OBJECTS");
        ddl.close();
    }
}
