package com.arte.app.platform.ai;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.DispatchDeferredException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.infrastructure.control.ControlDefinitionChecks;
import com.arte.ai.infrastructure.provider.ImageGenerationRoute;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.*;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.entry.ChatCommands;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.media.ImageRate;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.ai.image.AiGeneratedImages;
import com.arte.app.platform.persistence.R2dbcPublicTransactionRunner;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.ArtifactRef;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import com.arte.app.platform.persistence.PlatformJson;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.arte.ai.serialization.CanonicalJson.key;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 以隔离 MySQL 与模拟供应商验证媒体占用、原任务接管、结果类型和封顶结算。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
@EnabledIfEnvironmentVariable(named = "ARTE_M2_IT_MYSQL_PORT", matches = "\\d+")
class R2dbcChatImageGenerationMySqlIT {
    private static final Duration WAIT = Duration.ofSeconds(15);

    private enum Scenario { SUCCESS, EXPIRED, MISSING_PRICE, BLOCKED, UNSAFE, QUEUE_TIMEOUT, TRANSIENT, REVOKED, CREDENTIAL, QUERY_ERROR, STALE_SEND }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    @SuppressWarnings("unchecked")
    void originalTaskReleasesMediaAndSettlesOnce(Scenario scenario) {
        ConnectionFactory factory = ConnectionFactories.get(ConnectionFactoryOptions.parse(
                        "r2dbc:mysql://127.0.0.1:" + System.getenv("ARTE_M2_IT_MYSQL_PORT") + "/arte_image_m2?sslMode=REQUIRED")
                .mutate().option(ConnectionFactoryOptions.USER, System.getenv("ARTE_M2_IT_MYSQL_USER"))
                .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_M2_IT_MYSQL_PASSWORD")).build());
        DatabaseClient database = DatabaseClient.create(factory);
        PublicTransactionRunner tx = new R2dbcPublicTransactionRunner(new R2dbcTransactionManager(factory), 15);
        ExecutionRecordCodec codec = new JacksonExecutionRecordCodec();
        R2dbcBudgetSettlementService budgets = new R2dbcBudgetSettlementService(database, tx, codec, mock(
                com.arte.ai.application.execution.LocalExecutionEventNotifier.class));
        AiExecutionProperties properties = new AiExecutionProperties(false, 1, null, null, null, null);
        R2dbcExecutionOutboxStore outbox = new R2dbcExecutionOutboxStore(database, tx, budgets, properties);
        R2dbcExecutionAttemptStore attempts = new R2dbcExecutionAttemptStore(database, tx, codec, outbox, budgets, properties);
        R2dbcConversationStateStore conversations = new R2dbcConversationStateStore(database, tx, codec, outbox, budgets);
        R2dbcExecutionResultStore results = new R2dbcExecutionResultStore(database, tx, codec, budgets);
        ObjectProvider<R2dbcToolOutcomeRegistration> outcome = mock(ObjectProvider.class);
        R2dbcExecutionCompletionStore completions = new R2dbcExecutionCompletionStore(database, tx, codec, budgets, attempts, outbox, results, outcome);
        R2dbcExecutionReadStore lookups = new R2dbcExecutionReadStore(database, tx, codec);
        R2dbcGenerationAdmissionStore admissions = new R2dbcGenerationAdmissionStore(database, tx, codec,
                new R2dbcContextSnapshotStore(database, tx, codec), budgets, outbox,
                mock(com.arte.ai.application.execution.LocalDispatchNotifier.class), false, mock(ObjectProvider.class));
        AdmissionAuthorization authorization = mock(AdmissionAuthorization.class);
        when(authorization.requireInReactiveTransaction(any(), anyString())).thenReturn(Mono.empty());
        when(authorization.requireWrite(any(), anyString())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        AiResourceEntitlementService entitlements = mock(AiResourceEntitlementService.class);
        PublishedAiCatalog catalog = mock(PublishedAiCatalog.class);
        AiGeneratedImages images = mock(AiGeneratedImages.class);
        ImageGenerationHttp remote = mock(ImageGenerationHttp.class);
        Clock clock = Clock.systemUTC();
        R2dbcChatImageGeneration service = new R2dbcChatImageGeneration(admissions, conversations, attempts, outbox, lookups, completions,
                budgets, results, images, remote, authorization, entitlements, catalog, mock(ObjectProvider.class), database, tx, clock, true);

        String chat = UUID.randomUUID().toString();
        String account = UUID.randomUUID().toString();
        String execution = UUID.randomUUID().toString();
        ExecutionOwner owner = new ExecutionOwner(UUID.randomUUID().toString(), "workspace", UUID.randomUUID().toString());
        Instant at = clock.instant();
        ExecutionContext actor = context(owner, execution, at.plusSeconds(30), account);
        DefinitionRef rate = new DefinitionRef("rate", "image-qwen", "v1" + TenantAiCatalog.versionSuffix(owner.tenantId()));
        ConnectionDefinition connection = new ConnectionDefinition(new DefinitionRef("connection", "image-qwen", "v1"), "qwen",
                ImageGenerationRoute.QWEN_PROTOCOL, URI.create("https://dashscope.aliyuncs.com/api/v1"),
                new DefinitionRef("secret", "demo", "v1"), ConnectionDefinition.State.ENABLED, Duration.ofSeconds(2), Duration.ofSeconds(10), 65536);
        CapabilityDescriptor capability = new CapabilityDescriptor(new DefinitionRef("capability", "image-qwen", "v1"),
                CapabilityDescriptor.Kind.MEDIA, ControlDefinitionChecks.MEDIA_INPUT, ControlDefinitionChecks.MEDIA_OUTPUT,
                Set.of(CapabilityDescriptor.Feature.TEXT_INPUT, CapabilityDescriptor.Feature.IMAGE_OUTPUT),
                CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
        ResolvedBinding binding = new ResolvedBinding(new DefinitionRef("binding", "image-qwen", "v1"), capability, connection.definition(),
                "qwen-image-3.0", null, rate);
        Currency unit = Currency.getInstance("CNY");
        Money zero = new Money(BigDecimal.ZERO, unit);
        Money price = new Money(new BigDecimal("0.2"), unit);
        ImageRate tariff = new ImageRate(price, null, null, null, null, "fixture");
        when(entitlements.resolve(eq(binding.definition()), eq(capability.definition()), any()))
                .thenReturn(Mono.just(new AiEntitlement(owner, binding, connection, "release", "grant", AiEntitlement.Source.DATABASE,
                        Set.of(com.arte.core.constant.platform.PlatformActions.MODEL_USE))));
        when(catalog.rate(eq(rate), any())).thenReturn(Mono.just(new RateDefinition(rate, null, null, null, tariff)));
        when(remote.authorized(connection, 1)).thenReturn(Mono.just(true));
        when(remote.authorizedForPoll(connection)).thenReturn(Mono.just(true));
        when(remote.start(eq(connection), eq(binding.remoteOperation()), any(), any()))
                .thenReturn(Mono.just(new ImageGenerationHttp.Reply("original-task", "PENDING", null, null, Usage.unknown(), null)));
        ArtifactRef artifact = new ArtifactRef(UUID.randomUUID().toString(), "1", "image/png", "b".repeat(64), 4);
        when(images.stage(any(), any(), any())).thenReturn(Mono.just(artifact));
        when(images.publish(any(), any(), eq(artifact))).thenReturn(Mono.empty());
        when(remote.poll(eq(connection), eq("original-task"), any()))
                .thenReturn(Mono.just(new ImageGenerationHttp.Reply("original-task", "SUCCEEDED", new byte[4], null, Usage.unknown(), 1)));

        conversations.createConversationOnce(new Conversation(chat, owner, "测试", 0, null, List.of(),
                Conversation.State.ACTIVE, at, at), "create", "a".repeat(64)).block(WAIT);
        BudgetCommands.Account balance = new BudgetCommands.Account(account, owner, new Money(BigDecimal.TEN, unit), zero, zero, rate, 0);
        database.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :data)")
                .bind("id", key(account)).bind("owner", key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                .bind("data", codec.encode(balance)).then().block(WAIT);
        ChatCommands.Intent intent = new ChatCommands.Intent(chat, 0, 0, null, binding.definition(), capability.definition(), account,
                0, null, 0, null, null, null, null, null, null, null, null, null, null,
                "IMAGE_GENERATION", "一张海报", "1024x1024", "standard", "png");
        ExecutionOptions.SpendLimit spend = new ExecutionOptions.SpendLimit(ExecutionOptions.SpendLimit.destination(binding, connection),
                "c".repeat(64), 1, rate, price);
        AcceptedExecution accepted = service.accept(intent, UUID.randomUUID().toString(), actor, "qwen", spend, null).block(WAIT);
        assertNotNull(accepted);
        Invocation admitted = lookups.find(owner, execution).block(WAIT);
        assertEquals(admitted.acceptedAt().plus(Duration.ofHours(1)), admitted.request().options().deadline());
        assertNull(conversations.conversationExecutionState(owner, chat).block(WAIT).activeExecution());
        assertEquals(execution, conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaInvocationId());
        assertTrue(conversations.recentChatTurns(owner, chat, 1, 10).block(WAIT).isEmpty());

        OutboxMessage send = outbox.claim(OutboxMessage.Kind.DISPATCH, "worker-one", Duration.ofMinutes(1), 32).block(WAIT)
                .stream().filter(found -> execution.equals(found.invocationId())).findFirst().orElseThrow();
        if (scenario == Scenario.QUEUE_TIMEOUT) {
            database.sql("UPDATE arte_ai_outbox SET queue_deadline=1 WHERE message_key=:id")
                    .bind("id", send.messageId()).then().block(WAIT);
            service.dispatch(send, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT);
            var timedOut = lookups.find(owner, execution).block(WAIT);
            assertEquals(Invocation.State.TIMED_OUT, timedOut.state());
            assertNull(timedOut.activeAttemptId());
            assertNull(conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaInvocationId());
            assertTrue(outbox.acknowledge(send).block(WAIT).successful());
            verify(remote, never()).start(any(), anyString(), any(), any());
            return;
        }
        if (scenario == Scenario.STALE_SEND) {
            when(remote.authorized(connection, 1)).thenReturn(Mono.just(false));
            service.dispatch(send, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT);
            assertEquals("MEDIA_AUTHORIZATION_CHANGED", lookups.find(owner, execution).block(WAIT).error().code());
            verify(remote, never()).start(any(), anyString(), any(), any());
            verify(remote, never()).authorizedForPoll(any());
            assertTrue(outbox.acknowledge(send).block(WAIT).successful());
            return;
        }
        assertThrows(DispatchDeferredException.class, () -> service.dispatch(send, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT));
        outbox.defer(send, Duration.ZERO).block(WAIT);
        assertEquals("REMOTE_PENDING", conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaStage());
        String textExecution = appendTextWhileImageRuns(admissions, owner, chat, account, clock.instant());
        assertEquals(textExecution, conversations.conversationExecutionState(owner, chat).block(WAIT).activeExecution().executionId());
        assertEquals(execution, conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaInvocationId());
        assertEquals(1, conversations.recentChatTurns(owner, chat, 2, 10).block(WAIT).size());
        OutboxMessage poll = outbox.claim(OutboxMessage.Kind.DISPATCH, "worker-two", Duration.ofMinutes(1), 32).block(WAIT)
                .stream().filter(found -> execution.equals(found.invocationId())).findFirst().orElseThrow();
        String queryStage = switch (scenario) {
            case REVOKED -> "WAITING_QUERY_AUTHORIZATION";
            case CREDENTIAL -> "WAITING_QUERY_CREDENTIAL";
            case QUERY_ERROR -> "RETRYING_QUERY";
            default -> null;
        };
        if (scenario == Scenario.BLOCKED || scenario == Scenario.UNSAFE || scenario == Scenario.TRANSIENT || queryStage != null) {
            String origin = "https://dashscope-a717.oss-accelerate.aliyuncs.com";
            var url = URI.create(origin + "/image.png?signature=secret");
            when(remote.poll(eq(connection), eq("original-task"), any())).thenReturn(Mono.just(
                    new ImageGenerationHttp.Reply("original-task", "SUCCEEDED", null, url, Usage.unknown(), 1)));
            if (scenario == Scenario.UNSAFE) {
                when(remote.download(url)).thenReturn(Mono.error(new ImageGenerationHttp.Rejected("MEDIA_DOWNLOAD_TARGET_REJECTED", true)));
                service.dispatch(poll, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT);
                assertEquals("MEDIA_DOWNLOAD_TARGET_REJECTED", lookups.find(owner, execution).block(WAIT).error().code());
                assertNull(conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaInvocationId());
                assertEquals(price, budgets.account(owner, account).block(WAIT).charged());
                assertTrue(outbox.acknowledge(poll).block(WAIT).successful());
                return;
            }
            long revision = ResultEgress.policy(database, new PlatformJson()).block(WAIT).version();
            boolean blocked = scenario != Scenario.TRANSIENT;
            when(remote.download(url)).thenReturn(Mono.error(blocked ? new ResultEgress.Blocked(origin, revision)
                    : new ImageGenerationHttp.Rejected("MEDIA_PROVIDER_TRANSPORT", true)), Mono.just(new byte[4]));
            assertThrows(DispatchDeferredException.Persisted.class, () ->
                    service.dispatch(poll, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT));
            var waiting = conversations.conversationExecutionState(owner, chat).block(WAIT);
            assertEquals(blocked ? "WAITING_DOWNLOAD_POLICY" : "RETRYING_DOWNLOAD", waiting.activeMediaStage());
            assertEquals(blocked ? origin : null, waiting.mediaProgress().blockedOrigin());
            assertNotNull(waiting.mediaProgress().saveUntil());
            assertEquals(zero, budgets.account(owner, account).block(WAIT).charged());
            ResultEgress.wake(database, List.of("https://other.example")).block(WAIT);
            assertTrue(outbox.claim(OutboxMessage.Kind.DISPATCH, "other", Duration.ofMinutes(1), 32).block(WAIT)
                    .stream().noneMatch(found -> execution.equals(found.invocationId())));
            ResultEgress.wake(database, List.of(origin)).block(WAIT);
            // 放行前修改过 API 名单，旧版本不能再用于生成，但仍可按当前策略查原任务。
            when(remote.authorized(connection, 1)).thenReturn(Mono.just(false));
            if (!blocked) {
                assertEquals(1L, database.sql("UPDATE arte_ai_outbox SET lease_until = 0 WHERE message_key=:id AND lease_until > 0")
                        .bind("id", poll.messageId()).fetch().rowsUpdated().block(WAIT));
            }
            if (queryStage != null) {
                boolean revoked = scenario == Scenario.REVOKED;
                if (revoked) {
                    when(remote.authorizedForPoll(connection)).thenReturn(Mono.error(
                            new ImageGenerationHttp.Rejected("MEDIA_EGRESS_NOT_ALLOWED", false)), Mono.just(true));
                } else {
                    String code = scenario == Scenario.CREDENTIAL ? "MEDIA_PROVIDER_HTTP_403" : "MEDIA_PROVIDER_TRANSPORT";
                    when(remote.poll(eq(connection), eq("original-task"), any())).thenReturn(
                            Mono.error(new ImageGenerationHttp.Rejected(code, false)),
                            Mono.just(new ImageGenerationHttp.Reply("original-task", "SUCCEEDED", null, url, Usage.unknown(), 1)));
                }
                var denied = outbox.claim(OutboxMessage.Kind.DISPATCH, "worker-denied", Duration.ofMinutes(1), 32).block(WAIT)
                        .stream().filter(found -> execution.equals(found.invocationId())).findFirst().orElseThrow();
                assertThrows(DispatchDeferredException.Persisted.class, () ->
                        service.dispatch(denied, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT));
                var state = conversations.conversationExecutionState(owner, chat).block(WAIT);
                assertEquals(queryStage, state.activeMediaStage());
                assertEquals(waiting.mediaProgress().saveUntil(), state.mediaProgress().saveUntil());
                assertNull(state.mediaProgress().blockedOrigin());
                verify(remote, times(revoked ? 1 : 2)).poll(any(), eq("original-task"), any());
                verify(remote, times(1)).download(url);
                assertEquals(zero, budgets.account(owner, account).block(WAIT).charged());
                assertEquals(1L, database.sql("UPDATE arte_ai_outbox SET lease_until=0 WHERE message_key=:id AND lease_until>0")
                        .bind("id", denied.messageId()).fetch().rowsUpdated().block(WAIT));
            }
            var retried = outbox.claim(OutboxMessage.Kind.DISPATCH, "worker-three", Duration.ofMinutes(1), 32).block(WAIT)
                    .stream().filter(found -> execution.equals(found.invocationId())).findFirst().orElseThrow();
            service.dispatch(retried, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT);
            assertEquals(Invocation.State.SUCCEEDED, lookups.find(owner, execution).block(WAIT).state());
            assertNull(conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaInvocationId());
            assertTrue(outbox.acknowledge(retried).block(WAIT).successful());
            verify(remote, times(1)).start(any(), anyString(), any(), any());
            verify(remote, times(queryStage == null || scenario == Scenario.REVOKED ? 2 : 3)).poll(any(), eq("original-task"), any());
            assertEquals(1L, database.sql("SELECT COUNT(*) FROM arte_ai_settlement s JOIN arte_ai_reservation r ON r.id_key=s.reservation_key WHERE r.invocation_key=:id")
                    .bind("id", key(execution)).mapValue(Long.class).one().block(WAIT));
            assertEquals(price, budgets.account(owner, account).block(WAIT).charged());
            return;
        }
        if (scenario != Scenario.SUCCESS) {
            var json = new PlatformJson();
            database.sql("""
                    INSERT INTO arte_platform_tenant (id, name, type, state, created_by, version, auth_epoch, created_at, updated_at)
                    VALUES (:id, :id, 1, 0, :id, 1, 1, NOW(), NOW())
                    """).bind("id", owner.tenantId()).then().block(WAIT);
            if (scenario == Scenario.EXPIRED) {
                var historic = new AiControlData.Catalog(List.of(), List.of(), List.of(),
                        List.of(new ControlConfiguration.Rate(rate, null, null, null, tariff)), List.of(), List.of(), AiControlData.Catalog.empty().defaults());
                database.sql("""
                        INSERT INTO arte_ai_tenant_catalog_revision (tenant_id, version, payload, published_by, published_at)
                        VALUES (:tenant, 1, :old, 'test', NOW()), (:tenant, 2, :new, 'test', NOW())
                        """).bind("tenant", owner.tenantId()).bind("old", json.write(new TenantAiCatalog.State(historic, List.of())))
                        .bind("new", json.write(TenantAiCatalog.State.empty())).then().block(WAIT);
                assertThrows(com.arte.ai.application.support.AdmissionException.class, () ->
                        R2dbcTenantAiCatalog.historicalRate(database, json, "other", rate).block(WAIT));
            }
            when(catalog.historicalRate(owner.tenantId(), rate)).thenReturn(
                    R2dbcTenantAiCatalog.historicalRate(database, json, owner.tenantId(), rate)
                            .map(value -> new RateDefinition(rate, null, null, null, value.image())));
            database.sql("""
                    UPDATE arte_ai_media_remote_task SET phase='SUCCEEDED', save_until=1, reported_images=1
                    WHERE invocation_key=:id
                    """).bind("id", key(execution)).then().block(WAIT);
            service.dispatch(poll, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT);
            var ended = lookups.find(owner, execution).block(WAIT);
            assertEquals(Invocation.State.FAILED, ended.state());
            assertEquals("MEDIA_RESULT_UNAVAILABLE", ended.error().code());
            assertNull(conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaInvocationId());
            var attempt = lookups.findAttempt(owner, execution, ended.activeAttemptId()).block(WAIT);
            var held = budgets.reservation(owner, attempt.budgetReservationId()).block(WAIT);
            assertEquals(scenario == Scenario.EXPIRED ? "SETTLED" : "PENDING_RECONCILIATION", held.state().name());
            assertEquals(scenario == Scenario.EXPIRED ? price : zero, budgets.account(owner, account).block(WAIT).charged());
            verify(remote, times(1)).start(any(), anyString(), any(), any());
            verify(remote, never()).poll(any(), anyString(), any());
            assertTrue(outbox.acknowledge(poll).block(WAIT).successful());
            return;
        }
        service.dispatch(poll, ExecutionRuntimeContext.start(admitted.request().context())).block(WAIT);
        Invocation finished = lookups.find(owner, execution).block(WAIT);
        assertEquals(Invocation.State.SUCCEEDED, finished.state());
        assertEquals(2, conversations.conversationExecutionState(owner, chat).block(WAIT).version());
        assertNull(conversations.conversationExecutionState(owner, chat).block(WAIT).activeMediaInvocationId());
        assertEquals(textExecution, conversations.conversationExecutionState(owner, chat).block(WAIT).activeExecution().executionId());
        assertEquals(price, budgets.account(owner, account).block(WAIT).charged());
        assertEquals(List.of(artifact), ((InvocationResult.Media) results.find(owner, execution, finished.result()).block(WAIT)).value().artifacts());
        verify(remote, times(1)).start(any(), anyString(), any(), any());
        verify(remote, times(1)).poll(any(), eq("original-task"), any());

        com.arte.ai.pojo.execution.Attempt attempted = lookups.findAttempt(owner, execution, finished.activeAttemptId()).block(WAIT);
        com.arte.ai.pojo.budget.BudgetReservation reservation = budgets.reservation(owner, attempted.budgetReservationId()).block(WAIT);
        Money refund = new Money(new BigDecimal("0.1"), unit);
        com.arte.ai.pojo.budget.BudgetSettlement revision = new com.arte.ai.pojo.budget.BudgetSettlement("revised-bill",
                reservation.reservationId(), com.arte.ai.pojo.budget.BudgetSettlement.State.SETTLED, Usage.unknown(), refund, clock.instant(), refund);
        BudgetCommands.Settle revised = new BudgetCommands.Settle(owner, reservation.version(), revision,
                BudgetCommands.Evidence.MANUAL_PROVIDER_BILL, "qwen-invoice-correction");
        assertTrue(budgets.settle(revised).block(WAIT).successful());
        assertTrue(budgets.settle(revised).block(WAIT).successful());
        assertEquals(refund, budgets.account(owner, account).block(WAIT).charged());
        assertEquals(2L, database.sql("SELECT COUNT(*) FROM arte_ai_settlement WHERE reservation_key = :key")
                .bind("key", key(reservation.reservationId())).mapValue(Long.class).one().block(WAIT));
    }

    private static String appendTextWhileImageRuns(R2dbcGenerationAdmissionStore admissions, ExecutionOwner owner,
                                                   String chat, String account, Instant now) {
        String execution = UUID.randomUUID().toString();
        String turnId = UUID.randomUUID().toString();
        DefinitionRef binding = new DefinitionRef("binding", "text", "v1");
        ExecutionContext context = context(owner, execution, now.plusSeconds(60), account);
        ChatMessage user = new ChatMessage(turnId, ChatMessage.Role.USER, List.of(new ChatMessage.Text("继续聊文字")), List.of(), null);
        List<ChatMessage> messages = List.of(user);
        GenerationRequest input = new GenerationRequest(messages, new GenerationOptions(128, null, null, List.of()), List.of(),
                new GenerationRequest.TextOutput());
        ContextSnapshot snapshot = new ContextSnapshot(execution + "-input", null, binding, messages, List.of(),
                new ContextBudget(4096, 1024, 128, 0), TextInputs.estimatedTokens(messages), true, TextInputs.TOKENIZER,
                List.of(), TextInputs.contentDigest(messages), now, now.plusSeconds(120));
        InvocationRequest<GenerationRequest> request = new InvocationRequest<>(new DefinitionRef("capability", "text", "v1"),
                binding, input.kind(), input, new ExecutionOptions(context.deadline(), 1, 65536, 0, 0), context);
        Invocation invocation = new Invocation(request, "f".repeat(64), new Invocation.ConversationLink(chat, 1, turnId),
                snapshot.snapshotId(), null, Invocation.State.ACCEPTED, 0, null, null, null, now, now);
        Turn turn = new Turn(turnId, chat, 2, null, null, user, List.of(execution), null, 0, now, now);
        assertTrue(admissions.accept(new ExecutionCommands.Accept(invocation, turn,
                new DispatchPlan(OutboxMessage.WorkClass.GENERATION, "text")), snapshot, Mono::empty).block(WAIT).successful());
        return execution;
    }

    private static ExecutionContext context(ExecutionOwner owner, String execution, Instant deadline, String budget) {
        ExecutionAuthorization authorization = new ExecutionAuthorization(new ExecutionPrincipal(owner.subjectId(), "test",
                ExecutionPrincipal.Kind.USER), owner.tenantId(), owner.workspaceId(),
                Set.of(AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.INVOKE), "grant");
        return new ExecutionContext(execution, "trace", authorization, deadline, null, budget, "release", execution);
    }
}
