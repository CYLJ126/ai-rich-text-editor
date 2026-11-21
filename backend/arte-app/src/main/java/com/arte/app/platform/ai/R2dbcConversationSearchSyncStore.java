package com.arte.app.platform.ai;

import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.pojo.search.SearchIndexRecord;
import com.arte.ainew.pojo.search.SearchSync.*;
import com.arte.ainew.spi.search.ConversationSearchSyncStore;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.ainew.serialization.CanonicalJson.key;

/**
 * 以数据库时钟、代次租约和短事务保存会话索引同步进度。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 13:38 ✾
 */
@Component
@ConditionalOnProperty(name = {"arte.ai-new.enabled", "arte.ai-new-search.enabled"}, havingValue = "true")
@ConditionalOnExpression("${arte.ai-new-search.initialize-on-startup:false} || ${arte.ai-new-search.scan-enabled:false} || ${arte.ai-new-search.backfill-enabled:false} || ${arte.ai-new-search.reconcile-enabled:false}")
public final class R2dbcConversationSearchSyncStore implements ConversationSearchSyncStore.Reactive {
    private static final List<String> LANES = List.of("C", "T", "I", "E");
    private static final String MILLIS = "CAST(CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) AS DECIMAL(20,3)) * 1000 AS SIGNED)";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final PlatformJson json;
    private final int errorThreshold;

    public R2dbcConversationSearchSyncStore(DatabaseClient database, PublicTransactionRunner transactions, PlatformJson json,
                                            NewAiSearchProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.json = json;
        this.errorThreshold = properties.sync().errorThreshold();
    }

    @Override
    public Mono<Long> now() {
        return database.sql("SELECT " + MILLIS).mapValue(Long.class).one();
    }

    @Override
    public Mono<Void> register(String generation, String rules) {
        if (generation == null || !generation.matches("[a-z][a-z0-9_-]{0,127}"))
            return Mono.error(new IllegalArgumentException("Invalid physical generation"));
        return transactions.required(() -> sql("""
                        INSERT IGNORE INTO arte_ai_search_generation (generation, rules_version, worker, fence, lease_until)
                        VALUES (:generation, :rules, NULL, 0, 0)
                        """, generation).bind("rules", rules).then()
                .then(generation(generation, true)).filter(row -> row.rules().equals(rules))
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Generation rules mismatch")))
                .thenMany(Flux.fromIterable(LANES).concatMap(lane -> sql("""
                        INSERT IGNORE INTO arte_ai_search_checkpoint (generation, lane, cursor_key, rounds, next_at)
                        VALUES (:generation, :lane, '', 0, 0)
                        """, generation).bind("lane", lane).then(), 1)).then());
    }

    @Override
    public Mono<Lease> acquire(String generation, String worker, Duration duration) {
        return transactions.required(() -> generation(generation, true)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("Register physical generation before scanning")))
                .flatMap(row -> now().filter(time -> row.until() <= time).flatMap(ignored -> {
                    var lease = new Lease(generation, worker, Math.incrementExact(row.fence()));
                    return extend(lease, duration).thenReturn(lease);
                })));
    }

    @Override
    public Mono<Void> renew(Lease lease, Duration duration) {
        return guarded(lease, () -> extend(lease, duration));
    }

    private Mono<Void> extend(Lease lease, Duration duration) {
        return sql("UPDATE arte_ai_search_generation SET worker = :worker, fence = :fence, lease_until = "
                        + MILLIS + " + :duration WHERE generation = :generation", lease.generation())
                .bind("worker", lease.worker()).bind("fence", lease.fence()).bind("duration", duration.toMillis()).then();
    }

    @Override
    public Mono<Void> release(Lease lease) {
        return guarded(lease, () -> sql("""
                UPDATE arte_ai_search_generation SET worker = NULL, lease_until = 0 WHERE generation = :generation
                """, lease.generation()).then());
    }

    private Mono<Generation> guard(Lease lease) {
        // 锁等待可跨过原租约截止点。持锁后另取数据库时间，检查实际可提交的权限。
        return generation(lease.generation(), true).filter(row -> Objects.equals(row.worker(), lease.worker()) && row.fence() == lease.fence())
                .flatMap(row -> now().filter(time -> row.until() > time).map(ignored -> row))
                .switchIfEmpty(Mono.error(LostLease::new));
    }

    private <T> Mono<T> guarded(Lease lease, Supplier<Mono<T>> work) {
        return transactions.required(() -> guard(lease).then(Mono.defer(work)));
    }

    private Mono<Generation> generation(String name, boolean lock) {
        return sql("""
                SELECT rules_version, worker, fence, lease_until, validation_epoch, last_success_at
                FROM arte_ai_search_generation WHERE generation = :generation
                """ + (lock ? " FOR UPDATE" : ""), name).map((row, metadata) -> new Generation(row.get("rules_version", String.class),
                row.get("worker", String.class), row.get("fence", Long.class), row.get("lease_until", Long.class),
                row.get("validation_epoch", Long.class), row.get("last_success_at", Long.class))).one();
    }

    @Override
    public Mono<Map<String, Checkpoint>> checkpoints(Lease lease) {
        return guarded(lease, () -> checkpoints(lease.generation()).map(values -> {
            if (!values.keySet().equals(Set.copyOf(LANES))) throw new IllegalStateException("Incomplete search checkpoints");
            return values;
        }));
    }

    private Mono<Map<String, Checkpoint>> checkpoints(String generation) {
        return sql("""
                SELECT lane, cursor_key, rounds, next_at FROM arte_ai_search_checkpoint
                WHERE generation = :generation AND lane IN ('C','T','I','E')
                """, generation).map((row, metadata) -> checkpoint(row)).all().collectMap(Checkpoint::lane);
    }

    private static Checkpoint checkpoint(Row row) {
        return new Checkpoint(row.get("lane", String.class), row.get("cursor_key", String.class), row.get("rounds", Long.class), row.get("next_at", Long.class));
    }

    @Override
    public Mono<Void> discovered(Lease lease, String lane, List<Unit> units, String cursor, boolean end, Duration pause) {
        return guarded(lease, () -> Flux.fromIterable(units).concatMap(unit -> queue(lease, unit, false), 1).then()
                .then(Mono.defer(() -> saveCheckpoint(lease, lane, cursor, end, pause))));
    }

    private Mono<Void> queue(Lease lease, Unit unit, boolean force) {
        return sql("""
                INSERT INTO arte_ai_search_work (generation, task_key, kind, source_key, pending, force_write, failures, next_at)
                VALUES (:generation, :task, :kind, :source, TRUE, :force, 0, 0)
                ON DUPLICATE KEY UPDATE pending = TRUE, force_write = (force_write OR :force)
                """, lease.generation()).bind("task", unit.taskKey()).bind("kind", unit.kind().name()).bind("source", unit.key())
                .bind("force", force).then();
    }

    private Mono<Void> saveCheckpoint(Lease lease, String lane, String cursor, boolean end, Duration pause) {
        return sql("UPDATE arte_ai_search_checkpoint SET cursor_key = :cursor, rounds = rounds + :increment, next_at = "
                        + (end ? MILLIS + " + :delay" : "0") + " WHERE generation = :generation AND lane = :lane",
                lease.generation()).bind("cursor", end ? "" : cursor).bind("increment", end ? 1 : 0).bind("lane", lane)
                .bindValues(end ? Map.of("delay", pause.toMillis()) : Map.of()).then();
    }

    @Override
    public Mono<List<Work>> known(Lease lease, String after, int size) {
        return guarded(lease, () -> sql("""
                SELECT * FROM arte_ai_search_work WHERE generation = :generation AND task_key > :after
                ORDER BY task_key LIMIT :limit
                """, lease.generation()).bind("after", after).bind("limit", size).map((row, metadata) -> work(row)).all().collectList());
    }

    @Override
    public Mono<List<Work>> pending(Lease lease, int size) {
        return guarded(lease, () -> sql("SELECT * FROM arte_ai_search_work WHERE generation = :generation AND pending = TRUE AND next_at <= "
                        + MILLIS + " ORDER BY next_at, task_key LIMIT :limit", lease.generation())
                .bind("limit", size).map((row, metadata) -> work(row)).all().collectList());
    }

    private static Work work(Row row) {
        return new Work(new Unit(Kind.valueOf(row.get("kind", String.class)), row.get("source_key", String.class)), scope(row),
                Boolean.TRUE.equals(row.get("force_write", Boolean.class)), row.get("failures", Integer.class));
    }

    private static Scope scope(Row row) {
        var tenant = row.get("tenant_id", String.class);
        return tenant == null ? null : new Scope(new ExecutionOwner(tenant, row.get("workspace_id", String.class),
                row.get("subject_id", String.class)), row.get("conversation_id", String.class));
    }

    @Override
    public Mono<Schedule> schedule(Lease lease) {
        return guarded(lease, () -> sql("SELECT " + MILLIS + " AS database_now, MIN(next_at) AS next_at "
                        + "FROM arte_ai_search_work WHERE generation = :generation AND pending = TRUE", lease.generation())
                .map((row, metadata) -> new Schedule(row.get("database_now", Long.class), row.get("next_at", Long.class))).one());
    }

    @Override
    public Mono<List<Entry>> entries(Lease lease, Unit unit) {
        return guarded(lease, () -> sql("""
                SELECT * FROM arte_ai_search_entry WHERE generation = :generation AND task_key = :task ORDER BY entry_key
                """, lease.generation()).bind("task", unit.taskKey()).map((row, metadata) -> entry(row)).all().collectList());
    }

    private static Entry entry(Row row) {
        return new Entry(row.get("entry_key", String.class), new Unit(Kind.valueOf(row.get("kind", String.class)),
                row.get("source_key", String.class)), scope(row), row.get("identity_json", String.class), row.get("fingerprint", String.class),
                row.get("revision", Long.class), row.get("acknowledged", Long.class), Desired.valueOf(row.get("desired", String.class)));
    }

    @Override
    public Mono<Entry> stage(Lease lease, Work work, Scope scope, String identity, String fingerprint, Desired desired) {
        return Mono.defer(() -> {
            var projection = json.read(identity, SearchIndexRecord.class);
            if (projection.searchable() || projection.title() != null || projection.body() != null || projection.contentHash() != null
                    || !projection.owner().equals(scope.owner()) || !projection.conversationId().equals(scope.conversationId()))
                return Mono.error(new IllegalArgumentException("Background identity must not contain text"));
            var id = projection.entryKey();
            return guarded(lease, () -> sql("""
                            SELECT * FROM arte_ai_search_entry WHERE generation = :generation AND entry_key = :id
                            """, lease.generation()).bind("id", id).map((row, metadata) -> entry(row)).one()
                    .flatMap(old -> {
                        if (!old.unit().equals(work.unit()) || !old.scope().equals(scope))
                            return Mono.error(new IllegalStateException("Entry source changed"));
                        if (old.fingerprint().equals(fingerprint) && old.desired() == desired) return Mono.just(old);
                        var value = new Entry(id, work.unit(), scope, identity, fingerprint, Math.incrementExact(old.revision()), old.acknowledged(), desired);
                        return sql("""
                                UPDATE arte_ai_search_entry SET identity_json = :identity, fingerprint = :fingerprint, revision = :revision,
                                    desired = :desired WHERE generation = :generation AND entry_key = :id
                                """, lease.generation()).bind("identity", identity).bind("fingerprint", fingerprint)
                                .bind("revision", value.revision()).bind("desired", desired.name()).bind("id", id).then().thenReturn(value);
                    }).switchIfEmpty(Mono.defer(() -> bindScope(sql("""
                            INSERT INTO arte_ai_search_entry (generation, entry_key, task_key, kind, source_key, owner_key,
                                tenant_id, workspace_id, subject_id, conversation_id, identity_json, fingerprint, revision, acknowledged, desired)
                            VALUES (:generation, :id, :task, :kind, :source, :owner, :tenant, :workspace, :subject, :conversation,
                                :identity, :fingerprint, 1, 0, :desired)
                            """, lease.generation()), scope).bind("id", id).bind("task", work.unit().taskKey()).bind("kind", work.unit().kind().name())
                            .bind("source", work.unit().key()).bind("identity", identity).bind("fingerprint", fingerprint)
                            .bind("desired", desired.name()).then().thenReturn(new Entry(id, work.unit(), scope, identity, fingerprint, 1, 0, desired)))));
        });
    }

    @Override
    public Mono<Void> acknowledge(Lease lease, Entry entry) {
        return guarded(lease, () -> sql("""
                UPDATE arte_ai_search_entry SET acknowledged = :revision
                WHERE generation = :generation AND entry_key = :id AND revision = :revision
                """, lease.generation()).bind("revision", entry.revision()).bind("id", entry.entryKey()).fetch().rowsUpdated()
                .filter(count -> count == 1).switchIfEmpty(Mono.error(LostLease::new)).then());
    }

    @Override
    public Mono<Void> observe(Lease lease, Work work, Scope scope, Disposition disposition) {
        if (scope == null) return Mono.empty();
        return guarded(lease, () -> {
            var update = bindScope(sql("""
                    UPDATE arte_ai_search_work SET source_state = COALESCE(:state, source_state), tenant_id = :tenant, workspace_id = :workspace,
                        subject_id = :subject, conversation_id = :conversation, owner_key = :owner
                    WHERE generation = :generation AND task_key = :task
                    """, lease.generation()), scope).bind("task", work.unit().taskKey());
            return (disposition == null ? update.bindNull("state", String.class) : update.bind("state", disposition.name())).then();
        });
    }

    @Override
    public Mono<Long> prepareActivation(Lease lease) {
        return transactions.required(() -> guard(lease).flatMap(row -> {
            long epoch = Math.incrementExact(Math.abs(row.epoch()));
            return validation(lease, epoch).then(sql("""
                    UPDATE arte_ai_search_checkpoint SET cursor_key = '', rounds = 0, next_at = 0
                    WHERE generation = :generation AND lane IN ('C','T','I','E')
                    """, lease.generation()).then()).thenReturn(epoch);
        }));
    }

    @Override
    public Mono<Void> consumeActivation(Lease lease, long epoch) {
        return transactions.required(() -> guard(lease).flatMap(row -> epoch <= 0 || row.epoch() != epoch
                ? Mono.error(new IllegalStateException("Fresh activation validation required")) : validation(lease, -epoch)));
    }

    private Mono<Void> validation(Lease lease, long epoch) {
        return sql("UPDATE arte_ai_search_generation SET validation_epoch = :epoch WHERE generation = :generation", lease.generation())
                .bind("epoch", epoch).then();
    }

    @Override
    public Mono<Void> complete(Lease lease, Work work, Scope scope) {
        return guarded(lease, () -> bindScope(sql("""
                        UPDATE arte_ai_search_work SET pending = FALSE, force_write = FALSE, failures = 0, error_code = NULL, next_at = 0,
                            tenant_id = :tenant, workspace_id = :workspace, subject_id = :subject, conversation_id = :conversation, owner_key = :owner
                        WHERE generation = :generation AND task_key = :task
                        """, lease.generation()), scope).bind("task", work.unit().taskKey()).then().then(sql("UPDATE arte_ai_search_generation SET last_success_at = "
                        + MILLIS + " WHERE generation = :generation", lease.generation()).then()));
    }

    @Override
    public Mono<Void> fail(Lease lease, Work work, String code, Duration delay) {
        return guarded(lease, () -> delayed(lease, work, "failures = failures + 1, error_code = :code", delay)
                .bind("code", code).then());
    }

    @Override
    public Mono<Void> continueWork(Lease lease, Work work, Duration delay) {
        return guarded(lease, () -> delayed(lease, work, "failures = 0, error_code = NULL", delay).then());
    }

    private DatabaseClient.GenericExecuteSpec delayed(Lease lease, Work work, String changes, Duration delay) {
        return sql("UPDATE arte_ai_search_work SET pending = TRUE, " + changes + ", next_at = " + MILLIS
                + " + :delay WHERE generation = :generation AND task_key = :task", lease.generation())
                .bind("delay", delay.toMillis()).bind("task", work.unit().taskKey());
    }

    @Override
    public Mono<Void> reconcileDiscovered(Lease lease, List<Work> work, String cursor, boolean end, Duration pause) {
        return guarded(lease, () -> Flux.fromIterable(work).concatMap(item -> queue(lease, item.unit(), true), 1).then()
                .then(Mono.defer(() -> guard(lease))).then(Mono.defer(() -> saveCheckpoint(lease, "E", cursor, end, pause))));
    }

    @Override
    public Mono<Status> status(String generation) {
        return transactions.readOnly(() -> statusInSnapshot(generation));
    }

    private Mono<Status> statusInSnapshot(String generation) {
        return generation(generation, false).flatMap(row -> checkpoints(generation).flatMap(lanes -> {
            long rounds = lanes.values().stream().mapToLong(Checkpoint::rounds).min().orElse(0);
            return counts(generation, null, counts -> new Status(generation, state(counts, rounds), counts.pending(),
                    counts.failed(), counts.entries(), rounds, row.success(), counts.missing()));
        })).defaultIfEmpty(new Status(generation, "NOT_READY", 0, 0, 0, 0, null, 0));
    }

    @Override
    public Mono<OwnerStatus> status(String generation, ExecutionOwner owner) {
        return transactions.readOnly(() -> statusInSnapshot(generation).flatMap(overall -> counts(generation, owner, counts -> {
            var state = state(counts, overall.completedRounds());
            if ("SCANNING".equals(state) && "NOT_READY".equals(overall.state())) state = "NOT_READY";
            return new OwnerStatus(owner, state, counts.pending(), counts.failed(), counts.entries(), counts.missing());
        })));
    }

    private String state(Counts counts, long rounds) {
        if (counts.maximum() >= errorThreshold) return "ERROR";
        if (counts.failed() > 0) return "DEGRADED";
        return counts.pending() == 0 && rounds > 0 ? "READY" : "SCANNING";
    }

    private <T> Mono<T> counts(String generation, ExecutionOwner owner, Function<Counts, T> project) {
        String condition = owner == null ? "" : " AND owner_key = :owner";
        var work = sql("""
                        SELECT COALESCE(SUM(CASE WHEN pending = TRUE THEN 1 ELSE 0 END),0) AS pending,
                            COALESCE(SUM(CASE WHEN failures > 0 THEN 1 ELSE 0 END),0) AS failed,
                            COALESCE(SUM(CASE WHEN error_code = 'MISSING_RESULT' THEN 1 ELSE 0 END),0) AS missing,
                            COALESCE(MAX(failures),0) AS maximum
                        FROM arte_ai_search_work WHERE generation = :generation
                        """ + condition, generation);
        var entries = sql("SELECT COUNT(*) FROM arte_ai_search_entry WHERE generation = :generation" + condition, generation);
        if (owner != null) {
            work = work.bind("owner", ownerKey(owner));
            entries = entries.bind("owner", ownerKey(owner));
        }
        var total = entries.mapValue(Long.class).one();
        return work.map((row, metadata) -> new Counts(row.get("pending", Long.class), row.get("failed", Long.class),
                row.get("missing", Long.class), row.get("maximum", Integer.class), 0)).one().flatMap(counts ->
                total.map(entriesCount -> project.apply(new Counts(counts.pending(), counts.failed(), counts.missing(), counts.maximum(), entriesCount))));
    }

    private DatabaseClient.GenericExecuteSpec sql(String statement, String generation) {
        return database.sql(statement).bind("generation", generation);
    }

    private static DatabaseClient.GenericExecuteSpec bindScope(DatabaseClient.GenericExecuteSpec statement, Scope scope) {
        return scope == null ? statement.bindNull("tenant", String.class).bindNull("workspace", String.class)
                .bindNull("subject", String.class).bindNull("conversation", String.class).bindNull("owner", String.class)
                : statement.bind("tenant", scope.owner().tenantId()).bind("workspace", scope.owner().workspaceId())
                .bind("subject", scope.owner().subjectId()).bind("conversation", scope.conversationId()).bind("owner", ownerKey(scope.owner()));
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    /**
     * 数据库中的代次租约与校准凭据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:38 ✾
     */
    private record Generation(String rules, String worker, long fence, long until, long epoch, Long success) {
    }

    /**
     * 同一快照的任务状态数量。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:38 ✾
     */
    private record Counts(long pending, long failed, long missing, int maximum, long entries) {
    }
}
