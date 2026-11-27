package com.arte.ainew.tool.execution;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.context.ChatHistoryLoader;
import com.arte.ainew.application.context.TextContextService;
import com.arte.ainew.application.conversation.DefaultConversationService;
import com.arte.ainew.application.execution.*;
import com.arte.ainew.application.gateway.DefaultModelGateway;
import com.arte.ainew.application.tool.chat.*;
import com.arte.ainew.common.execution.*;
import com.arte.ainew.config.*;
import com.arte.ainew.infrastructure.http.ChatCompletionsSseProtocolAdapter;
import com.arte.ainew.infrastructure.http.GenerationJson;
import com.arte.ainew.infrastructure.http.HttpConnectionRuntime;
import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.infrastructure.provider.deepseek.DeepSeekGenerationProviderAdapter;
import com.arte.ainew.infrastructure.provider.qwen.QwenGenerationProviderAdapter;
import com.arte.ainew.persistence.mybatis.JdbcThinkingSnapshotStore;
import com.arte.ainew.persistence.mybatis.MybatisToolChatRunStore;
import com.arte.ainew.pojo.budget.BudgetCommands;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.Usage;
import com.arte.ainew.pojo.generation.*;
import com.arte.ainew.pojo.tool.*;
import com.arte.ainew.spi.adapter.GenerationRoute;
import com.arte.ainew.spi.auth.ToolApprovalAccess;
import com.arte.ainew.spi.auth.ToolChatAccess;
import com.arte.ainew.spi.auth.ToolManagementAccess;
import com.arte.ainew.spi.credential.ConnectionCredentialResolver;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.testing.TestAiConfiguration;
import com.arte.ainew.testing.TestAuthorizationResolver;
import com.arte.ainew.testing.TestControlCatalog;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.arte.ainew.tool.discovery.LocalToolFixtures.object;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用隔离 H2、Run／Invocation Worker 和本地业务网关。真实供应商测试需显式开启。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/20 22:00 ✾
 */
public class ToolChatLoopTest {

    static final Duration WAIT = Duration.ofSeconds(15);

    static DefinitionRef ref(String type, String id) {
        return new DefinitionRef(type, id, "v1");
    }

    static Money money(String value) {
        return new Money(new BigDecimal(value), Currency.getInstance("CNY"));
    }

    static final class Rig implements AutoCloseable {
        final ToolExecutionFixture f;
        final TestAiConfiguration properties;
        final AdmissionAuthorization authorization;
        final TestControlCatalog catalog;
        final DefaultConversationService conversations;
        final ChatHistoryLoader history;
        final ToolChatBudgetSelector budgets;
        final ToolChatAccess access;
        final ToolManagementAccess.Session session;
        final AtomicBoolean allowed = new AtomicBoolean(true);
        final AtomicInteger modelCalls = new AtomicInteger();
        final List<GenerationRequest> sent = new ArrayList<>();
        final ResolvedBinding model;
        final String conversation;
        final ExecutionContext context;
        final com.arte.ainew.api.execution.InvocationCoordinator invocationCoordinator;
        final InvocationDispatchWorker dispatch;
        final GenerationDispatcher generation;
        final com.arte.ainew.application.tool.execution.ToolDispatcher toolDispatcher;
        final ConnectionDefinition connection;
        final HttpConnectionRuntime liveHttp;
        final DefaultModelGateway liveGateway;
        final JdbcThinkingSnapshotStore thinkingStore;
        final com.arte.ainew.application.tool.admission.ToolAdmissionService toolAdmission;
        final com.arte.ainew.persistence.mybatis.MybatisToolApprovalStore approvals;
        MybatisToolChatRunStore runs;
        ToolChatService service;
        ModelGateway gateway;
        ToolChatCoordinator coordinator;
        boolean unknownModel;
        boolean finalFirst;
        boolean partialProposal;
        boolean repeatProposal;
        com.arte.ainew.spi.persistence.ProviderContinuationStore continuationStore;
        final List<List<ProviderContinuationRef>> sentContinuations = new ArrayList<>();
        boolean captureContinuation = true;
        int thinkingProposalRounds = 1;
        String reportedModel = "model";
        String reportedProvider = "provider";
        Usage providerUsage = new Usage(Usage.Basis.PROVIDER_REPORTED, 100L, 10L, 110L);
        int proposedCalls = 1;

        Rig() throws Exception {
            this(false);
        }

        Rig(boolean confirmation) throws Exception {
            this(confirmation, CapabilityDescriptor.SideEffect.READ_ONLY);
        }

        Rig(boolean confirmation, CapabilityDescriptor.SideEffect effect) throws Exception {
            this(confirmation, effect, true);
        }

        Rig(boolean confirmation, CapabilityDescriptor.SideEffect effect, boolean supportsTools) throws Exception {
            this(confirmation, effect, supportsTools, null);
        }

        Rig(boolean confirmation, CapabilityDescriptor.SideEffect effect, boolean supportsTools,
            com.arte.ainew.spi.adapter.RemoteToolAdapter remote) throws Exception {
            this(confirmation, effect, supportsTools, remote, null);
        }

        Rig(boolean confirmation, CapabilityDescriptor.SideEffect effect, boolean supportsTools, com.arte.ainew.spi.adapter.RemoteToolAdapter remote, ToolPrice paidPrice) throws Exception {
            this(confirmation, effect, supportsTools, remote, paidPrice, null);
        }

        Rig(boolean confirmation, CapabilityDescriptor.SideEffect effect, boolean supportsTools, com.arte.ainew.spi.adapter.RemoteToolAdapter remote,
            ToolPrice paidPrice, String liveModel) throws Exception {
            f = paidPrice != null ? new ToolExecutionFixture(paidPrice) : remote != null ? new ToolExecutionFixture(remote) : new ToolExecutionFixture(new ToolExecutionPolicy(Duration.ofSeconds(120), 1, Duration.ZERO, 4096, 4096,
                    confirmation ? ToolExecutionPolicy.ApprovalMode.REQUESTER_CONFIRMATION : ToolExecutionPolicy.ApprovalMode.NONE),
                    new ToolRiskProfile(effect, false, ToolRiskProfile.Idempotency.NONE, Set.of("ai:invoke"), Set.of()),
                    new ToolExecutionPolicy(Duration.ofSeconds(120), 10, Duration.ZERO, 100_000, 100_000, ToolExecutionPolicy.ApprovalMode.NONE));
            approvals = new com.arte.ainew.persistence.mybatis.MybatisToolApprovalStore(f.source, f.codec, f.io, f.executions, f.bindings);
            var approvalAccess = new ToolApprovalAccess() {
                public Mono<PlanPermit> authorizePlan(ToolExecutionSnapshot snapshot, ToolApproval.Plan plan, ExecutionContext requester) {
                    return Mono.just((actual, fixedPlan) -> {
                        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                        fixedPlan.requireMatches(actual);
                    });
                }

                public Mono<Permit> authorize(ToolApproval approval, ToolExecutionSnapshot snapshot, ExecutionContext actor, boolean deciding) {
                    return Mono.just((a, s) -> assertTrue(TransactionSynchronizationManager.isActualTransactionActive()));
                }
            };
            toolAdmission = new com.arte.ainew.application.tool.admission.ToolAdmissionService(f.bindingService, f.catalog, f.store, f.access,
                    new com.arte.ainew.application.tool.schema.ToolSchemaValidator(), f.limits, f.metadata, f.clock,
                    new com.arte.ainew.application.tool.approval.ToolApprovalPolicy(new NewAiToolApprovalProperties(confirmation, null, 0), approvalAccess, approvals));
            var scopes = Set.of("ai:invoke", "ai:read", "ai:conversation", "resource:read");
            var capability = new CapabilityDescriptor(ref("capability", "model"), CapabilityDescriptor.Kind.GENERATION, TestControlCatalog.INPUT_SCHEMA,
                    TestControlCatalog.OUTPUT_SCHEMA, supportsTools ? Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING,
                    CapabilityDescriptor.Feature.TOOL_CALLS, CapabilityDescriptor.Feature.THINKING)
                    : Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.STREAMING),
                    CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
            model = new ResolvedBinding(ref("binding", "model"), capability, ref("connection", "model"), liveModel == null ? "model" : liveModel, 32768L, ref("rate", "model"));
            boolean qwen4Max = QwenGenerationProviderAdapter.QWEN4_MAX.equals(liveModel);
            boolean qwen = qwen4Max || QwenGenerationProviderAdapter.MODEL.equals(liveModel);
            connection = new ConnectionDefinition(model.connection(), liveModel == null ? "provider" : qwen ? "qwen" : "deepseek",
                    liveModel == null ? ref("protocol", "http") : ChatCompletionsSseProtocolAdapter.DEFINITION,
                    qwen4Max ? QwenGenerationProviderAdapter.QWEN4_MAX_ENDPOINT : qwen ? QwenGenerationProviderAdapter.ENDPOINT
                            : URI.create(liveModel == null ? "https://example.invalid/v1" : "https://api.deepseek.com/v1"),
                    ref("secret", "test"),
                    ConnectionDefinition.State.ENABLED, Duration.ofSeconds(5), Duration.ofSeconds(120), liveModel == null ? 65536 : 1_048_576);
            properties = new TestAiConfiguration(true, "test", "release", null,
                    new NewAiProperties.Limits(65536, 1024, 65536, Duration.ofSeconds(120), Duration.ofMinutes(10)),
                    List.of(new ControlConfiguration.Grant("user", "subject", ExecutionPrincipal.Kind.USER, "tenant", "workspace", "grant", true, scopes, Set.of("model"), paidPrice == null ? Set.of("wallet") : Set.of("wallet", "tool-wallet"))),
                    List.of(capability), List.of(model), List.of(connection), paidPrice == null ? List.of(new ControlConfiguration.Rate(model.rate(), money("1"), money("2")))
                    : List.of(new ControlConfiguration.Rate(model.rate(), money("1"), money("2")), new ControlConfiguration.Rate(paidPrice.rate(), null, null, paidPrice.perCall())),
                    paidPrice == null ? List.of(new ControlConfiguration.Budget("wallet", f.owner, money("100"), model.rate()))
                            : List.of(new ControlConfiguration.Budget("wallet", f.owner, money("100"), model.rate()), new ControlConfiguration.Budget("tool-wallet", f.owner,
                            new Money(new BigDecimal("10"), paidPrice.perCall().currency()), paidPrice.rate())));
            var resolver = new TestAuthorizationResolver(properties);
            var currentResolver = new com.arte.ainew.spi.auth.ExecutionAuthorizationResolver() {
                public Mono<ExecutionAuthorization> resolve(String name, String tenant, String workspace, Set<String> required) {
                    return allowed.get() ? resolver.resolve(name, tenant, workspace, required) : Mono.error(new AccessDeniedException("revoked"));
                }

                public void requireInCurrentTransaction(ExecutionContext context) {
                    if (!allowed.get()) throw new AccessDeniedException("revoked");
                    resolver.requireInCurrentTransaction(context);
                }
            };
            authorization = com.arte.ainew.testing.TestAuthorizations.create(currentResolver, properties, f.clock,
                    properties.source(currentResolver), f.io, (invocation, current, operation) -> {
                        if (!allowed.get()) return Mono.error(new AccessDeniedException("revoked"));
                        return Mono.just(new com.arte.ainew.spi.auth.ToolInvocationAccess.Permit() {
                            public ExecutionAuthorization authorization() {
                                return current.authorization();
                            }

                            public void requireInCurrentTransaction() {
                                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                            }
                        });
                    });
            catalog = new TestControlCatalog(properties, authorization, f.clock);
            if (paidPrice != null) {
                f.billing = new com.arte.ainew.application.tool.billing.ToolBillingService(authorization, catalog.readAdapter(), catalog.readAdapter(), f.executions, f.executions, f.executions);
                f.service.paid(f.billing);
                toolAdmission.paid(f.billing);
            }
            var auth = new ExecutionAuthorization(new ExecutionPrincipal("subject", "user", ExecutionPrincipal.Kind.USER), "tenant", "workspace", scopes, "grant");
            context = new ExecutionContext("run", "root-trace", auth, Instant.now().plusSeconds(90), null, null, "release", "submit");
            conversations = new DefaultConversationService(f.executions, authorization, f.clock);
            var create = new ExecutionContext("conversation-create", "trace", auth, context.deadline(), null, null, "release", "create");
            conversation = conversations.create("chat", null, List.of(), create).block(WAIT).conversationId();
            runs = new MybatisToolChatRunStore(f.source, f.codec, f.io);
            history = new ChatHistoryLoader(conversations, authorization, f.executions, f.payloads, f.payloads, runs);
            budgets = new ToolChatBudgetSelector(runs, authorization, catalog.entitlementAdapter(), catalog.readAdapter(), catalog.readAdapter(), f.executions, f.bindingService, f.clock).paid(f.billing);
            f.executions.createAccount(new BudgetCommands.Account("wallet", f.owner, money("100"), money("0"), money("0"), model.rate(), 0)).block(WAIT);
            access = (current, cancelling) -> Mono.just(fixed -> {
                assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                assertTrue(TransactionSynchronizationManager.hasResource(f.source));
                if (!cancelling && !allowed.get()) throw new AccessDeniedException("revoked in transaction");
                assertEquals(f.owner, ExecutionOwners.from(fixed.context()));
            });
            session = (scope, operation) -> Mono.just(new ToolManagementAccess.Permit() {
                public com.arte.core.pojo.platform.TrustedActor actor() {
                    return f.actor;
                }

                public ExecutionOwner owner() {
                    return f.owner;
                }

                public ToolManagementAccess.Operation operation() {
                    return operation;
                }

                public Set<String> executionScopes() {
                    return scopes;
                }

                public void requireInCurrentTransaction(Set<String> required) {
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                }
            });
            var admission = new AdmissionInvocationCoordinator(authorization, catalog, catalog, f.executions, f.payloads, f.executions, properties.deployment(), f.clock, catalog.policyProvider(), catalog.admissionGuard(), catalog.readAdapter(), catalog.readAdapter());
            thinkingStore = new JdbcThinkingSnapshotStore(f.source, f.codec, reactor.core.scheduler.Schedulers.boundedElastic());
            if (liveModel == null) {
                liveHttp = null;
                liveGateway = null;
            } else {
                String key = System.getenv(qwen ? "ARTE_QWEN_TEST_KEY" : "ARTE_DEEPSEEK_API_KEY");
                assertTrue(key != null && !key.isBlank(), "Set the provider test credential in the environment");
                liveHttp = new HttpConnectionRuntime(catalog::resolveConnection, authorization,
                        (reference, current) -> Mono.just(new ConnectionCredentialResolver.BearerCredential(key)),
                        new HttpRuntimeOptions(2, 4, 4, Duration.ofSeconds(10), 65536), f.clock,
                        new HttpEgressPolicy(() -> List.of(URI.create("https://" + connection.endpoint().getHost()))));
                var json = GenerationJson.mapper(65536);
                var options = new ChatCompletionsSseOptions(65536, 65536, null);
                GenerationRoute<?, ?, ?> route = qwen
                        ? new GenerationRoute<>(new QwenGenerationProviderAdapter(json),
                        new ChatCompletionsSseProtocolAdapter<>(json, options), liveHttp)
                        : new GenerationRoute<>(new DeepSeekGenerationProviderAdapter(List.of(capability), json),
                        new ChatCompletionsSseProtocolAdapter<>(json, options), liveHttp);
                liveGateway = new DefaultModelGateway(catalog, catalog, catalog::resolveConnection, List.of(route),
                        f.clock, () -> continuationStore);
            }
            gateway = new ModelGateway() {
                public boolean supportsToolChat(ResolvedBinding binding, ConnectionDefinition connection) {
                    return liveGateway == null ? supportsTools : liveGateway.supportsToolChat(binding, connection);
                }
                public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call) {
                    return Flux.error(new AssertionError("Tool snapshot missing"));
                }

                public boolean supportsThinkingToolChat(ResolvedBinding binding, ConnectionDefinition connection, GenerationOptions options) {
                    return liveGateway == null ? supportsTools && continuationStore != null
                            : liveGateway.supportsThinkingToolChat(binding, connection, options);
                }

                public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools, List<ProviderContinuationRef> refs) {
                    if (liveGateway != null) return Flux.defer(() -> {
                        modelCalls.incrementAndGet();
                        sent.add(call.request().input());
                        sentContinuations.add(refs);
                        return liveGateway.generate(call, tools, refs);
                    });
                    var scope = com.arte.ainew.spi.persistence.ProviderContinuationStore.Scope.from(call, connection);
                    return continuationStore.load(scope, refs).flatMapMany(materials -> {
                        sentContinuations.add(refs);
                        return generate(call, tools);
                    });
                }

                public Flux<GenerationSignal> generate(GatewayCall<GenerationRequest> call, ToolSetSnapshot tools) {
                    return Flux.defer(() -> {
                        modelCalls.incrementAndGet();
                        sent.add(call.request().input());
                        if (liveGateway != null) return liveGateway.generate(call, tools);
                        if (unknownModel)
                            return Flux.just(new GenerationSignal.Failure(new ExecutionError("PROVIDER_FLOW_INTERRUPTED", ExecutionError.Phase.INVOCATION,
                                    false, ExecutionError.SideEffect.POSSIBLE, ExecutionError.Certainty.UNKNOWN, "trace"), Usage.unknown(), null));
                        boolean thinking = call.request().input().options().thinkingEffort() != null;
                        boolean proposal = !finalFirst && (thinking ? modelCalls.get() <= thinkingProposalRounds
                                : repeatProposal || call.request().input().messages().stream().noneMatch(m -> m.role() == ChatMessage.Role.TOOL));
                        var calls = new ArrayList<ToolCall>();
                        if (proposal) for (int i = 0; i < proposedCalls; i++)
                            calls.add(new ToolCall("call-" + (thinking ? (modelCalls.get() - 1) * proposedCalls + i : i),
                                    tools.entries().getFirst().binding().tool().tool().definition(), object()));
                        var output = new ChatMessage("answer-" + modelCalls.get(), ChatMessage.Role.ASSISTANT,
                                proposal ? List.of() : List.of(new ChatMessage.Text("completed")), calls, null);
                        var usage = providerUsage;
                        var result = new ModelResult("result-" + modelCalls.get(), new ModelResult.ModelIdentity(reportedProvider, reportedModel, null), List.of(output),
                                proposal ? ModelResult.FinishReason.TOOL_CALLS : ModelResult.FinishReason.STOP, !partialProposal, null, usage, List.of());
                        if (proposal && call.request().input().options().thinkingEffort() != null) {
                            if (!captureContinuation) return Flux.just(new GenerationSignal.Result(result));
                            var material = new ProviderContinuationMaterial(com.arte.ainew.serialization.CanonicalJson.digest(output),
                                    "{\"reasoning_content\":\"fixture\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            return Flux.just(new GenerationSignal.ThinkingText("Fixture reasoning before tool execution"),
                                    new GenerationSignal.ContinuationCaptured(material), new GenerationSignal.Result(result));
                        }
                        if (proposal)
                            return Flux.just(new GenerationSignal.Delta(new GenerationEvent.ToolCallDelta(0, "call-0", "tool_0", "{}")),
                                    new GenerationSignal.Result(result));
                        var answer = Flux.<GenerationSignal>just(new GenerationSignal.Delta(new GenerationEvent.TextDelta("completed")), new GenerationSignal.Result(result));
                        return thinking ? answer.startWith(new GenerationSignal.ThinkingText("Fixture reasoning before the final answer")) : answer;
                    });
                }
            };
            generation = new GenerationDispatcher(authorization, catalog, catalog, catalog.readAdapter(), catalog.policyProvider(), catalog.admissionGuard(), f.executions, f.executions, f.executions, f.payloads, f.payloads, f.executions, gateway, properties.deployment(), f.executionProperties, f.clock, null).toolChats(runs).thinkingSnapshots(thinkingStore);
            var gatewayTools = new com.arte.ainew.application.gateway.DefaultToolGateway(f.bindingService, f.catalog, f.registry,
                    call -> Mono.just(call.call().runtime().execution().authorization()), new com.arte.ainew.application.tool.schema.ToolSchemaValidator(),
                    f.codec, f.toolIo, f.clock, approvals::requireApproved);
            toolDispatcher = f.dispatcher(f.executions, f.payloads, remote == null && paidPrice == null ? gatewayTools : f.gateway).approvalDeadlines(approvals);
            invocationCoordinator = new DefaultInvocationCoordinator(admission, generation, f.executions, toolDispatcher);
            dispatch = new InvocationDispatchWorker(f.executions, f.executions, invocationCoordinator, f.executionProperties, f.timer);
            restart();
        }

        void restart() {
            restart(f.clock);
        }

        void restart(java.time.Clock continuationClock) {
            runs = new MybatisToolChatRunStore(f.source, f.codec, f.io);
            var selector = new ToolChatBudgetSelector(runs, authorization, catalog.entitlementAdapter(), catalog.readAdapter(), catalog.readAdapter(), f.executions, f.bindingService, f.clock).paid(f.billing);
            service = new ToolChatService(runs, conversations, f.executions, catalog.entitlementAdapter(), new TextContextService(authorization, catalog, f.payloads, properties.limits(), f.clock, history, catalog.policyProvider()), new ToolSetService(f.bindingService, f.catalog, f.metadata, Duration.ofSeconds(5)), selector, authorization, access, properties.deployment(), f.clock, () -> gateway, catalog.policyProvider(), catalog.admissionGuard());
            coordinator = new ToolChatCoordinator(runs, f.executions, f.payloads, invocationCoordinator, toolAdmission, selector, authorization, access, f.store, properties.deployment(), f.clock, Duration.ofMillis(100), new TestControlCatalog(properties, authorization, f.clock).policyProvider(), new TestControlCatalog(properties, authorization, f.clock).admissionGuard());
            if (continuationStore != null) {
                var continuations = new ToolChatContinuations(runs, f.executions, f.payloads, catalog.entitlementAdapter(), continuationStore,
                        authorization, continuationClock);
                generation.toolChats(runs).providerContinuations(continuationStore).toolChatContinuations(continuations);
                toolDispatcher.toolChatContinuations(continuations);
                coordinator.continuations(continuations);
                service.thinkingEnabled(true);
            }
        }

        void enableThinking() {
            var key = java.util.Base64.getEncoder().encodeToString(new byte[16]);
            continuationStore = new com.arte.ainew.persistence.mybatis.JdbcProviderContinuationStore(f.source, f.codec,
                    reactor.core.scheduler.Schedulers.boundedElastic(), new com.arte.ainew.config.NewAiContinuationProperties("fixture", java.util.Map.of("fixture", key)));
            restart();
        }

        ToolChatSubmission input() {
            return input("question", 3, 4, "1");
        }

        ToolChatSubmission input(String text, int rounds, int calls, String limit) {
            return new ToolChatSubmission(conversation, 0, text, model.definition(), model.capability().definition(), "wallet", 20000,
                    new GenerationOptions(liveGateway == null ? 128 : 512, null, null, List.of(), continuationStore == null ? null : "high"), List.of(f.binding.bindingId()),
                    new ToolChatRunSnapshot.Limits(Duration.ofSeconds(90), rounds, calls, 1), List.of(money(limit)), f.v1.revision().tool().price() == null ? java.util.Map.of() : java.util.Map.of(f.binding.bindingId(), "tool-wallet"));
        }

        void submit() {
            assertEquals(AcceptedExecution.Kind.RUN, service.submit(input(), session, context).block(WAIT).kind());
        }

        DefaultExecutionEventService thinkingReads() {
            return new DefaultExecutionEventService(authorization, f.executions, f.executions, f.payloads)
                    .thinkingSnapshots(thinkingStore, null, f.executions).thinkingRuns(runs);
        }

        String approveCurrentTool() {
            var id = run().checkpoint().children().getFirst();
            var approval = approvals.find(f.owner, id).block(WAIT);
            assertEquals(ToolApproval.State.PENDING, approval.state());
            var command = new ToolApprovalCommand(f.owner, id, approval.approvalId(), approval.version(), approval.subjectDigest(),
                    ToolApprovalCommand.Decision.APPROVE, "approve");
            assertTrue(approvals.decide(command, f.owner, (a, s) ->
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive())).block(WAIT).successful());
            return id;
        }

        ToolChatRun run() {
            return runs.find(f.owner, "run").block(WAIT);
        }

        void tick() {
            if (!run().state().terminal()) runs.wake(f.owner, "run").block(WAIT);
            var leases = runs.claim("test", 1, Duration.ofSeconds(30)).block(WAIT);
            for (var lease : leases) coordinator.process(lease).block(WAIT);
        }

        void dispatch() {
            dispatch.pollOnce().block(liveGateway == null ? WAIT : Duration.ofSeconds(40));
        }

        void until(java.util.function.Predicate<ToolChatRun> condition) {
            for (int i = 0; i < 20; i++) {
                if (condition.test(run())) return;
                tick();
                dispatch();
            }
            fail("Run did not reach expected checkpoint: " + run());
        }

        int count(String table) {
            return f.jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        }

        public void close() throws Exception {
            dispatch.stop();
            if (liveHttp != null) liveHttp.close();
            f.close();
        }
    }

    @Test
    public void linkedConversationRollsBackAndReplaysItsInitialization() throws Exception {
        try (var r = new Rig()) {
            var resources = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("arte-ai-chat-command-migration.sql"));
            resources.execute(r.f.source);
            var store = new com.arte.ainew.persistence.mybatis.JdbcChatCommandStore(r.f.source, r.f.codec, r.f.io);
            r.f.jdbc.execute("CREATE TABLE test_chat_link(conversation_id VARCHAR(64) PRIMARY KEY)");
            var settings = new com.arte.ainew.pojo.entry.ChatCommands.Settings(null, List.of());
            var current = new ExecutionContext("create", "trace", r.context.authorization(),
                    r.context.deadline(), null, null, "release", "linked-create");
            String digest = "e".repeat(64);
            var before = r.count("arte_ai_conversation");
            assertThrows(IllegalStateException.class, () -> r.conversations.createLinked("Draft chat", digest, current, conversation -> {
                store.initializeDefaults(conversation, settings);
                r.f.jdbc.update("INSERT INTO test_chat_link VALUES (?)", conversation.conversationId());
                throw new IllegalStateException("association failed");
            }).block(WAIT));
            assertEquals(before, r.count("arte_ai_conversation"));
            assertEquals(0, r.count("arte_ai_chat_defaults"));
            assertEquals(0, r.count("test_chat_link"));
            var created = r.conversations.createLinked("Draft chat", digest, current, conversation -> {
                store.initializeDefaults(conversation, settings);
                r.f.jdbc.update("INSERT INTO test_chat_link VALUES (?)", conversation.conversationId());
            }).block(WAIT);
            assertNotNull(created);
            assertEquals(1L, store.defaults(created).block(WAIT).version());
            assertEquals(created.conversationId(), r.conversations.linkedCreation(digest, current).block(WAIT).conversationId());
            assertEquals(created.conversationId(), r.conversations.createLinked("Draft chat", digest, current,
                    ignored -> fail("Replayed creation cannot reinitialize defaults or association")).block(WAIT).conversationId());
            assertEquals(1, r.count("test_chat_link"));
            assertThrows(com.arte.ainew.application.support.AdmissionException.class,
                    () -> r.conversations.linkedCreation("f".repeat(64), current).block(WAIT));
        }
    }

    @Test
    public void publicSendRunsAssistantAndToolInSameTurnAndKeepsOriginalReceipt() throws Exception {
        publicSendWithTool(CapabilityDescriptor.SideEffect.READ_ONLY);
    }

    @Test
    public void publicReadOnlyRefreshRejectsWriteToolsBeforeAdmission() throws Exception {
        publicSendWithTool(CapabilityDescriptor.SideEffect.RESOURCE_WRITE);
    }

    private void publicSendWithTool(CapabilityDescriptor.SideEffect effect) throws Exception {
        try (var r = new Rig(effect != CapabilityDescriptor.SideEffect.READ_ONLY, effect)) {
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("arte-ai-chat-command-migration.sql")).execute(r.f.source);
            var store = new com.arte.ainew.persistence.mybatis.JdbcChatCommandStore(r.f.source, r.f.codec, r.f.io);
            r.f.executions.withChatCommandGate(store);
            r.runs.withChatCommandGate(store);
            var profile = ref("chat-profile", "writer");
            var source = new com.arte.ainew.pojo.context.AssistantSource("writer", profile, null, 1, "a".repeat(64), "Writer", null);
            var assistants = new com.arte.ainew.spi.assistant.AssistantContextAccess() {
                public Mono<Prompt> resolve(ExecutionContext current, DefinitionRef actual) {
                    assertEquals(profile, actual);
                    return Mono.just(new Prompt(source, "Write concise answers."));
                }

                public void requireNewConversation(ExecutionContext current, DefinitionRef actual) {
                    assertEquals(profile, actual);
                }

                public void requireCurrent(ExecutionContext current, com.arte.ainew.pojo.context.ContextSnapshot snapshot) {
                    assertEquals(source, snapshot.assistant());
                    assertEquals(ChatMessage.Role.SYSTEM, snapshot.messages().getFirst().role());
                }

                public Mono<Void> requireEligible(ExecutionContext current, com.arte.ainew.pojo.context.ContextSnapshot snapshot) {
                    return Mono.fromRunnable(() -> requireCurrent(current, snapshot));
                }
            };
            var properties = r.properties.deployment();
            var contexts = new TextContextService(r.authorization, r.catalog, r.f.payloads, properties.limits(), r.f.clock,
                    r.history, r.catalog.policyProvider()).assistants(assistants);
            var guard = ((com.arte.ainew.infrastructure.control.ConfigurationAiAdmissionAuthorizationGuard) r.catalog.admissionGuard()).assistants(assistants);
            var sets = new ToolSetService(r.f.bindingService, r.f.catalog, r.f.metadata, Duration.ofSeconds(5));
            var toolChat = new ToolChatService(r.runs, r.conversations, r.f.executions, r.catalog.entitlementAdapter(), contexts, sets,
                    r.budgets, r.authorization, r.access, properties, r.f.clock, () -> r.gateway, r.catalog.policyProvider(), guard);
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("toolChat", toolChat);
            beans.addBean("sets", sets);
            beans.addBean("assistants", assistants);
            var chat = new com.arte.ainew.application.entry.DefaultChatService(r.authorization, r.conversations, r.catalog, contexts,
                    r.invocationCoordinator, r.f.clock, r.f.executions, r.f.executions, properties);
            var commands = new com.arte.ainew.application.entry.ChatCommandService(store, null, r.conversations, chat, r.invocationCoordinator,
                    beans.getBeanProvider(ToolChatService.class), beans.getBeanProvider(ToolSetService.class),
                    beans.getBeanProvider(com.arte.ainew.spi.assistant.AssistantContextAccess.class), r.authorization, guard,
                    r.catalog.entitlementAdapter(), r.catalog.readAdapter(), r.catalog.policyProvider(),
                    beans.getBeanProvider(ModelGateway.class), null, r.f.io, r.f.executions, r.f.clock,
                    properties.limits(), true);
            var input = r.input();
            var tool = r.f.bindingService.resolve(r.f.owner, r.f.binding.bindingId()).block(WAIT).value().definition();
            var intent = new com.arte.ainew.pojo.entry.ChatCommands.Intent(r.conversation, 0, 0, input.text(), input.binding(),
                    input.capability(), input.modelBudgetRef(), input.maxInputTokens(), input.generation(), 60,
                    new com.arte.ainew.pojo.entry.ChatCommands.Selection(com.arte.ainew.pojo.entry.ChatCommands.Mode.OVERRIDE, List.of(profile)),
                    new com.arte.ainew.pojo.entry.ChatCommands.Selection(com.arte.ainew.pojo.entry.ChatCommands.Mode.OVERRIDE, List.of(tool)),
                    input.limits(), input.budgetLimits(), input.toolBudgetRefs(), List.of(), null, null, true);
            if (effect != CapabilityDescriptor.SideEffect.READ_ONLY) {
                var error = assertThrows(com.arte.ainew.application.support.AdmissionException.class,
                        () -> commands.preflight(intent, r.session, r.context).block(WAIT));
                assertEquals(com.arte.core.enums.ResultCodeEnum.AI_TOOL_POLICY_DENIED, error.getResultCode());
                assertEquals(0, r.count("arte_ai_tool_chat_run"));
                assertEquals(0, r.count("arte_ai_turn"));
                return;
            }
            var preview = commands.preflight(intent, r.session, r.context).block(WAIT);
            assertEquals(AcceptedExecution.Kind.RUN, preview.kind());
            assertEquals(profile, preview.effective().assistant());
            assertEquals(0, r.count("arte_ai_tool_chat_run"));
            var accepted = commands.send(intent, preview.confirmation(), com.arte.ainew.pojo.entry.ChatCommands.Confirmation.ONCE,
                    "public-run", r.session, r.context).block(WAIT);
            assertEquals(com.arte.ainew.pojo.entry.ChatCommands.State.ACCEPTED, accepted.state(), accepted.toString());
            assertEquals(accepted, commands.continueSend(r.conversation, "public-run", r.session, r.context).block(WAIT));
            assertEquals(source, r.runs.snapshot(r.f.owner, accepted.executionId()).block(WAIT).initialContext().assistant());
            assertEquals(1, r.count("arte_ai_turn"));
            var coordinator = new ToolChatCoordinator(r.runs, r.f.executions, r.f.payloads, r.invocationCoordinator, r.toolAdmission,
                    r.budgets, r.authorization, r.access, r.f.store, properties, r.f.clock, Duration.ofMillis(100), r.catalog.policyProvider(), guard);
            for (int i = 0; i < 20 && !r.runs.find(r.f.owner, accepted.executionId()).block(WAIT).state().terminal(); i++) {
                r.runs.wake(r.f.owner, accepted.executionId()).block(WAIT);
                for (var lease : r.runs.claim("test", 1, Duration.ofSeconds(30)).block(WAIT))
                    coordinator.process(lease).block(WAIT);
                r.dispatch();
            }
            var run = r.runs.find(r.f.owner, accepted.executionId()).block(WAIT);
            assertEquals(ToolChatRun.State.SUCCEEDED, run.state(), run.toString());
            assertEquals(2, r.modelCalls.get());
            assertEquals(1, r.f.invocations.get());
            assertTrue(r.sent.stream().allMatch(request -> request.messages().getFirst().content()
                    .equals(List.of(new ChatMessage.Text("Write concise answers."))) && request.tools().size() == 1));
            var reader = new com.arte.ainew.application.entry.DefaultChatResultEvidenceService(r.conversations, r.authorization,
                    r.f.executions, r.f.payloads, r.runs);
            var query = new com.arte.ainew.api.entry.ChatResultEvidenceService.Query(r.conversation, accepted.turnId(),
                    com.arte.ainew.pojo.conversation.AnswerCandidate.run(accepted.executionId()));
            var answer = reader.find(query, r.context).block(WAIT);
            assertEquals(com.arte.ainew.api.entry.ChatResultEvidenceService.Adoption.TOOL_RESTRICTED, answer.adoption());
            assertEquals(1, answer.lineage().tools().size());
            var modelContext = r.runs.steps(r.f.owner, accepted.executionId()).block(WAIT).stream()
                    .filter(step -> step.roundIndex() == 1 && step.input() instanceof ToolChatStep.Model)
                    .map(step -> ((ToolChatStep.Model) step.input()).context()).findFirst().orElseThrow();
            assertEquals(answer.lineage().tools(), modelContext.lineage().tools());
            var version = r.conversations.find(r.conversation, r.context).block(WAIT).version();
            var history = r.history.load(new com.arte.ainew.pojo.context.ContextRequest.HistorySelection(r.conversation, version,
                    List.of(), 10), "model", r.context, com.arte.ainew.pojo.context.ContextRequest.HistoryMode.DEFAULT).block(WAIT);
            assertEquals(answer.lineage().tools(), history.lineage().tools());
            assertTrue(history.lineage().toolRestricted());

        }
    }

    @Test
    public void actualProviderModelMayDifferFromRequestNameAcrossToolLoopAndRecovery() throws Exception {
        try (var r = new Rig()) {
            r.reportedModel = "actual-provider-model";
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_TOOL);
            r.restart();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            assertEquals(2, r.modelCalls.get());
            assertEquals(1, r.f.invocations.get());
            var query = new com.arte.ainew.application.tool.chat.ToolChatQueryService(r.runs, r.conversations, r.authorization, r.f.executions, r.f.payloads);
            assertEquals("actual-provider-model", query.result("run", r.context).block(WAIT).result().value().model().modelId());
        }
        try (var r = new Rig()) {
            r.reportedModel = "actual-provider-model";
            r.finalFirst = true;
            r.submit();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state());
            assertEquals(0, r.f.invocations.get());
        }
    }

    @Test
    public void differentActualModelDoesNotAuthorizeADifferentProvider() throws Exception {
        try (var r = new Rig()) {
            r.reportedModel = "actual-provider-model";
            r.reportedProvider = "untrusted-provider";
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.PENDING_RECONCILIATION);
            assertEquals("CHILD_OUTCOME_UNKNOWN", r.run().error().code());
            assertEquals(0, r.f.invocations.get());
            assertEquals(0, r.run().toolSteps());
        }
    }

    @Test
    public void completeLoopRecoversOriginalIdentitiesAndProjectsOnlyFinalAnswer() throws Exception {
        try (var r = new Rig()) {
            r.submit();
            r.tick(); // 固定首轮计划，模拟受理子调用前崩溃。
            var id = r.run().checkpoint().children().getFirst();
            r.restart();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            assertEquals(2, r.modelCalls.get());
            assertEquals(1, r.f.invocations.get());
            assertEquals(3, r.count("arte_ai_invocation"));
            assertEquals(id, r.runs.steps(r.f.owner, "run").block(WAIT).stream().filter(s -> s.roundIndex() == 0 && s.input() instanceof ToolChatStep.Model).findFirst().orElseThrow().childExecutionId());
            assertEquals(2, r.count("arte_ai_tool_chat_budget_allocation"));
            var budget = r.runs.budgets(r.f.owner, "run").block(WAIT).getFirst();
            assertEquals(money("0"), budget.held());
            assertEquals(money("0.00024"), budget.charged());
            var second = r.sent.getLast();
            assertTrue(second.messages().stream().anyMatch(m -> m.role() == ChatMessage.Role.TOOL && "call-0".equals(m.toolCallId())));
            var link = r.runs.link(r.f.owner, "run").block(WAIT);
            assertNotNull(link.finalInvocationId());
            assertEquals("completed", ((ChatMessage.Text) r.history.load(new com.arte.ainew.pojo.context.ContextRequest.HistorySelection(r.conversation,
                    r.f.executions.findConversation(r.f.owner, r.conversation).block(WAIT).version(), List.of(), 10), "model", r.context).block(WAIT).messages().getLast().content().getFirst()).text());
        }
    }

    @Test
    public void replayAfterCompletionAndChangedIntent() throws Exception {
        try (var r = new Rig()) {
            r.finalFirst = true;
            r.submit();
            r.until(run -> run.state().terminal());
            var newer = new ExecutionContext("temporary", "new-trace", r.context.authorization(), Instant.now().plusSeconds(90), null, null, "release", "submit");
            assertEquals("run", r.service.submit(r.input(), r.session, newer).block(WAIT).executionId());
            assertThrows(com.arte.ainew.application.support.AdmissionException.class, () -> r.service.submit(r.input("changed", 3, 4, "1"), r.session, newer).block(WAIT));
            assertEquals(1, r.modelCalls.get());
            assertEquals(1, r.count("arte_ai_tool_chat_run"));
        }
    }

    @Test
    public void unknownModelStopsAllFurtherDispatchAndSurvivesRestart() throws Exception {
        try (var r = new Rig()) {
            r.unknownModel = true;
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.PENDING_RECONCILIATION);
            r.restart();
            for (int i = 0; i < 3; i++) r.tick();
            assertEquals(ToolChatRun.State.PENDING_RECONCILIATION, r.run().state());
            assertEquals(1, r.modelCalls.get());
            assertEquals(0, r.f.invocations.get());
            assertTrue(r.runs.budgets(r.f.owner, "run").block(WAIT).getFirst().held().amount().signum() > 0);
        }
    }

    @Test
    public void durableCancelBlocksNewChildAndPreservesUnknownHold() throws Exception {
        try (var r = new Rig()) {
            r.unknownModel = true;
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.PENDING_RECONCILIATION);
            var held = r.runs.budgets(r.f.owner, "run").block(WAIT).getFirst().held();
            r.service.cancel("run", "cancel", r.context).block(WAIT);
            r.restart();
            r.tick();
            assertEquals(ToolChatRun.State.CANCELLED, r.run().state());
            assertEquals(held, r.runs.budgets(r.f.owner, "run").block(WAIT).getFirst().held());
            assertEquals(1, r.modelCalls.get());
        }
        try (var r = new Rig()) {
            r.submit();
            r.tick();
            r.service.cancel("run", "cancel", r.context).block(WAIT);
            r.tick();
            r.dispatch();
            assertEquals(ToolChatRun.State.CANCELLED, r.run().state());
            assertEquals(0, r.count("arte_ai_invocation"));
        }
    }

    @Test
    public void runBudgetAndCallLimitsBlockFurtherWork() throws Exception {
        try (var r = new Rig()) {
            r.service.submit(r.input("question", 3, 4, "0.00001"), r.session, r.context).block(WAIT);
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.FAILED, r.run().state());
            assertEquals(0, r.modelCalls.get());
            assertEquals(0, r.f.invocations.get());
            assertEquals(0, r.count("arte_ai_reservation"));
        }
        try (var r = new Rig()) {
            r.service.submit(r.input("question", 1, 4, "1"), r.session, r.context).block(WAIT);
            r.until(run -> run.state().terminal());
            assertEquals("RUN_EXECUTION_LIMIT_EXCEEDED", r.run().error().code());
            assertEquals(0, r.f.invocations.get());
        }
    }

    @Test
    public void permissionRevokedWhileWaitingCancelsAcceptedChild() throws Exception {
        try (var r = new Rig()) {
            r.submit();
            r.tick();
            r.tick(); // 模型已受理但未派发。
            r.allowed.set(false);
            r.tick();
            assertEquals(ToolChatRun.State.FAILED, r.run().state());
            assertEquals("RUN_AUTHORIZATION_REVOKED", r.run().error().code());
            assertEquals(0, r.modelCalls.get());
            var child = r.runs.steps(r.f.owner, "run").block(WAIT).getFirst();
            assertTrue(r.f.executions.cancellationRequested(r.f.owner, child.childExecutionId()).block(WAIT));
        }
    }

    @Test
    public void confirmationWaitSurvivesRestartAndApprovalResumesSameTool() throws Exception {
        try (var r = new Rig(true)) {
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL);
            assertEquals(0, r.f.invocations.get());
            var step = r.runs.steps(r.f.owner, "run").block(WAIT).stream().filter(s -> s.input() instanceof ToolChatStep.Tool).findFirst().orElseThrow();
            var approval = r.approvals.find(r.f.owner, step.childExecutionId()).block(WAIT);
            assertEquals(ToolApproval.State.PENDING, approval.state());
            r.restart();
            r.tick();
            var command = new ToolApprovalCommand(r.f.owner, step.childExecutionId(), approval.approvalId(), approval.version(), approval.subjectDigest(),
                    ToolApprovalCommand.Decision.APPROVE, "approve");
            assertTrue(r.approvals.decide(command, r.f.owner, (a, s) -> assertTrue(TransactionSynchronizationManager.isActualTransactionActive())).block(WAIT).successful());
            // Run 仍展示审批等待时，已批准的原子调用也能由统一派发器取得资格。
            r.dispatch();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            assertEquals(1, r.f.invocations.get());
            assertEquals(3, r.count("arte_ai_invocation"));
        }
    }

    @Test
    public void deepSeekRestoresBothToolRoundsAndChargesEachModelOnceAcrossRestartBoundaries() throws Exception {
        try (var r = new Rig(true)) {
            r.enableThinking();
            r.thinkingProposalRounds = 2;
            r.submit();
            r.tick(); // 提交首个模型步骤。
            r.tick(); // 耐久受理模型子调用。
            r.dispatch(); // 落库材料并提交已完成终态，工具计划尚未提交。
            assertEquals(1, r.count("arte_ai_provider_continuation"));
            assertEquals(ToolChatRun.Phase.WAITING_MODEL, r.run().checkpoint().phase());
            r.restart();
            r.tick();
            assertEquals(ToolChatRun.Phase.WAITING_TOOLS, r.run().checkpoint().phase());
            var firstId = r.run().checkpoint().children().getFirst();
            assertNull(r.f.executions.find(r.f.owner, firstId).block(WAIT));
            r.restart();
            for (int round = 0; round < 2; round++) {
                int expected = round;
                r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL && run.checkpoint().roundIndex() == expected);
                r.restart();
                var approved = r.approveCurrentTool();
                if (round == 0) assertEquals(firstId, approved);
                assertEquals(round, r.f.invocations.get());
                r.restart();
                r.dispatch();
            }
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            assertEquals(2, r.f.invocations.get());
            assertEquals(List.of(0, 1, 2), r.sentContinuations.stream().map(List::size).toList());
            assertEquals(r.sentContinuations.get(1).getFirst(), r.sentContinuations.get(2).getFirst());
            assertEquals(List.of("call-0", "call-1"), r.sent.getLast().messages().stream()
                    .filter(message -> message.role() == ChatMessage.Role.TOOL).map(ChatMessage::toolCallId).toList());
            assertEquals(5, r.count("arte_ai_invocation"));
            assertEquals(3, r.count("arte_ai_settlement"));
        }
    }

    @Test
    public void runThinkingRestoresPreviousRoundsAndRechecksCurrentReadPermission() throws Exception {
        try (var r = new Rig(true)) {
            r.enableThinking();
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL);
            r.restart();
            var query = new ToolChatQueryService(r.runs, r.conversations, r.authorization, r.f.executions, r.f.payloads);
            var steps = query.statusView("run", r.context).block(WAIT).thinkingSteps();
            assertEquals(List.of(0), steps.stream().map(ToolChatQueryService.ThinkingStep::roundIndex).toList());
            var id = steps.getFirst().invocationId();
            var view = r.thinkingReads().thinking(id, r.context).block(WAIT);
            assertTrue(view.terminal());
            assertEquals("Fixture reasoning before tool execution", view.snapshot().blocks().getFirst().text());
            var withoutRun = new DefaultExecutionEventService(r.authorization, r.f.executions, r.f.executions, r.f.payloads)
                    .thinkingSnapshots(r.thinkingStore, null, r.f.executions);
            assertThrows(AccessDeniedException.class, () -> withoutRun.thinking(id, r.context).block(WAIT));
            r.allowed.set(false);
            assertThrows(AccessDeniedException.class, () -> r.thinkingReads().thinking(id, r.context).block(WAIT));
            r.allowed.set(true);
            r.approveCurrentTool();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state());
            assertEquals(List.of(0, 1), query.statusView("run", r.context).block(WAIT).thinkingSteps().stream()
                    .map(ToolChatQueryService.ThinkingStep::roundIndex).toList());
        }
    }

    @ParameterizedTest
    @EnabledIfEnvironmentVariable(named = "ARTE_QWEN_TEST_KEY", matches = ".+")
    @ValueSource(strings = {QwenGenerationProviderAdapter.MODEL, QwenGenerationProviderAdapter.QWEN4_MAX})
    public void liveQwenOrdinaryToolRunSurvivesApprovalAndWorkerRestart(String model) throws Exception {
        try (var r = new Rig(true, CapabilityDescriptor.SideEffect.READ_ONLY, true, null, null, model)) {
            r.f.operation = call -> Mono.just(new ToolResult(call.call().request().input().callId(), ToolResult.Outcome.SUCCEEDED,
                    object("text", com.arte.ainew.tool.discovery.LocalToolFixtures.text("VERIFIED_TOOL_RESULT")),
                    List.of(), List.of(), ExecutionError.SideEffect.NONE, null));
            String prompt = "You must first call tool_0 with an empty object exactly once. After you get the tool reply, "
                    + "return its text in your final answer. Do not call the tool again.";
            assertEquals(AcceptedExecution.Kind.RUN, r.service.submit(r.input(prompt, 2, 1, "1"), r.session, r.context).block(WAIT).kind());
            r.until(run -> run.state().terminal() || run.state() == ToolChatRun.State.WAITING_APPROVAL
                    || run.state() == ToolChatRun.State.PENDING_RECONCILIATION);
            assertEquals(ToolChatRun.State.WAITING_APPROVAL, r.run().state(), () -> {
                var child = r.f.executions.find(r.f.owner, r.run().checkpoint().children().getFirst()).block(WAIT);
                return "Child state: " + child.state() + ", error: " + child.error();
            });
            assertEquals(0, r.f.invocations.get());
            r.restart();
            r.approveCurrentTool();
            r.restart();
            r.dispatch();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            var query = new ToolChatQueryService(r.runs, r.conversations, r.authorization, r.f.executions, r.f.payloads);
            var answer = query.result("run", r.context).block(WAIT).result().value();
            assertEquals(model, answer.model().modelId());
            assertTrue(answer.outputs().stream().flatMap(message -> message.content().stream()).anyMatch(part ->
                    part instanceof ChatMessage.Text text && text.text().contains("VERIFIED_TOOL_RESULT")));
            assertEquals(1, r.f.invocations.get());
            assertEquals(2, r.modelCalls.get());
            assertEquals(2, r.count("arte_ai_settlement"));
            assertTrue(r.sent.get(1).messages().stream().anyMatch(message -> message.role() == ChatMessage.Role.TOOL));
            assertTrue(r.sentContinuations.isEmpty());
        }
    }

    @ParameterizedTest
    @EnabledIfEnvironmentVariable(named = "ARTE_R4_LIVE_MODELS", matches = "true")
    @ValueSource(strings = {"deepseek-flash", "deepseek-v4-pro"})
    public void liveDeepSeekThinkingRestartsAcrossTwoApprovedToolRounds(String model) throws Exception {
        try (var r = new Rig(true, CapabilityDescriptor.SideEffect.READ_ONLY, true, null, null, model)) {
            r.enableThinking();
            r.f.operation = call -> Mono.just(new ToolResult(call.call().request().input().callId(), ToolResult.Outcome.SUCCEEDED,
                    object("text", com.arte.ainew.tool.discovery.LocalToolFixtures.text(r.f.invocations.get() == 1 ? "STEP_ONE" : "STEP_TWO")),
                    List.of(), List.of(), ExecutionError.SideEffect.NONE, null));
            String prompt = "Use tool_0 with an empty object exactly twice, strictly in two successive rounds, one call per round. "
                    + "Before any answer call it once. If the tool output contains STEP_ONE, call tool_0 once more. "
                    + "If the latest tool output contains STEP_TWO, finish with the exact text VERIFIED_STEP_TWO. Output nothing else.";
            assertEquals(AcceptedExecution.Kind.RUN, r.service.submit(r.input(prompt, 3, 2, "1"), r.session, r.context).block(WAIT).kind());
            for (int index = 0; index < 2; index++) {
                int round = index;
                r.until(run -> run.state().terminal() || run.state() == ToolChatRun.State.PENDING_RECONCILIATION
                        || run.state() == ToolChatRun.State.WAITING_APPROVAL && run.checkpoint().roundIndex() == round);
                assertEquals(ToolChatRun.State.WAITING_APPROVAL, r.run().state(), () -> {
                    var failures = r.runs.steps(r.f.owner, "run").block(WAIT).stream()
                            .map(step -> r.f.executions.find(r.f.owner, step.childExecutionId()).block(WAIT))
                            .filter(java.util.Objects::nonNull).map(child -> child.error() == null ? "OK" : child.error().code()).toList();
                    return "Run failed: " + r.run().state() + " child codes=" + failures;
                });
                r.restart();
                r.approveCurrentTool();
                r.restart();
                r.dispatch();
            }
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            var query = new ToolChatQueryService(r.runs, r.conversations, r.authorization, r.f.executions, r.f.payloads);
            var answer = query.result("run", r.context).block(WAIT).result().value();
            assertTrue(answer.outputs().stream().flatMap(message -> message.content().stream()).anyMatch(part ->
                    part instanceof ChatMessage.Text text && text.text().contains("VERIFIED_STEP_TWO")));
            assertEquals(List.of(0, 1, 2), r.sentContinuations.stream().map(List::size).toList());
            var steps = query.statusView("run", r.context).block(WAIT).thinkingSteps();
            assertEquals(3, steps.size());
            int visible = 0;
            for (var step : steps) {
                var view = r.thinkingReads().thinking(step.invocationId(), r.context).block(WAIT);
                assertNotNull(view.snapshot());
                if (!view.snapshot().blocks().isEmpty()) visible++;
            }
            assertTrue(visible > 0);
            assertEquals(2, r.f.invocations.get());
            assertEquals(3, r.count("arte_ai_settlement"));
        }
    }

    @Test
    public void deepSeekMissingMaterialPreventsAnyToolPlanAndCorruptionAfterApprovalPreventsDispatch() throws Exception {
        try (var r = new Rig(true)) {
            r.enableThinking();
            r.captureContinuation = false;
            r.submit();
            r.until(run -> run.state().terminal());
            assertEquals("PROVIDER_CONTINUATION_MISSING", r.run().error().code());
            assertEquals(0, r.run().toolSteps());
            assertEquals(1, r.count("arte_ai_settlement"));
        }
        try (var r = new Rig(true)) {
            r.enableThinking();
            r.f.jdbc.execute("ALTER TABLE arte_ai_provider_continuation ADD CONSTRAINT reject_material CHECK (round_index < 0)");
            r.submit();
            r.until(run -> run.state().terminal());
            assertEquals("PROVIDER_CONTINUATION_STORAGE_UNAVAILABLE", r.run().error().code());
            assertEquals(0, r.run().toolSteps());
            assertEquals(1, r.count("arte_ai_settlement"));
        }
        try (var r = new Rig(true)) {
            r.enableThinking();
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL);
            r.approveCurrentTool();
            byte[] ciphertext = r.f.jdbc.queryForObject("SELECT ciphertext FROM arte_ai_provider_continuation", byte[].class);
            ciphertext[0] ^= 1;
            r.f.jdbc.update("UPDATE arte_ai_provider_continuation SET ciphertext=?", ciphertext);
            r.restart();
            r.dispatch();
            r.until(run -> run.state().terminal());
            assertEquals("INVALID_PROVIDER_CONTINUATION", r.run().error().code());
            assertEquals(0, r.f.invocations.get());
            assertEquals(1, r.modelCalls.get());
            assertEquals(1, r.count("arte_ai_settlement"));
        }
    }

    @Test
    public void deepSeekExpiredToolResultPreservesItsOriginalSuccessAndDoesNotRepeatIt() throws Exception {
        try (var r = new Rig()) {
            r.enableThinking();
            r.f.operation = call -> Mono.just(new ToolResult(call.call().request().input().callId(), ToolResult.Outcome.SUCCEEDED,
                    object("text", com.arte.ainew.tool.discovery.LocalToolFixtures.text("expired")), List.of(), List.of(),
                    ExecutionError.SideEffect.NONE, null, null, Instant.now().minusSeconds(1)));
            r.submit();
            r.until(run -> run.state().terminal());
            assertEquals("TOOL_RESULT_EXPIRED", r.run().error().code());
            assertEquals(1, r.f.invocations.get());
            assertEquals(1, r.modelCalls.get());
            var child = r.runs.steps(r.f.owner, "run").block(WAIT).stream().filter(step -> step.input() instanceof ToolChatStep.Tool).findFirst().orElseThrow();
            assertEquals(Invocation.State.SUCCEEDED, r.f.executions.find(r.f.owner, child.childExecutionId()).block(WAIT).state());
        }
    }

    @Test
    public void deepSeekApprovalExpiryAndRunStopOrRevocationNeverExecuteTheApprovedTool() throws Exception {
        for (var interrupted : List.of("expired", "stopped", "revoked")) {
            try (var r = new Rig(true)) {
                r.enableThinking();
                r.submit();
                r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL);
                var id = r.approveCurrentTool();
                if (interrupted.equals("stopped")) r.service.cancel("run", "stop", r.context).block(WAIT);
                if (interrupted.equals("revoked")) r.allowed.set(false);
                if (interrupted.equals("expired")) {
                    var approved = r.approvals.find(r.f.owner, id).block(WAIT);
                    var expires = approved.decidedAt().plusMillis(1);
                    var plan = new ToolApproval.Plan(approved.plan().mode(), approved.plan().approverSubjectIds(), expires, approved.plan().executionMargin());
                    var child = r.f.store.snapshot(r.f.owner, id).block(WAIT);
                    var earlier = new ToolApproval(approved.approvalId(), id, approved.owner(), plan, ToolApproval.digest(child, plan),
                            approved.state(), approved.version(), approved.decidedBy(), approved.createdAt(), approved.decidedAt());
                    var json = r.f.codec.encode(earlier);
                    r.f.jdbc.update("UPDATE arte_ai_tool_approval SET expires_at=?,payload_digest=?,snapshot=? WHERE invocation_key=?",
                            expires.toEpochMilli(), com.arte.ainew.serialization.CanonicalJson.sha256(json), json,
                            com.arte.ainew.serialization.CanonicalJson.key(id));
                }
                r.restart();
                if (interrupted.equals("expired")) r.dispatch();
                r.until(run -> run.state().terminal());
                assertEquals(0, r.f.invocations.get(), interrupted);
                assertEquals(1, r.count("arte_ai_settlement"), interrupted);
                switch (interrupted) {
                    case "stopped" -> assertEquals(ToolChatRun.State.CANCELLED, r.run().state());
                    case "expired" -> assertEquals("TOOL_APPROVAL_EXPIRED", r.run().error().code());
                    case "revoked" -> assertEquals("RUN_AUTHORIZATION_REVOKED", r.run().error().code());
                    default -> fail(interrupted);
                }
            }
        }
    }

    @Test
    public void deepSeekChecksEarlierToolResultsAfterApprovalWait() throws Exception {
        try (var r = new Rig(true)) {
            r.enableThinking();
            r.thinkingProposalRounds = 2;
            var expires = Instant.now().plusSeconds(30);
            r.f.operation = call -> Mono.just(new ToolResult(call.call().request().input().callId(), ToolResult.Outcome.SUCCEEDED,
                    object("text", com.arte.ainew.tool.discovery.LocalToolFixtures.text("time sensitive")), List.of(), List.of(),
                    ExecutionError.SideEffect.NONE, null, null, expires));
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL);
            r.approveCurrentTool();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL && run.checkpoint().roundIndex() == 1);
            r.approveCurrentTool();
            r.restart(java.time.Clock.fixed(expires.plusMillis(1), java.time.ZoneOffset.UTC));
            r.dispatch();
            r.until(run -> run.state().terminal());
            assertEquals("TOOL_RESULT_EXPIRED", r.run().error().code());
            assertEquals(1, r.f.invocations.get());
            assertEquals(2, r.modelCalls.get());
            assertEquals(2, r.count("arte_ai_settlement"));
        }
    }

    @Test
    public void rejectedApprovalDoesNotExecuteOrAskModelAgain() throws Exception {
        try (var r = new Rig(true)) {
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_APPROVAL);
            var id = r.run().checkpoint().children().getFirst();
            var approval = r.approvals.find(r.f.owner, id).block(WAIT);
            var command = new ToolApprovalCommand(r.f.owner, id, approval.approvalId(), approval.version(), approval.subjectDigest(), ToolApprovalCommand.Decision.REJECT, "reject");
            assertTrue(r.approvals.decide(command, r.f.owner, (a, s) -> assertTrue(TransactionSynchronizationManager.isActualTransactionActive())).block(WAIT).successful());
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.FAILED, r.run().state());
            assertEquals(0, r.f.invocations.get());
            assertEquals(1, r.modelCalls.get());
        }
    }

    @Test
    public void concurrentSameIntentAndRestartAfterChildAcceptanceDoNotDuplicateWork() throws Exception {
        try (var r = new Rig()) {
            var receipts = Flux.range(0, 3).flatMap(i -> r.service.submit(r.input(), r.session,
                            new ExecutionContext("run-" + i, "trace-" + i, r.context.authorization(), r.context.deadline(), null, null, "release", "submit")), 3)
                    .collectList().block(WAIT);
            assertEquals(1, receipts.stream().map(AcceptedExecution::executionId).distinct().count());
            assertEquals(1, r.count("arte_ai_tool_chat_run"));
            assertEquals(1, r.count("arte_ai_turn"));
        }
        try (var r = new Rig()) {
            r.submit();
            r.tick();
            r.tick();
            assertEquals(1, r.count("arte_ai_invocation"));
            r.restart();
            r.tick();
            r.tick();
            assertEquals(1, r.count("arte_ai_invocation"));
            r.until(run -> run.state().terminal());
            assertEquals(1, r.f.invocations.get());
        }
    }

    @Test
    public void multipleReadProposalsRespectRunConcurrencyAndDoNotRepeatCalls() throws Exception {
        try (var r = new Rig()) {
            r.proposedCalls = 3;
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_TOOL);
            r.tick(); // maxConcurrentTools=1，本次只受理一个工具。
            assertEquals(2, r.count("arte_ai_invocation"));
            r.tick(); // 已受理但未执行，不能再占第二个名额。
            assertEquals(2, r.count("arte_ai_invocation"));
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            assertEquals(3, r.f.invocations.get());
            assertEquals(2, r.modelCalls.get());
            assertEquals(3, r.sent.getLast().messages().stream().filter(m -> m.role() == ChatMessage.Role.TOOL).count());
        }
    }

    @Test
    public void expiryStopsWithoutNewModelAndFinalAnswerSurvivesBillingOverrun() throws Exception {
        try (var r = new Rig()) {
            var in = r.input();
            var shortRun = new ToolChatSubmission(in.conversationId(), in.expectedVersion(), in.text(), in.binding(), in.capability(), in.modelBudgetRef(),
                    in.maxInputTokens(), in.generation(), in.toolBindingIds(), new ToolChatRunSnapshot.Limits(Duration.ofSeconds(1), 3, 4, 1), in.budgetLimits());
            r.service.submit(shortRun, r.session, r.context).block(WAIT);
            Thread.sleep(1100);
            r.tick();
            assertEquals(ToolChatRun.State.TIMED_OUT, r.run().state());
            assertEquals(0, r.modelCalls.get());
            assertEquals(0, r.count("arte_ai_invocation"));
        }
        try (var r = new Rig()) {
            r.finalFirst = true;
            r.providerUsage = new Usage(Usage.Basis.PROVIDER_REPORTED, 100000L, 1000L, 101000L);
            r.submit();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            assertTrue(r.runs.budgets(r.f.owner, "run").block(WAIT).getFirst().blocked());
            assertEquals(1, r.modelCalls.get());
        }
    }

    @Test
    public void lostLeaseCannotPlanAndWaitingDoesNotCreateEmptyProgressEvents() throws Exception {
        try (var r = new Rig()) {
            r.submit();
            var stale = r.runs.claim("old", 1, Duration.ofSeconds(10)).block(WAIT).getFirst();
            r.f.jdbc.update("UPDATE arte_ai_tool_chat_run_work SET lease_until=0");
            var winner = r.runs.claim("new", 1, Duration.ofSeconds(10)).block(WAIT).getFirst();
            assertThrows(com.arte.ainew.application.support.AdmissionException.class, () -> r.coordinator.process(stale).block(WAIT));
            assertEquals(0, r.count("arte_ai_tool_chat_run_step"));
            r.coordinator.process(winner).block(WAIT);
            r.tick(); // 子受理。
            long version = r.run().version();
            int events = r.count("arte_ai_tool_chat_run_event");
            r.tick();
            r.tick();
            assertEquals(version, r.run().version());
            assertEquals(events, r.count("arte_ai_tool_chat_run_event"));
        }
    }

    @Test
    public void unknownToolOnlyQueriesOriginalOperationAndResumesAfterTrustedReconciliation() throws Exception {
        try (var r = new Rig()) {
            r.enableThinking();
            var adapter = new com.arte.ainew.spi.adapter.ToolOutcomeQueryAdapter() {
                public DefinitionRef tool() {
                    return r.f.v1.revision().tool().definition();
                }

                public boolean supports(ToolExecutionSnapshot fixed) {
                    return fixed.request().context().parentExecutionId() != null;
                }

                public String operationKey(ToolExecutionSnapshot fixed) {
                    return fixed.request().context().executionId();
                }

                public Mono<ToolOutcomeEvidence> query(ToolOutcomeCheck.Claim claim) {
                    throw new AssertionError("Use explicit test evidence");
                }
            };
            var scheduling = new NewAiSchedulingProperties(true, null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, null, null, "a".repeat(64));
            r.f.jdbc.update("INSERT INTO arte_ai_dispatch_pool(pool_key,policy_digest,manifest_digest) VALUES('default',?,?)",
                    com.arte.ainew.serialization.CanonicalJson.key(scheduling.toString()), scheduling.toolManifest());
            var outcomes = new com.arte.ainew.persistence.mybatis.MybatisToolOutcomeStore(r.f.source, r.f.codec, r.f.executions,
                    new com.arte.ainew.application.tool.outcome.ToolOutcomeQueryRegistry(List.of(adapter)), scheduling, r.f.io);
            r.f.executions.configureToolOutcomeRecorder(outcomes::recordUnknownInCurrentTransaction);
            r.f.operation = call -> Mono.error(new IllegalStateException("lost tool response"));
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.PENDING_RECONCILIATION);
            assertEquals(1, r.modelCalls.get());
            assertEquals(1, r.f.invocations.get());
            r.restart();
            r.tick();
            assertEquals(1, r.f.invocations.get());
            var id = r.run().checkpoint().children().getFirst();
            assertNotNull(outcomes.find(r.f.owner, id).block(WAIT));
            r.f.jdbc.update("UPDATE arte_ai_tool_outcome_check SET next_check=0");
            var claim = outcomes.claim("query", 1).block(WAIT).getFirst();
            var result = new ToolResult("call-0", ToolResult.Outcome.SUCCEEDED, object("text", com.arte.ainew.tool.discovery.LocalToolFixtures.text("confirmed")),
                    List.of(), List.of(), ExecutionError.SideEffect.NONE, null);
            var evidence = new ToolOutcomeEvidence(r.f.owner, id, claim.work().attemptId(), claim.work().operationKey(), ToolOutcomeEvidence.Decision.CONFIRMED_SUCCEEDED,
                    "trusted-test-receipt", "a".repeat(64), result);
            assertTrue(outcomes.finish(claim, evidence, "CONFIRMED", false).block(WAIT));
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.SUCCEEDED, r.run().state(), r.run().toString());
            assertEquals(1, r.f.invocations.get());
            assertEquals(2, r.modelCalls.get());
        }
    }

    @Test
    public void partialAndRepeatedToolProposalsNeverCreateAnotherBusinessOperation() throws Exception {
        try (var r = new Rig()) {
            r.partialProposal = true;
            r.submit();
            r.until(run -> run.state().terminal());
            assertEquals(ToolChatRun.State.FAILED, r.run().state());
            assertEquals(0, r.f.invocations.get());
            assertEquals(0, r.run().toolSteps());
        }
        try (var r = new Rig()) {
            r.repeatProposal = true;
            r.submit();
            r.until(run -> run.state().terminal());
            assertEquals("DUPLICATE_TOOL_CALL_ID", r.run().error().code());
            assertEquals(1, r.f.invocations.get());
        }
    }

    @Test
    public void cancelGateBlocksAlreadyAcceptedModelBeforeDispatchAndToolSnapshotUsesV4() throws Exception {
        try (var r = new Rig()) {
            r.submit();
            r.tick();
            r.tick();
            assertEquals(1, r.count("arte_ai_invocation"));
            r.service.cancel("run", "cancel", r.context).block(WAIT);
            r.dispatch();
            assertEquals(0, r.modelCalls.get());
            assertEquals(0, r.count("arte_ai_reservation"));
            r.tick();
            assertEquals(ToolChatRun.State.CANCELLED, r.run().state());
        }
        try (var r = new Rig()) {
            r.submit();
            r.until(run -> run.state() == ToolChatRun.State.WAITING_TOOL);
            r.tick();
            var id = r.run().checkpoint().children().getFirst();
            var snapshot = r.f.store.snapshot(r.f.owner, id).block(WAIT);
            String encoded = r.f.codec.encode(snapshot);
            assertTrue(encoded.contains("\"schemaVersion\":4"));
            assertEquals(snapshot, r.f.codec.decode(encoded, ToolExecutionSnapshot.class));
            assertThrows(IllegalArgumentException.class, () -> r.f.codec.decode(encoded.replace("\"schemaVersion\":4", "\"schemaVersion\":1"), ToolExecutionSnapshot.class));
        }
    }
}
