package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDirectoryService;
import com.arte.app.platform.workspace.WorkspaceDirectoryProperties;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.WorkspaceBrowseQuery;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import org.springframework.r2dbc.connection.init.ScriptStatementFailedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用冻结的旧结构及真实 MySQL 验证迁移、重跑、时区与时间并列分页。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/14 15:28 ✾
 */
@EnabledIfSystemProperty(named = "platform.test.mysql", matches = ".+")
class WorkspaceTimeMigrationIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private final PlatformJson json = new PlatformJson();
    private R2dbcMySqlTestSchema schema;
    private AiR2dbcTestDatabase db;
    private R2dbcRbacIdentityService identities;
    private TrustedActor actor;

    @BeforeEach
    void setup() {
        schema = new R2dbcMySqlTestSchema(System.getProperty("platform.test.mysql"));
        db = schema.database();
        new ResourceDatabasePopulator(
                new FileSystemResource("scripts/arte-platform-identity-ddl-mysql.sql"),
                new FileSystemResource("src/test/resources/workspace-time-legacy-ddl-mysql.sql"))
                .populate(schema.connections()).block(WAIT);
        db.execute("CREATE TABLE arte_rbac_user (id BIGINT PRIMARY KEY, user_name VARCHAR(64), status CHAR, create_time DATETIME(6))");
        db.execute("INSERT INTO arte_rbac_user VALUES (1, 'alice', '1', '2026-10-10 10:00:00')");
        identities = new R2dbcRbacIdentityService(db.client(), db.transactions());
        actor = db.transactions().required(() -> identities.resolveAuthenticatedName("alice")).block(WAIT).actor();
        String subject = actor.principal().subjectId();
        String rules = json.write(DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant("legacy").rules());
        db.execute("INSERT INTO arte_platform_tenant VALUES('legacy','legacy',1,NULL,0,?,0,0,1791600000,123456789,1791600001,999999999)", subject);
        db.execute("INSERT INTO arte_platform_tenant_member VALUES('tm','legacy',?,0,0,0,0)", subject);
        db.execute("""
                INSERT INTO arte_platform_tenant_policy (tenant_id, rules, members_may_create_workspace, policy_schema_version, role_preset_version, version)
                VALUES ('legacy',?,0,1,1,0)
                """, rules);
        for (String id : List.of("a", "b", "c")) {
            // a/b 在截断后并列；c 位于纪元之前，用于避免 FROM_UNIXTIME 的范围和会话时区依赖。
            long seconds = id.equals("c") ? -1 : 1791600000;
            int nanos = id.equals("a") ? 123456999 : id.equals("b") ? 123456001 : 999999999;
            db.execute("INSERT INTO arte_platform_workspace VALUES('legacy',?,?, '',0,?,0,0,?,?,?,?)",
                    id, id, subject, seconds, nanos, seconds, nanos);
            db.execute("INSERT INTO arte_platform_workspace_member SELECT ?,tenant_id,id,?,SHA2(?,256),created_sec,created_nano,0,0,0,0 FROM arte_platform_workspace WHERE id=?",
                    "member-" + id, subject, subject, id);
            db.execute("INSERT INTO arte_platform_workspace_policy VALUES ('legacy',?,?,1,1,0)", id, rules);
        }
        // 原始字符串不解析也不重写，迁移前后按字节比较。
        db.execute("INSERT INTO arte_platform_command VALUES('legacy-command',SHA2('command',256),?,'legacy','a','workspace:rename','key','digest','workspace:view:v1',?,0)",
                subject, "{\"acceptedAt\":\"2026-10-09T00:00:00.123456789Z\"}");
        db.execute("INSERT INTO arte_platform_outbox(id,event_type,event,occurred_sec,occurred_nano,state,attempts) VALUES('event','workspace:changed',?,1791600000,123456789,0,0)",
                "{\"occurredAt\":\"2026-10-09T00:00:00.123456789Z\"}");
        db.execute("INSERT INTO arte_platform_audit VALUES('audit',?,'legacy','a','workspace:changed','legacy-command','',1791600000,123456789)", subject);
    }

    @AfterEach
    void cleanup() {
        if (schema != null) schema.close();
    }

    private void migrate() throws Exception {
        String sql = Files.readString(Path.of("scripts", "arte-platform-workspace-time-micros-migration-mysql.sql"))
                .replaceAll("(?m)^\\h*DELIMITER\\s*(?:\\$\\$|;)\\h*$", "")
                .replaceFirst("(?i)SET\\s+time_zone = '\\+00:00';", java.util.regex.Matcher.quoteReplacement("SET time_zone = '+00:00'$$"));
        var script = new ResourceDatabasePopulator(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
        script.setSeparator("$$");
        Mono.usingWhen(Mono.from(schema.connections().create()), connection ->
                Flux.from(connection.createStatement("SET @arte_workspace_time_migration_confirmed=1").execute())
                        .concatMap(Result::getRowsUpdated).then(script.populate(connection)), Connection::close).block(WAIT);
    }

    @Test
    void migrationPreservesDataHistoryAndStableScanAcrossTruncationTies() throws Exception {
        var receipts = db.sql("SELECT * FROM arte_platform_command").fetch().all().collectList();
        var events = db.sql("SELECT * FROM arte_platform_outbox").fetch().all().collectList();
        var audits = db.sql("SELECT * FROM arte_platform_audit").fetch().all().collectList();
        var savedReceipts = receipts.block(WAIT);
        var savedEvents = events.block(WAIT);
        var savedAudits = audits.block(WAIT);
        migrate();
        migrate();
        assertEquals(savedReceipts, receipts.block(WAIT));
        assertEquals(savedEvents, events.block(WAIT));
        assertEquals(savedAudits, audits.block(WAIT));

        var directory = new R2dbcWorkspaceDirectoryService(db.client(), db.transactions(), identities, json, Clock.systemUTC(),
                new WorkspaceDirectoryProperties(2, 2, 1, Duration.ofSeconds(2)));
        var seen = new ArrayList<String>();
        var boundaries = new ArrayList<Instant>();
        WorkspaceCandidateKey boundary = null;
        var query = new WorkspaceBrowseQuery(1, "", "legacy");
        do {
            var page = directory.browseAccessible(actor, query, boundary).block(WAIT);
            seen.addAll(page.records().stream().map(workspace -> workspace.scope().workspaceId()).toList());
            boundary = page.nextBoundary();
            if (boundary != null) boundaries.add(boundary.createdAt());
        } while (boundary != null);
        assertEquals(List.of("a", "b", "c"), seen);
        var tied = Instant.ofEpochSecond(1791600000, 123456000);
        assertEquals(List.of(tied, tied), boundaries);
        assertEquals(Instant.parse("1969-12-31T23:59:59.999999Z"), workspaceCreatedAt("c"));
        assertEquals(0L, db.scalar("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name IN ('arte_platform_tenant','arte_platform_workspace','arte_platform_workspace_member')
                AND RIGHT(column_name, 5) = '_nano'
                """, Long.class));
        assertThrows(DataIntegrityViolationException.class, () -> db.execute(
                "UPDATE arte_platform_workspace_member SET workspace_created_at=TIMESTAMPADD(MICROSECOND,1,workspace_created_at) WHERE workspace_id='a'"));
        var invalidTime = assertThrows(DataAccessException.class, () -> db.execute(
                "UPDATE arte_platform_workspace SET updated_at=TIMESTAMPADD(MICROSECOND,-1,created_at) WHERE id='a'"));
        assertEquals(3819, assertInstanceOf(R2dbcException.class, invalidTime.getRootCause()).getErrorCode());
    }

    private Instant workspaceCreatedAt(String workspaceId) {
        var access = new R2dbcWorkspaceAccessStore(db.client(), db.transactions(), json, Clock.systemUTC());
        return db.transactions().readOnly(() -> access.displaySnapshot(actor.principal(), new Scope("legacy", workspaceId)))
                .block(WAIT).workspace().createdAt();
    }

    @Test
    void utcMappingDoesNotDependOnJvmOrDatabaseSessionTimeZone() throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
            migrate();
            var sessionValue = Mono.usingWhen(Mono.from(schema.connections().create()), connection ->
                    Flux.from(connection.createStatement("SET time_zone='+08:00'").execute())
                            .concatMap(Result::getRowsUpdated)
                            .thenMany(Flux.from(connection.createStatement("SELECT created_at FROM arte_platform_workspace WHERE id='a'").execute())
                                    .concatMap(result -> result.map((row, metadata) -> row.get(0, LocalDateTime.class))))
                            .single(), Connection::close).block(WAIT);
            var expected = Instant.ofEpochSecond(1791600000, 123456000);
            assertEquals(expected, PlatformUtcTimes.decode(sessionValue));
            assertEquals(expected, workspaceCreatedAt("a"));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void invalidLegacyTimeIsRejectedBeforeAnyColumnConversion() {
        db.execute("UPDATE arte_platform_tenant SET created_nano=-1 WHERE id='legacy'");
        assertThrows(ScriptStatementFailedException.class, this::migrate);
        assertEquals(0L, db.scalar("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='arte_platform_tenant' AND column_name='created_at'", Long.class));
        assertEquals(3L, db.scalar("SELECT COUNT(*) FROM arte_platform_workspace", Long.class));
    }

    @Test
    void partiallyAddedColumnsCanBeRecoveredWithoutChangingRecordCounts() throws Exception {
        db.execute("ALTER TABLE arte_platform_workspace ADD COLUMN created_at DATETIME(6) NULL");
        migrate();
        assertEquals(3L, db.scalar("SELECT COUNT(*) FROM arte_platform_workspace", Long.class));
        assertEquals(3L, db.scalar("SELECT COUNT(*) FROM arte_platform_workspace_member", Long.class));
    }
}
