package com.arte.app.platform.ai;

import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.BudgetReservation;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.Attempt;
import com.arte.ai.pojo.execution.ExecutionCommands.Append;
import com.arte.ai.pojo.execution.ExecutionCommands.Dispatch;
import com.arte.ai.pojo.execution.ExecutionCommands.Guard;
import com.arte.ai.pojo.execution.ExecutionCommands.Version;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.ExecutionPayload.OutputBatch;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.execution.OutboxMessage;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationEvent;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.AIRichTextEditorApplication;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.arte.ai.serialization.CanonicalJson.key;

/**
 * 在实例 A 建立已发送的合成调用，保留首次领取令牌以验证恢复后的迟到请求。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 17:54 ✾
 */
public final class InvocationLeaseHandoffFixture implements ApplicationContextInitializer<GenericApplicationContext> {
    private static final String WORKER = "handoff-fixture-a";
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final Duration LEASE = Duration.ofSeconds(12);

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(AIRichTextEditorApplication.class);
        application.addInitializers(new InvocationLeaseHandoffFixture());
        application.run(args);
    }

    @Override
    public void initialize(GenericApplicationContext context) {
        Path directory = Path.of(context.getEnvironment().getRequiredProperty("arte.invocation-lease-drill.directory"));
        if (!Files.isDirectory(directory)) {
            throw new IllegalArgumentException("Worker drill needs an existing control directory");
        }
        context.registerBean(ApplicationRunner.class, () -> arguments -> {
            context.getBean(InvocationDispatchWorker.class).stop();
            Thread.ofVirtual().name("invocation-lease-drill").start(() -> run(context, directory));
        });
    }

    private void run(GenericApplicationContext context, Path directory) {
        try {
            Path signal = directory.resolve("seed.request");
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (!Files.isRegularFile(signal)) {
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Worker drill did not receive seed input");
                }
                Thread.sleep(100);
            }
            List<String> fields = Files.readAllLines(signal);
            if (fields.size() != 7) {
                throw new IllegalArgumentException("Invalid worker drill input");
            }
            Scope scope = new Scope(fields.get(0), fields.get(1));
            String id = fields.get(3);
            DefinitionRef rate = new DefinitionRef("rate", fields.get(4), fields.get(5));
            int port = Integer.parseInt(fields.get(6));
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Invalid fixture port");
            }
            R2dbcAiAdmissionPreparation admission = context.getBean(R2dbcAiAdmissionPreparation.class);
            ExecutionAuthorization permission = required(admission.resolve(fields.get(2), scope.tenantId(), scope.workspaceId(), Set.of("ai:invoke")));
            ExecutionOwner owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), permission.principal().subjectId());
            R2dbcExecutionOutboxStore outbox = context.getBean(R2dbcExecutionOutboxStore.class);
            R2dbcExecutionAttemptStore attempts = context.getBean(R2dbcExecutionAttemptStore.class);
            Started fixture = seed(context, owner, permission, rate, id, outbox);
            Invocation invocation = fixture.invocation();
            OutboxMessage original = fixture.message();
            R2dbcExecutionReadStore reads = context.getBean(R2dbcExecutionReadStore.class);
            Attempt initial = required(reads.findAttempt(owner, id, invocation.activeAttemptId()));
            ExecutionContext execution = invocation.request().context();
            StoreOutcome<Attempt> sent = required(attempts.markGenerationDispatch(new Dispatch(Guard.from(owner, invocation, initial), id + "-remote"),
                    () -> admission.requireInReactiveTransaction(execution)));
            if (!sent.successful() || sent.value().dispatch() != Attempt.Dispatch.MAY_HAVE_EXECUTED) {
                throw new IllegalStateException("Dispatch marker was rejected " + sent.code());
            }
            Guard previous = Guard.from(owner, invocation, sent.value());

            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/generate"))
                    .timeout(WAIT).POST(HttpRequest.BodyPublishers.ofString(id)).build();
            try (HttpClient client = HttpClient.newHttpClient()) {
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200 || !"late-response".equals(response.body())) {
                    throw new IOException("Unexpected synthetic provider response");
                }
            }
            Invocation current = required(reads.find(owner, id));
            Attempt latest = required(reads.findAttempt(owner, id, previous.attemptId()));
            Guard staleFence = new Guard(new Version(owner, id, current.version()), previous.attemptId(),
                    latest.version(), previous.workerId(), previous.fencingToken());
            R2dbcExecutionEventStore events = context.getBean(R2dbcExecutionEventStore.class);
            List<OutputBatch> output = List.of(new OutputBatch(List.of(new GenerationEvent.TextDelta("late-response"))));
            StoreOutcome<List<ExecutionEvent<?>>> staleWrite = required(events.appendBatch(new Append(previous, "late-result", output)));
            StoreOutcome<List<ExecutionEvent<?>>> fenceWrite = required(events.appendBatch(new Append(staleFence, "fenced-result", output)));
            StoreOutcome<OutboxMessage> staleAck = required(outbox.acknowledge(original));
            Files.write(directory.resolve("late.done"), List.of(staleWrite.code().name(), fenceWrite.code().name(), staleAck.code().name()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            try {
                Files.writeString(directory.resolve("producer.error"), failure.getClass().getSimpleName());
            } catch (IOException writeFailure) {
                failure.addSuppressed(writeFailure);
            }
            throw new IllegalStateException("Worker lease fixture failed", failure);
        }
    }

    private Started seed(GenericApplicationContext context, ExecutionOwner owner, ExecutionAuthorization permission,
                         DefinitionRef rate, String id, R2dbcExecutionOutboxStore outbox) {
        Instant now = required(context.getBean(R2dbcBudgetSettlementService.class).databaseTime());
        Instant deadline = now.plusSeconds(300);
        String budgetRef = id + "-budget";
        String attemptId = id + "-attempt";
        String reservationId = id + "-reservation";
        ExecutionContext execution = new ExecutionContext(id, id, permission, deadline, null, budgetRef, null, id);
        ChatMessage message = new ChatMessage("input", ChatMessage.Role.USER, List.of(new ChatMessage.Text("synthetic lease drill")), List.of(), null);
        DefinitionRef binding = new DefinitionRef("binding", "lease-drill", "1");
        GenerationRequest generation = new GenerationRequest(List.of(message), new GenerationOptions(64, null, null, List.of()),
                List.of(), new GenerationRequest.TextOutput());
        InvocationRequest<GenerationRequest> request = new InvocationRequest<>(new DefinitionRef("capability", "lease-drill", "1"), binding,
                CapabilityDescriptor.Kind.GENERATION, generation, new ExecutionOptions(deadline, 2, 4096, 0, 0), execution);
        ContextSnapshot snapshot = new ContextSnapshot(id + "-input", null, binding, List.of(message), List.of(),
                new ContextBudget(4096, 1024, 128, 0), 10, true, TextInputs.TOKENIZER, List.of(), "1".repeat(64), now, deadline);
        Invocation invocation = new Invocation(request, "1".repeat(64), null, snapshot.snapshotId(), null, Invocation.State.RUNNING,
                1, attemptId, null, null, now, now);
        Attempt attempt = new Attempt(attemptId, id, 1, WORKER, 1, now.plus(LEASE), 0, Attempt.State.RUNNING,
                Attempt.Dispatch.NOT_STARTED, null, reservationId, Usage.unknown(), null, now, now);
        Currency currency = Currency.getInstance("CNY");
        Money reserved = new Money(BigDecimal.ONE, currency);
        BudgetCommands.Account account = new BudgetCommands.Account(budgetRef, owner, new Money(BigDecimal.TEN, currency),
                reserved, new Money(BigDecimal.ZERO, currency), rate, 1);
        BudgetReservation reservation = new BudgetReservation(reservationId, budgetRef, id, attemptId, reserved, rate,
                BudgetReservation.State.RESERVED, 0, now, deadline);
        DatabaseClient db = context.getBean(DatabaseClient.class);
        ExecutionRecordCodec codec = context.getBean(ExecutionRecordCodec.class);
        R2dbcContextSnapshotStore snapshots = context.getBean(R2dbcContextSnapshotStore.class);
        String ownerKey = key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        String invocationKey = key(id);
        List<OutboxMessage> claimed = required(context.getBean(PublicTransactionRunner.class).required(() ->
                outbox.lockKey(key("dispatch-scheduling", "v1")).then(snapshots.putInCurrentTransaction(owner, snapshot)
                        .filter(StoreOutcome::successful).switchIfEmpty(Mono.error(new IllegalStateException("Context fixture rejected"))))
                .then(db.sql("""
                        INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                            next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :value, 1, 1, 0, 0, 0)
                        """).bind("id", invocationKey).bind("owner", ownerKey).bind("value", codec.encode(invocation)).then())
                .then(db.sql("""
                        INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                        VALUES (:key, :invocation, 1, 'EXECUTE', :value)
                        """).bind("key", key(attemptId)).bind("invocation", invocationKey).bind("value", codec.encode(attempt)).then())
                .then(db.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :value)")
                        .bind("id", key(budgetRef)).bind("owner", ownerKey).bind("value", codec.encode(account)).then())
                .then(db.sql("""
                        INSERT INTO arte_ai_reservation (id_key, account_key, invocation_key, attempt_key, workspace_snapshot)
                        VALUES (:id, :account, :invocation, :attempt, :value)
                        """).bind("id", key(reservationId)).bind("account", key(budgetRef)).bind("invocation", invocationKey)
                        .bind("attempt", key(attemptId)).bind("value", codec.encode(reservation)).then())
                .then(db.sql("""
                        INSERT INTO arte_ai_outbox (message_key, invocation_key, invocation_id, owner_tenant, owner_workspace, owner_subject,
                            kind, sequence_no, token, lease_until, delivered, work_class, space_key, provider_key, queued_at)
                        VALUES (:key, :invocation, :id, :tenant, :space, :subject, 'DISPATCH', 0, 0, 0, 0, 'GENERATION', :spaceKey, :provider, :queued)
                        """).bind("key", key(id, "DISPATCH", "0")).bind("invocation", invocationKey).bind("id", id)
                        .bind("tenant", owner.tenantId()).bind("space", owner.workspaceId()).bind("subject", owner.subjectId())
                        .bind("spaceKey", key(owner.tenantId(), owner.workspaceId()))
                        .bind("provider", key("fixture")).bind("queued", now.toEpochMilli()).then())
                .then(outbox.claimClass(OutboxMessage.WorkClass.GENERATION, WORKER, LEASE, 1, null))));
        if (claimed.size() != 1 || !id.equals(claimed.getFirst().invocationId()) || claimed.getFirst().fencingToken() != 1) {
            throw new IllegalStateException("Fixture A did not claim its only dispatch");
        }
        return new Started(invocation, claimed.getFirst());
    }

    /**
     * 关联同一次合成调用及其首次派发领取记录。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/02 17:54 ✾
     */
    private record Started(Invocation invocation, OutboxMessage message) {
    }

    private static <T> T required(Mono<T> action) {
        return Objects.requireNonNull(action.block(WAIT), "Worker drill operation returned no result");
    }
}
