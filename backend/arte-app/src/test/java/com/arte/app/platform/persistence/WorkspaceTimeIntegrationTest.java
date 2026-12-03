package com.arte.app.platform.persistence;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDefaultScopeStore;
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
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.connection.init.ResourceDatabasePopulator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用新库 DDL 和真实 MySQL 验证微秒时间映射、并列分页和时间约束。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/14 15:28 ✾
 */
@EnabledIfSystemProperty(named = "platform.test.mysql", matches = ".+")
class WorkspaceTimeIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final Instant TIED_CREATED_AT = Instant.ofEpochSecond(1791600000, 123456000);
    private static final Instant PRE_EPOCH_CREATED_AT = Instant.parse("1969-12-31T23:59:59.999999Z");
    private final PlatformJson json = new PlatformJson();
    private R2dbcMySqlTestSchema schema;
    private AiR2dbcTestDatabase db;
    private R2dbcRbacIdentityService identities;
    private TrustedActor actor;

    @BeforeEach
    void setup() throws Exception {
        schema = new R2dbcMySqlTestSchema(System.getProperty("platform.test.mysql"));
        db = schema.database();
        new ResourceDatabasePopulator(
                AppSchemaSql.IDENTITY.resource(),
                AppSchemaSql.WORKSPACE.resource())
                .populate(schema.connections()).block(WAIT);
        db.execute("CREATE TABLE arte_rbac_user (id BIGINT PRIMARY KEY, user_name VARCHAR(64), status CHAR, create_time DATETIME(6))");
        db.execute("INSERT INTO arte_rbac_user VALUES (1, 'alice', '1', '2026-10-10 10:00:00')");
        identities = new R2dbcRbacIdentityService(db.client(), db.transactions());
        actor = db.transactions().required(() -> identities.resolveAuthenticatedName("alice")).block(WAIT).actor();
        String subject = actor.principal().subjectId();
        String rules = json.write(DefaultWorkspacePolicies.conservativePersonalDefaults().personalTenant("tenant").rules());
        LocalDateTime tenantCreatedAt = LocalDateTime.ofInstant(PRE_EPOCH_CREATED_AT, ZoneOffset.UTC);
        db.execute("""
                INSERT INTO arte_platform_tenant
                    (id, name, type, state, created_by, version, auth_epoch, created_at, updated_at)
                VALUES ('tenant', 'tenant', 1, 0, ?, 0, 0, ?, ?)
                """, subject, tenantCreatedAt, tenantCreatedAt);
        db.execute("INSERT INTO arte_platform_tenant_member VALUES('tm','tenant',?,0,0,0,0)", subject);
        db.execute("""
                INSERT INTO arte_platform_tenant_policy (tenant_id, rules, members_may_create_workspace, policy_schema_version, role_preset_version, version)
                VALUES ('tenant',?,0,1,1,0)
                """, rules);
        for (String id : List.of("a", "b", "c")) {
            Instant createdAt = id.equals("c") ? PRE_EPOCH_CREATED_AT : TIED_CREATED_AT;
            LocalDateTime utcCreatedAt = LocalDateTime.ofInstant(createdAt, ZoneOffset.UTC);
            db.execute("""
                    INSERT INTO arte_platform_workspace
                        (tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at)
                    VALUES ('tenant', ?, ?, '', 0, ?, 0, 0, ?, ?)
                    """, id, id, subject, utcCreatedAt, utcCreatedAt);
            db.execute("""
                    INSERT INTO arte_platform_workspace_member
                        (id, tenant_id, workspace_id, subject_id, subject_digest, workspace_created_at, role, state, generation, version)
                    SELECT ?, tenant_id, id, ?, SHA2(?,256), created_at, 0, 0, 0, 0
                    FROM arte_platform_workspace WHERE id=?
                    """, "member-" + id, subject, subject, id);
            db.execute("INSERT INTO arte_platform_workspace_policy VALUES ('tenant',?,?,1,1,0)", id, rules);
        }
    }

    @AfterEach
    void cleanup() {
        if (schema != null) schema.close();
    }

    @Test
    void stableScanAcrossTimestampTiesAndEnforcesTimeConstraints() {
        R2dbcWorkspaceDirectoryService directory = new R2dbcWorkspaceDirectoryService(db.client(), db.transactions(), identities, json, Clock.systemUTC(),
                new WorkspaceDirectoryProperties(2, 2, 1, Duration.ofSeconds(2)), new R2dbcWorkspaceDefaultScopeStore(db.client()));
        var seen = new ArrayList<String>();
        var boundaries = new ArrayList<Instant>();
        WorkspaceCandidateKey boundary = null;
        var query = new WorkspaceBrowseQuery(1, "", "tenant");
        do {
            var page = directory.browseAccessible(actor, query, boundary).block(WAIT);
            seen.addAll(page.records().stream().map(workspace -> workspace.scope().workspaceId()).toList());
            boundary = page.nextBoundary();
            if (boundary != null) boundaries.add(boundary.createdAt());
        } while (boundary != null);
        assertEquals(List.of("a", "b", "c"), seen);
        assertEquals(List.of(TIED_CREATED_AT, TIED_CREATED_AT), boundaries);
        assertEquals(PRE_EPOCH_CREATED_AT, workspaceCreatedAt("c"));
        assertThrows(DataIntegrityViolationException.class, () -> db.execute(
                "UPDATE arte_platform_workspace_member SET workspace_created_at=TIMESTAMPADD(MICROSECOND,1,workspace_created_at) WHERE workspace_id='a'"));
        var invalidTime = assertThrows(DataAccessException.class, () -> db.execute(
                "UPDATE arte_platform_workspace SET updated_at=TIMESTAMPADD(MICROSECOND,-1,created_at) WHERE id='a'"));
        assertEquals(3819, assertInstanceOf(R2dbcException.class, invalidTime.getRootCause()).getErrorCode());
    }

    @Test
    void showsPersonalHostAndDefaultOnlyForVisibleWorkspaces() {
        String alice = actor.principal().subjectId();
        db.execute("UPDATE arte_platform_tenant SET type = 0, personal_subject_id = ? WHERE id = 'tenant'", alice);
        db.execute("UPDATE arte_platform_workspace SET name = '个人空间' WHERE tenant_id = 'tenant'");
        db.execute("""
                INSERT INTO arte_platform_workspace_preference
                    (subject_id, default_tenant_id, default_workspace_id, favorites, version)
                VALUES (?, 'tenant', 'a', '{"scopes":[]}', 0)
                """, alice);
        db.execute("INSERT INTO arte_rbac_user VALUES (2, 'bob', '1', '2026-10-10 10:00:00')");
        var member = db.transactions().required(() -> identities.resolveAuthenticatedName("bob")).block(WAIT).actor();
        String bob = member.principal().subjectId();
        db.execute("INSERT INTO arte_platform_tenant_member VALUES('bob-tm','tenant',?,2,0,0,0)", bob);
        db.execute("""
                INSERT INTO arte_platform_workspace_member
                    (id, tenant_id, workspace_id, subject_id, subject_digest, workspace_created_at, role, state, generation, version)
                SELECT CONCAT('bob-', id), tenant_id, id, ?, SHA2(?,256), created_at, 2, 0, 0, 0
                FROM arte_platform_workspace WHERE tenant_id = 'tenant' AND id IN ('a', 'b')
                """, bob, bob);
        var directory = new R2dbcWorkspaceDirectoryService(db.client(), db.transactions(), identities, json, Clock.systemUTC(),
                new WorkspaceDirectoryProperties(8, 8, 2, Duration.ofSeconds(2)), new R2dbcWorkspaceDefaultScopeStore(db.client()));
        var query = new WorkspaceBrowseQuery(5, "", "tenant");
        var rows = directory.browseAccessible(member, query, null).block(WAIT).records();
        assertEquals(List.of("a", "b"), rows.stream().map(row -> row.scope().workspaceId()).toList());
        assertFalse(rows.getFirst().defaultWorkspace());
        assertFalse(rows.getFirst().identity().hostedByMe());
        assertEquals("alice", rows.getFirst().identity().personalHostName());
        assertEquals(Boolean.TRUE, rows.getFirst().identity().systemPersonalWorkspace());
        assertEquals(Boolean.FALSE, rows.getLast().identity().systemPersonalWorkspace());
        var own = directory.browseAccessible(actor, query, null).block(WAIT).records().stream()
                .filter(row -> "a".equals(row.scope().workspaceId())).findFirst().orElseThrow();
        assertTrue(own.defaultWorkspace());
        assertTrue(own.identity().hostedByMe());
    }

    private Instant workspaceCreatedAt(String workspaceId) {
        var access = new R2dbcWorkspaceAccessStore(db.client(), db.transactions(), json, Clock.systemUTC());
        return db.transactions().readOnly(() -> access.displaySnapshot(actor.principal(), new Scope("tenant", workspaceId)))
                .block(WAIT).workspace().createdAt();
    }

    @Test
    void utcMappingDoesNotDependOnJvmOrDatabaseSessionTimeZone() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
            var sessionValue = Mono.usingWhen(Mono.from(schema.connections().create()), connection ->
                    Flux.from(connection.createStatement("SET time_zone='+08:00'").execute())
                            .concatMap(Result::getRowsUpdated)
                            .thenMany(Flux.from(connection.createStatement("SELECT created_at FROM arte_platform_workspace WHERE id='a'").execute())
                                    .concatMap(result -> result.map((row, metadata) -> row.get(0, LocalDateTime.class))))
                            .single(), Connection::close).block(WAIT);
            assertEquals(TIED_CREATED_AT, PlatformUtcTimes.decode(sessionValue));
            assertEquals(TIED_CREATED_AT, workspaceCreatedAt("a"));
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
