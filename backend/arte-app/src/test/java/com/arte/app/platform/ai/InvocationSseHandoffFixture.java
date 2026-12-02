package com.arte.app.platform.ai;

import com.arte.ai.application.execution.LiveTextNotifier;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionEvent;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.common.execution.LiveTextDelta;
import com.arte.ai.pojo.context.ContextBudget;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.Attempt;
import com.arte.ai.pojo.execution.ExecutionCommands.Append;
import com.arte.ai.pojo.execution.ExecutionCommands.Guard;
import com.arte.ai.pojo.execution.ExecutionOptions;
import com.arte.ai.pojo.execution.ExecutionPayload.OutputBatch;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.InvocationRequest;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationEvent;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.spi.persistence.ExecutionEventStore;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.AIRichTextEditorApplication;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.r2dbc.core.DatabaseClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.arte.ai.serialization.CanonicalJson.key;

/**
 * 在实例 A 初始化合成调用，按控制文件向生产事件存储和 Redis 通知链路写入验收数据。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 17:37 ✾
 */
public final class InvocationSseHandoffFixture implements ApplicationContextInitializer<GenericApplicationContext> {
    private static final Duration LIMIT = Duration.ofSeconds(45);

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(AIRichTextEditorApplication.class);
        application.addInitializers(new InvocationSseHandoffFixture());
        application.run(args);
    }

    @Override
    public void initialize(GenericApplicationContext context) {
        Path directory = Path.of(context.getEnvironment().getRequiredProperty("arte.invocation-sse-drill.directory"));
        if (!Files.isDirectory(directory)) {
            throw new IllegalArgumentException("SSE drill needs a dedicated control directory");
        }
        context.registerBean(ApplicationRunner.class, () -> arguments -> Thread.ofVirtual().name("invocation-sse-drill")
                .start(() -> run(context, directory)));
    }

    private void run(GenericApplicationContext context, Path directory) {
        try {
            Path input = await(directory, "seed");
            List<String> fields = Files.readAllLines(input);
            if (fields.size() != 5) {
                throw new IllegalArgumentException("Invalid SSE fixture scope");
            }
            ExecutionOwner owner = new ExecutionOwner(fields.get(0), fields.get(1), fields.get(2));
            String account = fields.get(3);
            String id = fields.get(4);
            Guard guard = seed(context, owner, account, id);
            ExecutionEventStore events = context.getBean(ExecutionEventStore.class);
            LiveTextNotifier preview = context.getBean(LiveTextNotifier.class);
            append(events, guard, "initial", 1, 2);
            complete(directory, "seed");

            await(directory, "local-preview");
            preview.emit(new LiveTextDelta(owner, id, guard.attemptId(), 0, "preview-before-disconnect"));
            complete(directory, "local-preview");

            await(directory, "backlog");
            append(events, guard, "backlog-one", 3, 26);
            append(events, guard, "backlog-two", 27, 50);
            append(events, guard, "backlog-three", 51, 74);
            complete(directory, "backlog");

            await(directory, "remote-preview");
            preview.emit(new LiveTextDelta(owner, id, guard.attemptId(), 0, "preview-after-reconnect"));
            complete(directory, "remote-preview");

            await(directory, "remote-event");
            append(events, guard, "live", 75, 75);
            complete(directory, "remote-event");

            await(directory, "after-revoke");
            append(events, guard, "after-revoke", 76, 76);
            complete(directory, "after-revoke");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | IOException failure) {
            try {
                Files.writeString(directory.resolve("producer.error"), failure.getClass().getSimpleName());
            } catch (IOException writeFailure) {
                failure.addSuppressed(writeFailure);
            }
            throw new IllegalStateException("SSE fixture producer failed", failure);
        }
    }

    private Guard seed(GenericApplicationContext context, ExecutionOwner owner, String account, String id) {
        Instant now = Instant.now();
        Instant deadline = now.plus(Duration.ofMinutes(10));
        ExecutionPrincipal principal = new ExecutionPrincipal(owner.subjectId(), account, ExecutionPrincipal.Kind.USER);
        ExecutionAuthorization authority = new ExecutionAuthorization(principal, owner.tenantId(), owner.workspaceId(),
                Set.of("ai:read"), "sse-drill");
        ExecutionContext execution = new ExecutionContext(id, "sse-drill", authority, deadline, null, null, null, id);
        ChatMessage input = new ChatMessage("input", ChatMessage.Role.USER, List.of(new ChatMessage.Text("synthetic input")), List.of(), null);
        GenerationRequest generation = new GenerationRequest(List.of(input), new GenerationOptions(64, null, null, List.of()),
                List.of(), new GenerationRequest.TextOutput());
        DefinitionRef binding = new DefinitionRef("binding", "sse-drill", "1");
        InvocationRequest<GenerationRequest> request = new InvocationRequest<>(new DefinitionRef("capability", "sse-drill", "1"),
                binding, CapabilityDescriptor.Kind.GENERATION, generation,
                new ExecutionOptions(deadline, 1, 131072, 0, 0), execution);
        String attemptId = id + "-attempt";
        ContextSnapshot snapshot = new ContextSnapshot(id + "-input", null, binding, List.of(input), List.of(),
                new ContextBudget(4096, 1024, 128, 0), 10, true, TextInputs.TOKENIZER, List.of(), "1".repeat(64),
                now, deadline, null, List.of());
        Invocation invocation = new Invocation(request, "a".repeat(64), null, snapshot.snapshotId(), null, Invocation.State.RUNNING,
                1, attemptId, null, null, now, now);
        Attempt attempt = new Attempt(attemptId, id, 1, "sse-drill", 1, deadline, 0, Attempt.State.RUNNING,
                Attempt.Dispatch.MAY_HAVE_EXECUTED, id + "-remote", null, Usage.unknown(), null, now, now);
        DatabaseClient database = context.getBean(DatabaseClient.class);
        ExecutionRecordCodec codec = context.getBean(ExecutionRecordCodec.class);
        PublicTransactionRunner transactions = context.getBean(PublicTransactionRunner.class);
        R2dbcContextSnapshotStore snapshots = context.getBean(R2dbcContextSnapshotStore.class);
        transactions.required(() -> snapshots.putInCurrentTransaction(owner, snapshot).doOnNext(outcome -> {
                    if (!outcome.successful()) {
                        throw new IllegalStateException("SSE fixture context snapshot was rejected");
                    }
                }).then(database.sql("""
                        INSERT INTO arte_ai_invocation (id_key, owner_key, workspace_snapshot, next_attempt, next_fence,
                            next_sequence, retained_after, written_bytes) VALUES (:id, :owner, :snapshot, 1, 1, 0, 0, 0)
                        """).bind("id", key(id)).bind("owner", key(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                .bind("snapshot", codec.encode(invocation)).then())
                .then(database.sql("""
                        INSERT INTO arte_ai_attempt (id_key, invocation_key, attempt_number, purpose, workspace_snapshot)
                        VALUES (:id, :invocation, 1, 'EXECUTE', :snapshot)
                        """).bind("id", key(attemptId)).bind("invocation", key(id)).bind("snapshot", codec.encode(attempt)).then())).block(LIMIT);
        return Guard.from(owner, invocation, attempt);
    }

    private void append(ExecutionEventStore events, Guard guard, String batch, int first, int last) {
        List<OutputBatch> items = new ArrayList<>();
        for (int sequence = first; sequence <= last; sequence++) {
            items.add(new OutputBatch(List.of(new GenerationEvent.TextDelta("durable-" + sequence))));
        }
        StoreOutcome<List<ExecutionEvent<?>>> outcome = Objects.requireNonNull(events.appendBatch(new Append(guard, batch, items)).block(LIMIT));
        if (!outcome.successful() || outcome.value().size() != items.size()
                || outcome.value().getFirst().sequence() != first || outcome.value().getLast().sequence() != last) {
            throw new IllegalStateException("Unexpected stored event sequence for " + batch + " " + outcome.code());
        }
    }

    private Path await(Path directory, String name) throws InterruptedException, IOException {
        Path signal = directory.resolve(name + ".request");
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (!Files.isRegularFile(signal)) {
            if (System.nanoTime() >= deadline) {
                throw new IOException("Missing SSE drill step " + name);
            }
            Thread.sleep(100);
        }
        return signal;
    }

    private void complete(Path directory, String name) throws IOException {
        Files.createFile(directory.resolve(name + ".done"));
    }
}
