package com.arte.ai.search;

import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.config.AiSearchProperties;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.conversation.Conversation;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationOptions;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.pojo.search.SearchSync;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.conversation.ConversationArchiveReader;
import com.arte.ai.spi.search.ConversationSearchSource;
import com.arte.app.platform.ai.*;
import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import io.r2dbc.spi.ConnectionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.arte.ai.serialization.CanonicalJson.key;

final class SearchSyncFixture implements AutoCloseable {

    static final ExecutionOwner OWNER = new ExecutionOwner("search-tenant", "search-space", "search-subject");
    static final Instant AT = Instant.parse("2026-10-15T12:00:00.123456Z");
    static final Duration SCHEMA_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration WAIT = Duration.ofSeconds(10);
    final JacksonExecutionRecordCodec codec = new JacksonExecutionRecordCodec();
    final Set<String> archived = new java.util.concurrent.CopyOnWriteArraySet<>();
    final AiR2dbcTestDatabase database;
    final R2dbcConversationSearchSyncStore store;
    final R2dbcConversationSearchSource source;
    private final R2dbcExecutionResultStore results;
    private final ConversationArchiveReader archives = (owner, ids) ->
            Mono.just(ids.stream().filter(archived::contains).collect(java.util.stream.Collectors.toSet()));
    private final boolean h2;

    SearchSyncFixture() {
        this(AiR2dbcTestDatabase.h2("mem:search-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""), true, true);
    }

    SearchSyncFixture(ConnectionFactory connections, boolean initializeSchema) {
        this(connections, initializeSchema, false);
    }

    private SearchSyncFixture(ConnectionFactory connections, boolean initializeSchema, boolean h2) {
        this.h2 = h2;
        if (initializeSchema) {
            new ResourceDatabasePopulator(new ClassPathResource("arte-ai-ddl-mysql.sql"), new ClassPathResource("arte-ai-search-sync-migration.sql"))
                    .populate(connections).block(SCHEMA_TIMEOUT);
        }
        database = AiR2dbcTestDatabase.connect(connections);
        var budgets = new R2dbcBudgetSettlementService(database.client(), database.transactions(), codec, new LocalExecutionEventNotifier());
        results = new R2dbcExecutionResultStore(database.client(), database.transactions(), codec, budgets);
        store = syncStore(database.client());
        source = source(archives);
    }

    R2dbcConversationSearchSyncStore syncStore(DatabaseClient client) {
        return new R2dbcConversationSearchSyncStore(client, database.transactions(), new PlatformJson(), properties("fixture", "fixture-g01"));
    }

    R2dbcConversationSearchReads reads() {
        return new R2dbcConversationSearchReads(database.client(), database.transactions(), visibility(archives), codec, results);
    }

    R2dbcConversationSearchSource source(ConversationArchiveReader reader) {
        return new R2dbcConversationSearchSource(database.client(), database.transactions(), codec, visibility(reader), results);
    }

    private R2dbcConversationContentVisibility visibility(ConversationArchiveReader reader) {
        return new R2dbcConversationContentVisibility(database.client(), database.transactions(), codec, reader);
    }

    static SearchSync.Snapshot read(ConversationSearchSource.Reactive source, SearchSync.Unit unit, SearchSync.Scope scope) {
        return source.batch(List.of(new SearchSync.Work(unit, scope, false, 0)))
                .flatMap(batch -> batch.read(unit, scope)).block(Duration.ofSeconds(10));
    }

    void execute(String statement, Object... args) {
        database.execute(statement, args);
    }

    void insertBatch(String statement, List<Object[]> rows) {
        if (rows.isEmpty()) return;
        database.transactions().required(() -> database.client().inConnectionMany(connection -> {
            var batch = connection.createStatement(statement);
            var remaining = rows.iterator();
            while (remaining.hasNext()) {
                var args = remaining.next();
                for (int index = 0; index < args.length; index++) {
                    batch.bind(index, args[index]);
                }
                if (remaining.hasNext()) batch.add();
            }
            return Flux.from(batch.execute()).concatMap(result -> result.getRowsUpdated());
        }).then()).block(WAIT);
    }

    <T> T scalar(String statement, Class<T> type, Object... args) {
        return database.scalar(statement, type, args);
    }

    <T> List<T> column(String statement, Class<T> type) {
        return database.sql(statement).mapValue(type).all().collectList().block(WAIT);
    }

    static AiSearchProperties properties(String prefix, String generation) {
        return new AiSearchProperties(true, false, true, true, true,
                new AiSearchProperties.Index(prefix + "-read", prefix + "-write", prefix, null, null, null, null, null, 1, 0), null, null,
                new AiSearchProperties.Sync(generation, Duration.ofMillis(100), 2, 10, Duration.ofSeconds(60), Duration.ofSeconds(1), Duration.ofMillis(100), Duration.ofSeconds(1), 2));
    }

    Conversation conversation(String id, String title) {
        var c = new Conversation(id, OWNER, title, 0, null, List.of(), Conversation.State.ACTIVE, AT, AT);
        execute("INSERT INTO arte_ai_conversation(id_key,owner_key,version_no,workspace_snapshot) VALUES(?,?,0,?)", key(id), key(OWNER.tenantId(), OWNER.workspaceId(), OWNER.subjectId()), codec.encode(c));
        return c;
    }

    void rename(String id, String title) {
        var c = codec.decode(scalar("SELECT workspace_snapshot FROM arte_ai_conversation WHERE id_key=?", String.class, key(id)), Conversation.class);
        execute("UPDATE arte_ai_conversation SET workspace_snapshot=? WHERE id_key=?", codec.encode(new Conversation(id, c.owner(), title, c.version(), null, List.of(), c.state(), c.createdAt(), c.updatedAt())), key(id));
    }

    Turn turn(String conv, String id, String user, List<String> invocationIds) {
        var t = new Turn(id, conv, 1, null, null, message("user-" + id, ChatMessage.Role.USER, user), invocationIds, null, 0, AT, AT);
        execute("INSERT INTO arte_ai_turn(id_key,conversation_key,sequence_no,workspace_snapshot) VALUES(?,?,?,?)", key(id), key(conv), 1, codec.encode(t));
        return t;
    }

    Invocation invocation(String conv, String turn, String id, String text, boolean partial, boolean persistResult) {
        var auth = new ExecutionAuthorization(new ExecutionPrincipal(OWNER.subjectId(), "test", ExecutionPrincipal.Kind.USER), OWNER.tenantId(), OWNER.workspaceId(), Set.of("ai:invoke"), "grant");
        var context = new ExecutionContext(id, "trace", auth, AT.plusSeconds(300), null, null, null, "key-" + id);
        var input = new GenerationRequest(List.of(message("input-" + id, ChatMessage.Role.SYSTEM, "internal must not index")), new GenerationOptions(100, null, null, List.of()), List.of(), new GenerationRequest.TextOutput());
        var request = new InvocationRequest<>(new DefinitionRef("capability", "text", "v1"), new DefinitionRef("binding", "text", "v1"), input.kind(), input, new ExecutionOptions(context.deadline(), 1, 100000, 0, 0), context);
        var result = new InvocationResult.Generation(new ModelResult("result-" + id, new ModelResult.ModelIdentity("test", "model", null), List.of(message("answer-" + id, ChatMessage.Role.ASSISTANT, text)), partial ? ModelResult.FinishReason.LENGTH : ModelResult.FinishReason.STOP, !partial, null, Usage.unknown(), List.of()));
        String bytes = CanonicalJson.normalize(codec.encode(result));
        var ref = new ResultRef(key("result", id), "model-result", 1, CanonicalJson.sha256(bytes), partial);
        var invocation = new Invocation(request, "a".repeat(64), new Invocation.ConversationLink(conv, 0, turn), "context-" + id, null,
                partial ? Invocation.State.CANCELLED : Invocation.State.SUCCEEDED, 1, "attempt-" + id, ref, null, AT, AT);
        execute("INSERT INTO arte_ai_invocation(id_key,owner_key,workspace_snapshot,next_attempt,next_fence,next_sequence,retained_after,written_bytes) VALUES(?,?,?,1,1,1,0,0)", key(id), key(OWNER.tenantId(), OWNER.workspaceId(), OWNER.subjectId()), codec.encode(invocation));
        if (persistResult)
            execute("INSERT INTO arte_ai_result(id_key,owner_key,invocation_key,attempt_key,result_key,result_type,schema_version,partial,payload_digest,workspace_snapshot) VALUES(?,?,?,?,?,'model-result',1,?,?,?)",
                    ref.resultId(), key(OWNER.tenantId(), OWNER.workspaceId(), OWNER.subjectId()), key(id), key("attempt-" + id), key("operation-" + id), partial ? 1 : 0, ref.contentDigest(), bytes);
        return invocation;
    }

    static ChatMessage message(String id, ChatMessage.Role role, String text) {
        return new ChatMessage(id, role, List.of(new ChatMessage.Text(text)), List.of(), null);
    }

    void due() {
        execute("UPDATE arte_ai_search_checkpoint SET next_at=0");
        execute("UPDATE arte_ai_search_work SET next_at=0");
    }

    @Override
    public void close() {
        if (h2) execute("DROP ALL OBJECTS");
    }
}
