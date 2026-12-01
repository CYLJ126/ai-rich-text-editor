package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcPersonalWorkspaceService;
import com.arte.app.platform.workspace.R2dbcWorkspaceDefaultScopeStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDirectoryService;
import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService;
import com.arte.app.platform.workspace.WorkspaceDefaultScopeStore;
import com.arte.app.platform.workspace.WorkspaceDirectoryBrowser;
import com.arte.app.platform.workspace.WorkspaceDirectoryProperties;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.WorkspaceBrowseQuery;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.utils.ContentDigests;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.ColumnMetadata;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.Result;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import io.r2dbc.spi.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opt-in, isolated service-level baseline; never runs against the application's database.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/14 11:55 ✾
 */
@EnabledIfSystemProperty(named = "platform.workspace.baseline", matches = "true")
class WorkspaceDirectoryBaselineTest {
    private static final String SAMPLE = WorkspaceDirectoryBaselineTest.class.getName();
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final Duration FIXTURE_WAIT = Duration.ofSeconds(Long.getLong("platform.workspace.baseline.fixture-timeout-seconds", 120));
    private static final Pattern PREFERENCE_TABLE = Pattern.compile("\\bFROM\\s+`?arte_platform_workspace_preference`?(?=\\s|$)",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> DEFAULT_SCOPE_COLUMNS = List.of("default_tenant_id", "default_workspace_id");

    @Test
    void recordDirectoryBaseline() throws Exception {
        String mysql = Objects.requireNonNull(System.getProperty("platform.test.mysql"), "A dedicated test MySQL is required");
        String redisAddress = Objects.requireNonNull(System.getProperty("platform.test.redis"));
        String prefix = "arte:workspace-baseline:" + UUID.randomUUID() + ":";
        if (!mysql.matches("r2dbc:mysql://(127\\.0\\.0\\.1|localhost):[0-9]+/mysql(?:\\?.*)?")) {
            throw new IllegalArgumentException("Expected an isolated localhost MySQL admin URL");
        }
        String schema = "workspace_baseline_" + UUID.randomUUID().toString().replace("-", "");
        String password = System.getenv().getOrDefault("ARTE_R4_MYSQL_ADMIN_PASSWORD", "platform-test");
        AiR2dbcTestDatabase admin = AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.mysql(mysql, "root", password));
        try (AutoCloseable dropSchema = () -> dropSchema(admin, schema)) {
            System.out.println("WORKSPACE_BASELINE_PHASE phase=create-schema");
            admin.sql("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin").then().block(FIXTURE_WAIT);
            System.out.println("WORKSPACE_BASELINE_PHASE phase=connect-redis");
            Config redisConfig = new Config();
            redisConfig.useSingleServer().setAddress(redisAddress).setConnectionMinimumIdleSize(1)
                    .setConnectionPoolSize(8).setSubscriptionConnectionMinimumIdleSize(1);
            RedissonClient redis = Redisson.create(redisConfig);
            try (AutoCloseable shutdownRedis = redis::shutdown;
                 AutoCloseable deleteCursors = () -> redis.getKeys().deleteByPattern(prefix + "*")) {
                String databaseUrl = mysql.replaceFirst("/mysql(?=\\?|$)", "/" + schema);
                ConnectionFactory connections = AiR2dbcTestDatabase.mysql(databaseUrl, "root", password);
                recordSamples(schema, prefix, redis, connections);
            }
        }
    }

    private static void dropSchema(AiR2dbcTestDatabase admin, String schema) {
        System.out.println("WORKSPACE_BASELINE_PHASE phase=drop-schema");
        admin.sql("DROP DATABASE IF EXISTS " + schema).then().block(FIXTURE_WAIT);
        System.out.println("WORKSPACE_BASELINE_PHASE phase=cleanup-complete");
    }

    private static void recordSamples(String schema, String prefix, RedissonClient redis, ConnectionFactory connections) throws Exception {
        int workers = Integer.getInteger("platform.workspace.baseline.workers", 8);
        int requests = Integer.getInteger("platform.workspace.baseline.requests", 32);
        assertTrue(workers > 0 && workers <= 128 && requests >= 32 && requests <= 1000);
        ConnectionPool pool = new ConnectionPool(ConnectionPoolConfiguration.builder(connections).initialSize(workers)
                .maxSize(workers).maxAcquireTime(Duration.ofSeconds(5)).build());
        Scheduler scheduler = Schedulers.newBoundedElastic(workers, 128, "workspace-baseline");
        try (AutoCloseable disposeScheduler = scheduler::dispose;
             AutoCloseable disposePool = pool::dispose) {
            System.out.println("WORKSPACE_BASELINE_PHASE phase=initialize-fixture");
            pool.warmup().block(FIXTURE_WAIT);
            AiR2dbcTestDatabase setup = AiR2dbcTestDatabase.connect(pool);
            PlatformJson json = new PlatformJson();
            LocalDateTime created = LocalDateTime.of(2025, 1, 1, 0, 0);
            Authentication login = ManagementHttpHarness.login(1L, "alice", created);
            Scope base = initialize(setup, json, login, created);
            AiR2dbcTestDatabase database = AiR2dbcTestDatabase.connect(new MeasuredConnections(pool));
            WorkspaceDefaultScopeStore defaultScopes = new R2dbcWorkspaceDefaultScopeStore(database.client());
            R2dbcWorkspaceDirectoryService directory = new R2dbcWorkspaceDirectoryService(database.client(), database.transactions(),
                    new R2dbcRbacIdentityService(database.client(), database.transactions()), json,
                    Clock.systemUTC(), new WorkspaceDirectoryProperties(null, null, null, null), defaultScopes);
            String subject = directory.directoryActor(login).block(WAIT).principal().subjectId();
            System.out.println("WORKSPACE_BASELINE_PHASE phase=verify-snapshot");
            verifyDefaultScopeSnapshot(AiR2dbcTestDatabase.connect(connections), database, defaultScopes, subject, base);
            WorkspaceCursorStore delegate = new RedisWorkspaceCursorStore(redis.reactive(), json, Duration.ofMinutes(10), prefix);
            WorkspaceDirectoryBrowser browser = new WorkspaceDirectoryBrowser(directory, measuredCursors(delegate));
            String mode = System.getProperty("platform.workspace.baseline.mode", "legacy");
            assertTrue(Set.of("legacy", "browse").contains(mode));
            System.out.println("WORKSPACE_BASELINE_PHASE phase=sample-directory");
            List<Map<String, Object>> output = new ArrayList<>();
            for (int count : Arrays.stream(System.getProperty("platform.workspace.baseline.sizes", "100,1000,10000").split(","))
                    .mapToInt(Integer::parseInt).toArray()) {
                assertTrue(count >= 100 && count <= 100000 && count % 100 == 0);
                seed(setup, base, subject, count);
                for (int visiblePercent : new int[]{100, 10}) {
                    setup.execute("UPDATE arte_platform_workspace_member SET state=CASE WHEN MOD(CAST(SUBSTRING(workspace_id,6) AS UNSIGNED),100)<? THEN 0 ELSE 1 END WHERE workspace_id LIKE 'bench%'", visiblePercent);
                    for (int concurrency : new int[]{1, 8, 32}) {
                        // Warm both the scheduling and connection paths before collecting samples.
                        for (int i = 0; i < 2; i++) {
                            read(mode, directory, browser, login, count, visiblePercent, new Sample()).subscribeOn(scheduler).block(WAIT);
                        }
                        List<Sample> samples = new ArrayList<>();
                        for (int offset = 0; offset < requests; offset += concurrency) {
                            List<CompletableFuture<Sample>> pending = new ArrayList<>();
                            for (int i = 0; i < Math.min(concurrency, requests - offset); i++) {
                                Sample sample = new Sample();
                                pending.add(read(mode, directory, browser, login, count, visiblePercent, sample)
                                        .subscribeOn(scheduler).contextWrite(context -> context.put(SAMPLE, sample)).toFuture());
                            }
                            for (CompletableFuture<Sample> future : pending) {
                                samples.add(future.get(5, TimeUnit.MINUTES));
                            }
                        }
                        assertTrue(samples.stream().allMatch(sample -> sample.sqlCount > 0
                                && sample.candidateBatches > 0 && sample.candidateRowsFetched > 0));
                        for (Sample sample : samples) {
                            assertEquals(1, sample.defaultScopeQueries, "Default workspace queries per directory request");
                            assertEquals(DEFAULT_SCOPE_COLUMNS, sample.defaultScopeColumns, "Default workspace query projection");
                        }
                        Map<String, Object> scenario = new LinkedHashMap<>();
                        scenario.put("candidates", count + 1);
                        scenario.put("visiblePercentOfSeeded", visiblePercent);
                        scenario.put("concurrency", concurrency);
                        scenario.put("samples", samples);
                        output.add(scenario);
                        System.out.printf("WORKSPACE_BASELINE candidates=%d visible=%d%% concurrency=%d medianMs=%.3f sql=%d redis=%d%n",
                                count + 1, visiblePercent, concurrency,
                                samples.stream().mapToDouble(s -> s.totalMs).sorted().toArray()[samples.size() / 2],
                                samples.getFirst().sqlCount, samples.getFirst().redisReads + samples.getFirst().redisWrites);
                    }
                }
            }
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("kind", "workspace-directory-service-baseline");
            report.put("mode", mode);
            report.put("databaseAccess", "r2dbc");
            report.put("defaultScopeReader", "database-client");
            report.put("browseBudget", Map.of("batchSize", 100, "maxCandidates", 200, "maxBatches", 4,
                    "maxWorkTimeMs", 1000, "initialBatch", "min(size*2,batchSize)"));
            report.put("observedAt", Instant.now().toString());
            report.put("javaVersion", System.getProperty("java.version"));
            report.put("sqlDebugLogging", false);
            report.put("mysqlVersion", setup.scalar("SELECT VERSION()", String.class));
            report.put("workers", workers);
            report.put("queueCapacityPerWorker", 128);
            report.put("connectionPoolSize", workers);
            report.put("requestsPerScenario", requests);
            report.put("page", Map.of("current", 1, "size", 20));
            report.put("scenarios", output);
            report.put("candidateExplain", rows(setup, "EXPLAIN SELECT m.tenant_id,m.workspace_id,m.workspace_created_at FROM arte_platform_workspace_member m WHERE m.subject_digest=? AND m.subject_id=? ORDER BY m.workspace_created_at DESC,m.tenant_id,m.workspace_id LIMIT 101", ContentDigests.sha256(subject), subject));
            report.put("indexSizes", rows(setup, "SELECT table_name,index_name,stat_value AS pages FROM mysql.innodb_index_stats WHERE database_name=? AND stat_name='size'", schema));
            Path destination = Path.of(System.getProperty("platform.workspace.baseline.output", "target/workspace-directory-baseline.json"));
            Files.createDirectories(destination.toAbsolutePath().getParent());
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(destination.toFile(), report);
            System.out.println("WORKSPACE_BASELINE_PHASE phase=report-written");
        }
    }

    private static void verifyDefaultScopeSnapshot(AiR2dbcTestDatabase setup, AiR2dbcTestDatabase database,
                                                   WorkspaceDefaultScopeStore store, String subject, Scope expected) {
        Optional<Scope> original = Optional.of(expected);
        Mono<Optional<Scope>> read = database.transactions().readOnly(() -> store.findDefaultScope(subject)
                .doOnNext(scope -> assertEquals(original, scope))
                .then(setup.sql("DELETE FROM arte_platform_workspace_preference WHERE subject_id = ?", subject).fetch().rowsUpdated())
                .doOnNext(count -> assertEquals(1L, count))
                .then(Mono.defer(() -> store.findDefaultScope(subject))));
        assertEquals(original, read.block(WAIT), "The caller's snapshot must survive the deletion on another connection");
        assertEquals(Optional.empty(), database.transactions().readOnly(() -> store.findDefaultScope(subject)).block(WAIT),
                "The next snapshot must see the missing preference");
        setup.execute("""
                INSERT INTO arte_platform_workspace_preference (subject_id, default_tenant_id, default_workspace_id, favorites, version)
                VALUES (?, ?, ?, '{"scopes":[]}', 0)
                """, subject, expected.tenantId(), expected.workspaceId());
    }

    private static Scope initialize(AiR2dbcTestDatabase database, PlatformJson json, Authentication login, LocalDateTime created) throws IOException {
        System.out.println("WORKSPACE_BASELINE_PHASE phase=populate-schema");
        new ResourceDatabasePopulator(
                AppSchemaSql.IDENTITY.resource(),
                AppSchemaSql.WORKSPACE.resource(),
                AppSchemaSql.PERSONAL_POLICY_TEMPLATE.resource())
                .populate(database.client().getConnectionFactory()).block(FIXTURE_WAIT);
        System.out.println("WORKSPACE_BASELINE_PHASE phase=seed-personal-workspace");
        database.execute("CREATE TABLE arte_rbac_user(id BIGINT PRIMARY KEY,user_name VARCHAR(64) UNIQUE,status CHAR(1),create_time DATETIME(6) NOT NULL)");
        database.execute("INSERT INTO arte_rbac_user VALUES (1, 'alice', '1', ?)", created);
        DatabaseClient client = database.client();
        R2dbcPublicTransactionRunner tx = database.transactions();
        Clock clock = Clock.systemUTC();
        DefaultWorkspacePolicies defaults = DefaultWorkspacePolicies.conservativePersonalDefaults();
        PlatformIdGenerator ids = () -> UUID.randomUUID().toString();
        R2dbcRbacIdentityService identities = new R2dbcRbacIdentityService(client, tx);
        R2dbcCommandReceiptStore receipts = new R2dbcCommandReceiptStore(client, tx, json);
        R2dbcPublicOutboxStore outbox = new R2dbcPublicOutboxStore(client, tx);
        R2dbcWorkspaceWriteService writes = new R2dbcWorkspaceWriteService(client, tx, identities, receipts, outbox, json, ids, clock, defaults, List.of());
        return new R2dbcPersonalWorkspaceService(client, tx, identities, receipts, writes, outbox, defaults, json, ids, clock)
                .initialize(login, new CommandMeta("benchmark-workspace", "benchmark")).block(WAIT).value().workspace().scope();
    }

    private static Mono<Sample> read(String mode, R2dbcWorkspaceDirectoryService directory, WorkspaceDirectoryBrowser browser,
                                     Authentication login, int count, int visiblePercent, Sample sample) {
        return Mono.defer(() -> {
            sample.queueMs = millis(System.nanoTime() - sample.submitted);
            long visible = 1L + count * visiblePercent / 100;
            Mono<Integer> size;
            if (mode.equals("browse")) {
                size = browser.browse(login, null, new WorkspaceBrowseQuery(20, "")).map(page -> {
                    assertTrue(page.records().size() <= Math.min(20, visible));
                    assertTrue(sample.candidateBatches <= 4);
                    assertTrue(sample.candidateRowsFetched <= 204);
                    assertTrue(page.exhausted() || page.nextCursor() != null);
                    return page.records().size();
                });
            } else {
                size = directory.listAccessible(login, new PageQuery(1, 20)).map(page -> {
                    assertEquals(visible, page.total());
                    assertEquals(Math.min(20, visible), page.records().size());
                    return page.records().size();
                });
            }
            return size.map(records -> {
                sample.returnedRecords = records;
                sample.totalMs = millis(System.nanoTime() - sample.submitted);
                return sample;
            });
        });
    }

    private static WorkspaceCursorStore measuredCursors(WorkspaceCursorStore delegate) {
        return new WorkspaceCursorStore() {
            public Mono<String> saveTenant(TenantCursor cursor) {
                return delegate.saveTenant(cursor);
            }

            public Mono<TenantCursor> loadTenant(String token) {
                return delegate.loadTenant(token);
            }

            public Mono<String> save(Cursor cursor) {
                return Mono.deferContextual(context -> {
                    context.<Sample>getOrEmpty(SAMPLE).ifPresent(sample -> sample.redisWrites++);
                    return delegate.save(cursor);
                });
            }

            public Mono<Cursor> load(String token) {
                return Mono.deferContextual(context -> {
                    context.<Sample>getOrEmpty(SAMPLE).ifPresent(sample -> sample.redisReads++);
                    return delegate.load(token);
                });
            }
        };
    }

    private static void seed(AiR2dbcTestDatabase database, Scope base, String subject, int count) {
        database.execute("DELETE FROM arte_platform_workspace_policy WHERE workspace_id LIKE 'bench%'");
        database.execute("DELETE FROM arte_platform_workspace_member WHERE workspace_id LIKE 'bench%'");
        database.execute("DELETE FROM arte_platform_workspace WHERE id LIKE 'bench%'");
        List<Object[]> workspaces = new ArrayList<>();
        List<Object[]> members = new ArrayList<>();
        List<Object[]> policies = new ArrayList<>();
        String digest = ContentDigests.sha256(subject);
        for (int i = 0; i < count; i++) {
            String id = "bench%08d".formatted(i);
            LocalDateTime at = LocalDateTime.ofInstant(Instant.ofEpochSecond(1_797_000_000L - i / 100, 123456000), ZoneOffset.UTC);
            workspaces.add(new Object[]{base.tenantId(), id, id, subject, at, at});
            members.add(new Object[]{id, subject, digest, base.tenantId(), id});
            policies.add(new Object[]{id, base.tenantId(), base.workspaceId()});
        }
        insertBatch(database, """
                INSERT INTO arte_platform_workspace(tenant_id,id,name,description,state,created_by,version,auth_epoch,created_at,updated_at)
                VALUES(?,?,?,'',0,?,0,0,?,?)
                """, workspaces);
        insertBatch(database, """
                INSERT INTO arte_platform_workspace_member(id,tenant_id,workspace_id,subject_id,subject_digest,workspace_created_at,role,state,generation,version)
                SELECT ?,tenant_id,id,?,?,created_at,2,0,0,0 FROM arte_platform_workspace WHERE tenant_id=? AND id=?
                """, members);
        insertBatch(database, """
                INSERT INTO arte_platform_workspace_policy(tenant_id,workspace_id,rules,policy_schema_version,role_preset_version,version)
                SELECT tenant_id,?,rules,policy_schema_version,role_preset_version,0
                FROM arte_platform_workspace_policy WHERE tenant_id=? AND workspace_id=?
                """, policies);
        database.execute("ANALYZE TABLE arte_platform_workspace, arte_platform_workspace_member");
    }

    private static void insertBatch(AiR2dbcTestDatabase database, String sql, List<Object[]> rows) {
        database.client().inConnectionMany(connection -> {
            Statement statement = connection.createStatement(sql);
            Iterator<Object[]> entries = rows.iterator();
            while (entries.hasNext()) {
                Object[] args = entries.next();
                for (int i = 0; i < args.length; i++) {
                    statement.bind(i, args[i]);
                }
                if (entries.hasNext()) {
                    statement.add();
                }
            }
            return Flux.from(statement.execute()).concatMap(Result::getRowsUpdated);
        }).then().block(Duration.ofMinutes(5));
    }

    private static List<Map<String, Object>> rows(AiR2dbcTestDatabase database, String sql, Object... parameters) {
        return database.sql(sql, parameters).fetch().all().collectList().block(WAIT);
    }

    private record MeasuredConnections(ConnectionFactory delegate) implements ConnectionFactory {
        @Override
        public Mono<Connection> create() {
            return Mono.deferContextual(context -> {
                long start = System.nanoTime();
                Sample sample = context.<Sample>getOrEmpty(SAMPLE).orElse(null);
                return Mono.from(delegate.create()).map(connection -> {
                    if (sample == null) {
                        return connection;
                    }
                    sample.connectionMs += millis(System.nanoTime() - start);
                    return wrap(Connection.class, (proxy, method, args) -> {
                        Object result = invoke(connection, method, args);
                        if (!method.getName().equals("createStatement")) {
                            return result;
                        }
                        return measuredStatement((Statement) result, (String) args[0], sample);
                    });
                });
            });
        }

        @Override
        public ConnectionFactoryMetadata getMetadata() {
            return delegate.getMetadata();
        }
    }

    private static Statement measuredStatement(Statement statement, String sql, Sample sample) {
        boolean candidates = sql.contains("SELECT tenant_id, workspace_id, workspace_created_at");
        boolean preference = PREFERENCE_TABLE.matcher(sql).find();
        Consumer<RowMetadata> observeRow = candidates ? metadata -> sample.candidateRowsFetched++
                : preference ? metadata -> sample.defaultScopeColumns = metadata.getColumnMetadatas().stream()
                        .map(ColumnMetadata::getName).sorted().toList()
                : null;
        return wrap(Statement.class, (proxy, method, args) -> {
            if (method.getName().equals("execute")) {
                return Flux.defer(() -> {
                    sample.sqlCount++;
                    if (candidates) {
                        sample.candidateBatches++;
                    }
                    if (preference) {
                        sample.defaultScopeQueries++;
                    }
                    long start = System.nanoTime();
                    return Flux.from(statement.execute())
                            .map(result -> observeRow == null ? result : measuredResult(result, observeRow))
                            .doOnComplete(() -> sample.sqlMs += millis(System.nanoTime() - start));
                });
            }
            Object value = invoke(statement, method, args);
            return value == statement ? proxy : value;
        });
    }

    @SuppressWarnings("unchecked")
    private static Result measuredResult(Result result, Consumer<RowMetadata> observeRow) {
        return wrap(Result.class, (proxy, method, args) -> {
            if (method.getName().equals("map") && args[0] instanceof BiFunction<?, ?, ?> mapping) {
                return result.map((row, metadata) -> {
                    observeRow.accept(metadata);
                    return ((BiFunction<Row, RowMetadata, ?>) mapping).apply(row, metadata);
                });
            }
            if (method.getName().equals("map") && args[0] instanceof Function<?, ?> mapping) {
                return result.map(readable -> {
                    if (readable instanceof Row row) {
                        observeRow.accept(row.getMetadata());
                    }
                    return ((Function<Object, ?>) mapping).apply(readable);
                });
            }
            return invoke(result, method, args);
        });
    }

    private static <T> T wrap(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static Object invoke(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    public static final class Sample {
        private final long submitted = System.nanoTime();
        public double totalMs, queueMs, sqlMs, connectionMs;
        public long sqlCount, redisReads, redisWrites, candidateBatches, candidateRowsFetched, returnedRecords;
        public int defaultScopeQueries;
        public List<String> defaultScopeColumns = List.of();
    }
}
