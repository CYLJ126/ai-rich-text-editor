package com.arte.app.platform.persistence;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.control.BudgetAccountQueryService;
import com.arte.ai.application.execution.LocalExecutionEventNotifier;
import com.arte.ai.common.execution.ExecutionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionPrincipal;
import com.arte.ai.persistence.codec.JacksonExecutionRecordCodec;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.app.platform.ai.R2dbcBudgetReviewAuthorization;
import com.arte.app.platform.ai.R2dbcBudgetSettlementService;
import com.arte.app.platform.workspace.R2dbcWorkspaceDefaultScopeStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceDisplayAccess;
import com.arte.core.application.access.DefaultAuthorizationService;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.access.ResourceAccessCommands.GrantResource;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.arte.app.platform.persistence.R2dbcPlatformTestFixture.WAIT;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.BUDGET_ACCOUNT;
import static org.junit.jupiter.api.Assertions.*;

class BudgetAccountAccessIntegrationTest {
    private R2dbcPlatformTestFixture fixture;
    private AiR2dbcTestDatabase db;
    private Scope scope;
    private R2dbcBudgetReviewAuthorization access;
    private R2dbcBudgetSettlementService budgets;
    private BudgetCommands.Account account;
    private ResourceAccess root;
    private Authentication alice;
    private Authentication bob;
    private Authentication carol;
    private String ownerId;
    private String reviewerId;
    private String successorId;

    @BeforeEach
    void setup() throws Exception {
        fixture = new R2dbcPlatformTestFixture();
        fixture.installSchema(AppSchemaSql.RESOURCE_ACL);
        db = fixture.database;
        alice = fixture.alice();
        scope = fixture.initialize(alice).value().workspace().scope();
        ownerId = fixture.actor(alice).principal().subjectId();
        bob = fixture.addMember(scope, 2, "bob");
        reviewerId = fixture.actor(bob).principal().subjectId();
        carol = fixture.addMember(scope, 3, "carol");
        successorId = fixture.actor(carol).principal().subjectId();

        db.execute("CREATE TABLE arte_ai_account (id_key CHAR(64) PRIMARY KEY, owner_key CHAR(64) NOT NULL, workspace_snapshot LONGTEXT NOT NULL)");
        db.execute("CREATE TABLE arte_rbac_relation (source VARCHAR(256), binding_type VARCHAR(64), target VARCHAR(256))");
        db.execute("CREATE TABLE arte_rbac_role (role_code VARCHAR(64) PRIMARY KEY, status CHAR(1))");
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), ownerId);
        var zero = new Money(BigDecimal.ZERO, Currency.getInstance("CNY"));
        account = new BudgetCommands.Account("alice-budget", owner, new Money(BigDecimal.TEN, zero.currency()),
                zero, zero, new DefinitionRef("rate", "text", "v1"), 0);
        var codec = new JacksonExecutionRecordCodec();
        db.execute("INSERT INTO arte_ai_account VALUES (?, ?, ?)", CanonicalJson.key(account.budgetRef()),
                CanonicalJson.key(scope.tenantId(), scope.workspaceId(), ownerId), codec.encode(account));
        root = new ResourceAccess(BudgetAccountQueryService.accountRef(account),
                new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId()),
                ResourceVisibilityEnum.EXPLICIT, 0);
        budgets = new R2dbcBudgetSettlementService(db.client(), db.transactions(), codec, new LocalExecutionEventNotifier());
        access = new R2dbcBudgetReviewAuthorization(db.client(), db.transactions(), fixture.identities, budgets, fixture.clock,
                fixture.receipts, fixture.outbox, () -> UUID.randomUUID().toString());
    }

    @AfterEach
    void cleanup() {
        if (fixture != null) fixture.close();
    }

    @Test
    void workspaceRoleAndGlobalOperationAloneGrantNoAccountAuthority() {
        permission("alice");
        permission("carol");
        assertDenied(alice, root.resource());
        assertEquals("UNASSIGNED", handling(true).status());
        installRoot();
        assertDenied(alice, root.resource());
        assertDenied(carol, root.resource());
        assertEquals(PlatformErrorCodeEnum.ACCESS_DENIED, assertThrows(PlatformException.class,
                () -> access.grant(alice, assignment("role-alone", reviewerId, 0)).block(WAIT)).getCode());
        assertEquals("UNASSIGNED", handling(true).status());
        assertEquals(0L, db.scalar("SELECT COUNT(*) FROM arte_platform_resource_grant", Long.class));
    }

    @Test
    void governorCanAssignWithoutReconciliationRightAndReassignmentRevokesOldPrimary() {
        installGovernor();
        permission("bob");
        permission("carol");
        access.grant(alice, assignment("assign-bob", reviewerId, 0)).block(WAIT);
        assertDenied(alice, root.resource());
        var handling = handling(false);
        assertEquals("ASSIGNED", handling.status());
        assertEquals(reviewerId, handling.responsible().subjectId());
        assertNotNull(access.authorize(root.resource(), actor(bob, true), true).block(WAIT));

        var change = assignment("replace-carol", successorId, 1);
        assertEquals("rollback responsibility", assertThrows(IllegalStateException.class, () -> db.transactions().required(() ->
                access.grant(alice, change).then(Mono.error(new IllegalStateException("rollback responsibility")))).block(WAIT)).getMessage());
        assertEquals(reviewerId, handling(false).responsible().subjectId());
        assertEquals(1L, access.managedAccess(alice, scope, root.resource()).block(WAIT).aclVersion());

        access.grant(alice, change).block(WAIT);
        assertDenied(bob, root.resource());
        assertNotNull(access.authorize(root.resource(), actor(carol, true), true).block(WAIT));
        assertEquals(successorId, handling(false).responsible().subjectId());
        assertEquals(2L, db.scalar("SELECT COUNT(*) FROM arte_platform_audit WHERE action='budget-account:reconciler-assigned'", Long.class));
        assertEquals(1L, access.managedGrants(alice, scope, root.resource(), new PageQuery(1, 100)).block(WAIT)
                .records().stream().filter(grant -> grant.action().equals(BUDGET_ACCOUNT_RECONCILE) && grant.state() == GrantStateEnum.REVOKED).count());
    }

    @Test
    void selfServiceRequiresAnExplicitAccountGrantAndDeniedReadsLeaveTheLedgerIntact() {
        installGovernor();
        permission("alice");
        access.grant(alice, assignment("assign-self", ownerId, 0)).block(WAIT);
        assertEquals("SELF_SERVICE", handling(true).status());
        assertDenied(alice, new ResourceRef("other-tenant", BUDGET_ACCOUNT, account.budgetRef()));
        assertDenied(alice, new ResourceRef(scope.tenantId(), BUDGET_ACCOUNT, "not-this-budget"));
        assertEquals(account, budgets.account(account.owner(), account.budgetRef()).block(WAIT));
    }

    @Test
    void responsibilityBecomesUnassignedWhenThePrimaryLeavesOrLosesTheOperation() {
        installGovernor();
        permission("bob");
        access.grant(alice, assignment("assign-member", reviewerId, 0)).block(WAIT);
        assertEquals("ASSIGNED", handling(false).status());
        db.execute("DELETE FROM arte_rbac_relation WHERE source='bob'");
        assertEquals("UNASSIGNED", handling(false).status());
        assertDenied(bob, root.resource());
        permission("bob");
        assertEquals("ASSIGNED", handling(false).status());

        db.execute("""
                UPDATE arte_platform_workspace_member SET state=1, version=version+1
                WHERE tenant_id=? AND workspace_id=? AND subject_id=?
                """, scope.tenantId(), scope.workspaceId(), reviewerId);
        assertEquals("UNASSIGNED", handling(false).status());
        assertDenied(bob, root.resource());
    }

    @Test
    void archivedAndClosingWorkspacesKeepExplicitReconciliationPermissionUntilDeletion() {
        installGovernor();
        permission("bob");
        access.grant(alice, assignment("assign-reviewer", reviewerId, 0)).block(WAIT);
        R2dbcWorkspaceDisplayAccess display = new R2dbcWorkspaceDisplayAccess(db.client(), db.transactions(), fixture.json,
                fixture.identities, fixture.clock, new R2dbcWorkspaceDefaultScopeStore(db.client()));
        var business = DefaultAuthorizationService.workspaceRequest(scope, WORKSPACE_AI_USE, "test");
        assertTrue(display.check(bob, business).block(WAIT).allowed());
        for (var state : List.of(WorkspaceStateEnum.ARCHIVED, WorkspaceStateEnum.CLOSING)) {
            db.execute("UPDATE arte_platform_workspace SET state=?, version=version+1, auth_epoch=auth_epoch+1 WHERE tenant_id=? AND id=?",
                    state.getValue(), scope.tenantId(), scope.workspaceId());
            assertNotNull(access.authorize(root.resource(), actor(bob, true), true).block(WAIT));
            assertFalse(display.check(bob, business).block(WAIT).allowed());
        }
        db.execute("UPDATE arte_platform_workspace SET state=? WHERE tenant_id=? AND id=?",
                WorkspaceStateEnum.DELETED.getValue(), scope.tenantId(), scope.workspaceId());
        assertDenied(bob, root.resource());
    }

    @Test
    void generatedBootstrapUsesTheActualPublicPayloadAndDigestContracts() throws Exception {
        var process = new ProcessBuilder("python3", "scripts/arte-budget-reconciliation-bootstrap.py", "--tenant", scope.tenantId(),
                "--workspace", scope.workspaceId(), "--budget-ref", account.budgetRef(), "--owner", ownerId,
                "--governor", successorId, "--issued-by", ownerId, "--membership-generation", "0", "--operation-id", "reviewed-bootstrap").start();
        String sql = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(5, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        var matcher = Pattern.compile("CONVERT\\(0x([a-f0-9]+) USING utf8mb4\\)").matcher(sql);
        ResourceGrant seeded = null;
        ResourceAccess generatedRoot = null;
        while (matcher.find()) {
            String value = new String(HexFormat.of().parseHex(matcher.group(1)), StandardCharsets.UTF_8);
            if (!value.startsWith("{")) continue;
            if (value.contains("membershipGeneration")) seeded = fixture.json.read(value, ResourceGrant.class);
            else if (value.contains("aclVersion")) generatedRoot = fixture.json.read(value, ResourceAccess.class);
        }
        assertNotNull(seeded);
        assertEquals(root, generatedRoot);
        assertEquals(root.resource(), seeded.resource());
        assertEquals(BUDGET_ACCOUNT_ASSIGN_RECONCILER, seeded.action());
        assertEquals(new GrantTarget.Subject(successorId, commandScope(), 0), seeded.target());
        String resourceKey = DefaultCommandExecutor.digest(List.of(scope.tenantId(), "budget-account", account.budgetRef()));
        assertEquals(resourceKey, PlatformJson.resourceKey(root.resource()));
        assertTrue(sql.contains(PlatformJson.resourceGrantSourceKey(seeded)));
    }

    private ExecutionContext actor(Authentication auth, boolean admin) {
        var principal = ExecutionPrincipal.from(fixture.actor(auth).principal(), auth.getName());
        var grants = admin ? Set.of(AdmissionAuthorization.READ, AdmissionAuthorization.BUDGET_ADMIN) : Set.of(AdmissionAuthorization.READ);
        return new ExecutionContext("review", "trace", new ExecutionAuthorization(principal, scope.tenantId(), scope.workspaceId(), grants, "test"),
                fixture.clock.instant().plusSeconds(30), null, null, null, "review-key");
    }

    private void permission(String user) {
        db.execute("INSERT INTO arte_rbac_relation VALUES (?, 'user_to_operation', ?)", user, AdmissionAuthorization.BUDGET_ADMIN);
    }

    private void installRoot() {
        var resource = root.resource();
        db.execute("""
                INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                VALUES (?, ?, ?, ?, ?, ?, 0)
                """, PlatformJson.resourceKey(resource), scope.tenantId(), scope.workspaceId(), resource.type().value(), resource.resourceId(), fixture.json.write(root));
    }

    private void installGovernor() {
        installRoot();
        var grant = new ResourceGrant("explicit-governor", root.resource(), new GrantTarget.Subject(ownerId, commandScope(), 0),
                BUDGET_ACCOUNT_ASSIGN_RECONCILER, GrantStateEnum.ACTIVE, null, GrantSourceEnum.GOVERNANCE,
                "deployment-reviewed-account", ownerId, fixture.clock.instant(), 0);
        db.execute("""
                INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                VALUES (?, ?, ?, ?, 0)
                """, grant.id(), PlatformJson.resourceKey(root.resource()), PlatformJson.resourceGrantSourceKey(grant), fixture.json.write(grant));
    }

    private CommandScope commandScope() {
        return new CommandScope(scope.tenantId(), scope.workspaceId());
    }

    private GrantResource assignment(String key, String subject, long version) {
        return new GrantResource(new CommandMeta(key, "budget-authorization-test"), scope, root.resource(), version,
                new GrantRecipient.Subject(subject), Set.of(BUDGET_ACCOUNT_RECONCILE), null);
    }

    private com.arte.ai.spi.auth.BudgetReconciliationAccess.Handling handling(boolean admin) {
        return access.handling(account, actor(alice, admin), admin).block(WAIT);
    }

    private void assertDenied(Authentication auth, ResourceRef ref) {
        assertThrows(AccessDeniedException.class, () -> access.authorize(ref, actor(auth, true), true).block(WAIT));
    }
}
