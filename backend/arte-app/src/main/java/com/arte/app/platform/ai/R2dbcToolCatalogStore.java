package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.control.ExecutionTarget;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.ToolDefinitionRevision;
import com.arte.ainew.pojo.tool.ToolProviderDefinition;
import com.arte.ainew.pojo.tool.ToolSchemaDefinition;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 使用 R2DBC 按固定引用保存和读取工具目录、Schema 与提供方。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 13:58 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolCatalogStore implements ToolCatalogStore {
    static final int MAX_RECORD_BYTES = 1_000_000;
    private static final int MAX_BATCH_BYTES = 8 * 1024 * 1024;
    private static final String BASE = "id_key, identity_key, version_key, payload_digest, workspace_snapshot, created_micros";
    private static final String DEPENDENCIES = "provider_key, input_schema_key, output_schema_key, configuration_schema_key";
    private static final String NO_DEPENDENCIES =
            "NULL AS provider_key, NULL AS input_schema_key, NULL AS output_schema_key, NULL AS configuration_schema_key";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final Clock clock;
    private final ToolSchemaValidator schemas = new ToolSchemaValidator();

    public R2dbcToolCatalogStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                 @Qualifier("newAiClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.clock = clock;
    }

    /** 不可变目录的数据库索引与快照。 */
    private record Row(String idKey, String identityKey, String versionKey, String providerKey, String inputSchemaKey,
                       String outputSchemaKey, String configurationSchemaKey, String payloadDigest,
                       String workspaceSnapshot, long createdMicros) {}

    /** 持锁前校验并编码的候选版本。 */
    private record Prepared(DefinitionRef ref, Object value, Row row) {}

    @Override
    public Mono<StoreOutcome<Batch>> put(Batch batch) {
        return Mono.defer(() -> {
            var prepared = prepare(batch);
            return transactions.required(() -> write(batch, prepared));
        });
    }

    Mono<StoreOutcome<Batch>> putInCurrentTransaction(Batch batch) {
        return transactions.requireWritable().then(Mono.defer(() -> write(batch, prepare(batch))));
    }

    Mono<Void> lock(String key) {
        return database.sql("INSERT INTO arte_ai_lock(lock_key) VALUES (:key) ON DUPLICATE KEY UPDATE lock_key=lock_key")
                .bind("key", key).fetch().rowsUpdated()
                .then(database.sql("SELECT lock_key FROM arte_ai_lock WHERE lock_key=:key FOR UPDATE")
                        .bind("key", key).mapValue(String.class).one().filter(key::equals)
                        .switchIfEmpty(Mono.error(new IllegalStateException("Tool lock was not acquired")))).then();
    }

    private List<Prepared> prepare(Batch batch) {
        var values = new ArrayList<Object>();
        values.addAll(batch.providers());
        values.addAll(batch.schemas());
        values.addAll(batch.tools());
        var now = PlatformTimes.businessNow(clock);
        long micros = Math.addExact(Math.multiplyExact(now.getEpochSecond(), 1_000_000L), now.getNano() / 1000);
        var result = new ArrayList<Prepared>();
        long total = 0;
        for (var value : values) {
            validateContent(value);
            String encoded = CanonicalJson.normalize(codec.encode(value));
            int bytes = encoded.getBytes(StandardCharsets.UTF_8).length;
            ContractChecks.require(bytes <= MAX_RECORD_BYTES, "Tool catalog record exceeds byte limit");
            total += bytes;
            ContractChecks.require(total <= MAX_BATCH_BYTES, "Tool catalog batch exceeds byte limit");
            var ref = reference(value);
            var tool = value instanceof ToolDefinitionRevision revision ? revision : null;
            var row = new Row(id(ref), key(ref.type(), ref.id()), key(ref.version()),
                    tool == null ? null : id(tool.provider()), tool == null ? null : id(tool.tool().inputSchema()),
                    tool == null ? null : id(tool.tool().outputSchema()), tool == null ? null : id(tool.tool().configurationSchema()),
                    CanonicalJson.sha256(encoded), encoded, micros);
            result.add(new Prepared(ref, value, row));
        }
        return result;
    }

    private Mono<StoreOutcome<Batch>> write(Batch batch, List<Prepared> prepared) {
        var references = new TreeMap<String, DefinitionRef>();
        prepared.forEach(item -> references.put(id(item.ref()), item.ref()));
        batch.tools().forEach(tool -> dependencies(tool).forEach(ref -> references.put(id(ref), ref)));
        return Flux.fromIterable(references.keySet()).concatMap(id -> lock(key("tool-catalog-lock", id)))
                .thenMany(Flux.fromIterable(references.values()).concatMap(ref -> load(ref, true).map(value -> Map.entry(ref, value))))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .flatMap(existing -> {
                    var known = new HashMap<>(existing);
                    var missing = new ArrayList<Prepared>();
                    for (var item : prepared) {
                        var old = existing.get(item.ref());
                        if (old != null && !old.equals(item.value())) return Mono.just(StoreOutcome.rejected(IDEMPOTENCY_CONFLICT));
                        known.put(item.ref(), item.value());
                        if (old == null) missing.add(item);
                    }
                    for (var tool : batch.tools()) {
                        var failure = validateDependencies(tool, known);
                        if (failure != null) return Mono.just(StoreOutcome.rejected(failure));
                    }
                    return Flux.fromIterable(missing).concatMap(item -> insert(item.ref(), item.row())).then(Mono.just(
                            missing.isEmpty() ? StoreOutcome.replayed(batch) : StoreOutcome.applied(batch)));
                });
    }

    private static List<DefinitionRef> dependencies(ToolDefinitionRevision tool) {
        return List.of(tool.provider(), tool.tool().inputSchema(), tool.tool().outputSchema(), tool.tool().configurationSchema());
    }

    private StoreOutcome.Code validateDependencies(ToolDefinitionRevision revision, Map<DefinitionRef, Object> known) {
        var provider = (ToolProviderDefinition) known.get(revision.provider());
        var input = (ToolSchemaDefinition) known.get(revision.tool().inputSchema());
        var output = (ToolSchemaDefinition) known.get(revision.tool().outputSchema());
        var configuration = (ToolSchemaDefinition) known.get(revision.tool().configurationSchema());
        if (provider == null || input == null || output == null || configuration == null) return NOT_FOUND;
        boolean local = revision.target() instanceof ExecutionTarget.Local;
        if (revision.mcp() != (provider.kind() == ToolProviderDefinition.Kind.MCP))
            throw new IllegalArgumentException("Tool protocol and provider kind mismatch");
        if (local != (provider.kind() == ToolProviderDefinition.Kind.LOCAL)) return INVALID_STATE;
        if (revision.target() instanceof ExecutionTarget.Remote remote && !remote.connection().equals(provider.connection()))
            return INVALID_STATE;
        schemas.compile(input.definition(), input.document(), ToolSchemaValidator.Purpose.INPUT);
        schemas.compile(output.definition(), output.document(), ToolSchemaValidator.Purpose.OUTPUT);
        var plan = schemas.compile(configuration.definition(), configuration.document(), ToolSchemaValidator.Purpose.CONFIGURATION);
        ContractChecks.require(plan.validate(revision.tool().defaultConfiguration(), MAX_RECORD_BYTES).valid(),
                "Tool default configuration violates its fixed Schema");
        return null;
    }

    private Mono<Void> insert(DefinitionRef ref, Row row) {
        boolean tool = "tool".equals(ref.type());
        String values = ":id, :identity, :version, :digest, :snapshot, :created";
        var statement = database.sql("INSERT INTO " + table(ref.type()) + " (" + BASE + (tool ? ", " + DEPENDENCIES : "") + ") VALUES ("
                        + values + (tool ? ", :provider, :input, :output, :configuration" : "") + ")")
                .bind("id", row.idKey()).bind("identity", row.identityKey()).bind("version", row.versionKey())
                .bind("digest", row.payloadDigest()).bind("snapshot", row.workspaceSnapshot()).bind("created", row.createdMicros());
        if (tool) statement = statement.bind("provider", row.providerKey()).bind("input", row.inputSchemaKey())
                .bind("output", row.outputSchemaKey()).bind("configuration", row.configurationSchemaKey());
        return statement.fetch().rowsUpdated().doOnNext(count -> {
            if (count != 1) throw new IllegalStateException("Tool catalog insert was not applied");
        }).then();
    }

    @Override
    public Mono<ToolProviderDefinition> findProvider(DefinitionRef provider) {
        Objects.requireNonNull(provider).requireType("tool-provider");
        return load(provider, false).cast(ToolProviderDefinition.class);
    }

    @Override
    public Mono<ToolSchemaDefinition> findSchema(DefinitionRef schema) {
        Objects.requireNonNull(schema).requireType("schema");
        return load(schema, false).cast(ToolSchemaDefinition.class);
    }

    @Override
    public Mono<List<ToolSchemaDefinition>> findSchemas(List<DefinitionRef> schemas) {
        var requested = List.copyOf(new LinkedHashSet<>(ContractChecks.list(schemas, "schemas", 0, 128)));
        requested.forEach(ref -> ref.requireType("schema"));
        if (requested.isEmpty()) return Mono.just(List.of());
        return rows(database.sql(select("schema") + " WHERE id_key IN (:ids)")
                        .bind("ids", requested.stream().map(R2dbcToolCatalogStore::id).toList())).collectList().map(values -> {
            var indexed = index(values);
            var result = new ArrayList<ToolSchemaDefinition>();
            for (var ref : requested) {
                var row = indexed.remove(id(ref));
                if (row != null) result.add(checked(row, ref, ToolSchemaDefinition.class));
            }
            if (!indexed.isEmpty()) throw new IllegalStateException("Unexpected Schema batch row");
            return List.copyOf(result);
        });
    }

    @Override
    public Mono<Batch> findArtifacts(DefinitionRef tool) {
        Objects.requireNonNull(tool).requireType("tool");
        return rows(database.sql("""
                SELECT t.id_key,t.identity_key,t.version_key,t.payload_digest,t.workspace_snapshot,t.created_micros,
                       t.provider_key,t.input_schema_key,t.output_schema_key,t.configuration_schema_key
                FROM arte_ai_tool_definition t WHERE t.id_key=:id
                UNION ALL
                SELECT p.id_key,p.identity_key,p.version_key,p.payload_digest,p.workspace_snapshot,p.created_micros,NULL,NULL,NULL,NULL
                FROM arte_ai_tool_provider p JOIN arte_ai_tool_definition t ON p.id_key=t.provider_key WHERE t.id_key=:id
                UNION ALL
                SELECT s.id_key,s.identity_key,s.version_key,s.payload_digest,s.workspace_snapshot,s.created_micros,NULL,NULL,NULL,NULL
                FROM arte_ai_tool_schema s JOIN arte_ai_tool_definition t
                  ON s.id_key IN (t.input_schema_key,t.output_schema_key,t.configuration_schema_key) WHERE t.id_key=:id
                """).bind("id", id(tool))).collectList().mapNotNull(values -> artifacts(tool, values));
    }

    @Override
    public Mono<ToolDefinitionRevision> findTool(DefinitionRef tool) {
        Objects.requireNonNull(tool).requireType("tool");
        return load(tool, false).cast(ToolDefinitionRevision.class);
    }

    private Mono<?> load(DefinitionRef ref, boolean lock) {
        return rows(database.sql(select(ref.type()) + " WHERE id_key=:id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", id(ref))).singleOrEmpty().map(row -> checked(row, ref, type(ref.type())));
    }

    private static String select(String type) {
        return "SELECT " + BASE + ", " + ("tool".equals(type) ? DEPENDENCIES : NO_DEPENDENCIES) + " FROM " + table(type);
    }

    private static String table(String type) {
        return switch (type) {
            case "tool-provider" -> "arte_ai_tool_provider";
            case "schema" -> "arte_ai_tool_schema";
            case "tool" -> "arte_ai_tool_definition";
            default -> throw new IllegalArgumentException("Unsupported tool catalog reference");
        };
    }

    private Flux<Row> rows(DatabaseClient.GenericExecuteSpec statement) {
        return statement.map((row, metadata) -> new Row(row.get("id_key", String.class), row.get("identity_key", String.class),
                row.get("version_key", String.class), row.get("provider_key", String.class), row.get("input_schema_key", String.class),
                row.get("output_schema_key", String.class), row.get("configuration_schema_key", String.class),
                row.get("payload_digest", String.class), row.get("workspace_snapshot", String.class), row.get("created_micros", Long.class))).all();
    }

    private <T> T decode(Row row, Class<T> type) {
        if (row.workspaceSnapshot().getBytes(StandardCharsets.UTF_8).length > MAX_RECORD_BYTES
                || !row.payloadDigest().equals(CanonicalJson.sha256(row.workspaceSnapshot())))
            throw new IllegalStateException("Tool catalog snapshot integrity failure");
        T value;
        try {
            value = Objects.requireNonNull(codec.decode(row.workspaceSnapshot(), type));
            validateContent(value);
        } catch (RuntimeException error) {
            throw new IllegalStateException("Tool catalog snapshot is invalid", error);
        }
        var ref = reference(value);
        if (!row.idKey().equals(id(ref)) || !row.identityKey().equals(key(ref.type(), ref.id()))
                || !row.versionKey().equals(key(ref.version())))
            throw new IllegalStateException("Tool catalog index identity mismatch");
        if (value instanceof ToolDefinitionRevision revision && (!id(revision.provider()).equals(row.providerKey())
                || !id(revision.tool().inputSchema()).equals(row.inputSchemaKey())
                || !id(revision.tool().outputSchema()).equals(row.outputSchemaKey())
                || !id(revision.tool().configurationSchema()).equals(row.configurationSchemaKey())))
            throw new IllegalStateException("Tool catalog dependency index mismatch");
        return value;
    }

    private void validateContent(Object value) {
        if (value instanceof ToolSchemaDefinition schema) {
            ContractChecks.require(schema.checksum().equals(ToolCatalogDigests.schema(schema.document())), "Schema checksum mismatch");
            schemas.compile(schema.definition(), schema.document(), ToolSchemaValidator.Purpose.OUTPUT);
        } else if (value instanceof ToolDefinitionRevision revision) {
            ContractChecks.require(revision.tool().checksum().equals(ToolCatalogDigests.tool(revision.tool())), "Tool checksum mismatch");
        }
    }

    @Override
    public Mono<Page<ToolProviderDefinition>> listProviders(String afterKey, int limit) {
        return list("tool-provider", null, afterKey, limit, ToolProviderDefinition.class);
    }

    @Override
    public Mono<Page<ToolDefinitionRevision>> listTools(DefinitionRef provider, String afterKey, int limit) {
        Objects.requireNonNull(provider).requireType("tool-provider");
        return list("tool", id(provider), afterKey, limit, ToolDefinitionRevision.class);
    }

    @Override
    public Mono<Page<ToolDefinitionRevision>> listTools(String afterKey, int limit) {
        return list("tool", null, afterKey, limit, ToolDefinitionRevision.class);
    }

    private <T> Mono<Page<T>> list(String kind, String providerKey, String afterKey, int limit, Class<T> type) {
        pageArguments(afterKey, limit);
        String filter = providerKey == null ? "" : " WHERE provider_key=:provider";
        if (afterKey != null) filter += (providerKey == null ? " WHERE" : " AND") + " id_key > :after";
        var statement = database.sql(select(kind) + filter + " ORDER BY id_key LIMIT :limit").bind("limit", limit + 1);
        if (providerKey != null) statement = statement.bind("provider", providerKey);
        if (afterKey != null) statement = statement.bind("after", afterKey);
        return rows(statement).collectList().map(values -> page(values, limit, type));
    }

    private static void pageArguments(String after, int limit) {
        ContractChecks.range(limit, "limit", 1, 100);
        if (after != null) ContractChecks.digest(after, "afterKey");
    }

    private <T> Page<T> page(List<Row> rows, int limit, Class<T> type) {
        boolean more = rows.size() > limit;
        var selected = more ? rows.subList(0, limit) : rows;
        return new Page<>(selected.stream().map(row -> decode(row, type)).toList(),
                more ? selected.getLast().idKey() : null);
    }

    private static Class<?> type(String type) {
        return switch (type) {
            case "tool-provider" -> ToolProviderDefinition.class;
            case "schema" -> ToolSchemaDefinition.class;
            case "tool" -> ToolDefinitionRevision.class;
            default -> throw new IllegalArgumentException("Unsupported tool catalog type");
        };
    }

    private static DefinitionRef reference(Object value) {
        if (value instanceof ToolProviderDefinition provider) return provider.definition();
        if (value instanceof ToolSchemaDefinition schema) return schema.definition();
        if (value instanceof ToolDefinitionRevision tool) return tool.tool().definition();
        throw new IllegalArgumentException("Unsupported tool catalog value");
    }

    private static String id(DefinitionRef ref) {
        return key(ref.type(), ref.id(), ref.version());
    }

    private Batch artifacts(DefinitionRef ref, List<Row> result) {
        var rows = index(result);
        var toolRow = rows.remove(id(ref));
        if (toolRow == null) {
            if (!rows.isEmpty()) throw new IllegalStateException("Tool artifacts identity mismatch");
            return null;
        }
        var tool = checked(toolRow, ref, ToolDefinitionRevision.class);
        var provider = checked(Objects.requireNonNull(rows.remove(id(tool.provider())), "Missing release provider"),
                tool.provider(), ToolProviderDefinition.class);
        var documents = new ArrayList<ToolSchemaDefinition>();
        for (var schema : new LinkedHashSet<>(List.of(tool.tool().inputSchema(), tool.tool().outputSchema(), tool.tool().configurationSchema())))
            documents.add(checked(Objects.requireNonNull(rows.remove(id(schema)), "Missing release Schema"), schema, ToolSchemaDefinition.class));
        if (!rows.isEmpty()) throw new IllegalStateException("Unexpected tool artifacts row");
        return new ToolCatalogStore.Batch(List.of(provider), documents, List.of(tool));
    }

    /**
     * 批量返回的每行仍按原有摘要、索引、内容及精确引用校验，不因合并 SQL 放宽完整性。
     */
    private <T> T checked(Row row, DefinitionRef ref, Class<T> type) {
        T value = decode(row, type);
        if (!ref.equals(reference(value))) throw new IllegalStateException("Tool catalog identity mismatch");
        return value;
    }

    private static Map<String, Row> index(List<Row> rows) {
        var indexed = new HashMap<String, Row>();
        for (var row : rows)
            if (indexed.put(row.idKey(), row) != null) throw new IllegalStateException("Duplicate tool catalog row");
        return indexed;
    }
}
