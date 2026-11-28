package com.arte.app.platform.persistence;

import com.arte.app.api.platform.OutboxDeliveryService.Delivery;
import com.arte.app.platform.identity.PlatformAuthenticatedExecutor;
import com.arte.app.platform.workspace.R2dbcMembershipAcceptanceService;
import com.arte.app.platform.workspace.R2dbcMembershipManagementService;
import com.arte.app.platform.workspace.R2dbcTenantGovernanceService;
import com.arte.app.platform.workspace.R2dbcWorkspaceClosureService;
import com.arte.app.platform.workspace.R2dbcWorkspaceWriteService;
import com.arte.app.platform.workspace.R2dbcPersonalWorkspaceService;
import com.arte.app.platform.workspace.R2dbcWorkspacePolicyService;
import com.arte.app.platform.workspace.R2dbcWorkspaceDirectoryService;
import com.arte.app.platform.workspace.R2dbcWorkspaceDisplayAccess;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.workspace.PersonalWorkspaceService;
import com.arte.core.api.platform.CommandReceiptQueryService;
import com.arte.app.platform.persistence.mapper.PlatformOutboxQueries;
import com.arte.app.service.platform.*;
import com.arte.core.api.workspace.TenantGovernanceService;
import com.arte.core.api.workspace.TenantQueryService;
import com.arte.core.api.workspace.WorkspaceService;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.when;

/**
 * 集成测试用真实 Mapper 装配，不替代生产组件扫描。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:28 ✾
 */
final class PlatformServiceTestFactory {
    private final PlatformFixtureSqlConfiguration config = new PlatformFixtureSqlConfiguration();
    private final PlatformFixtureSql session;
    private final JdbcTransactionRunner tx;
    private final PlatformJson json;
    private final WorkspaceCursorStore cursors;

    static ApplicationContextRunner withReactiveWorkspaceDependencies(ApplicationContextRunner context) {
        return context.withBean(R2dbcTenantGovernanceService.class, () -> mock(R2dbcTenantGovernanceService.class))
                .withBean(R2dbcWorkspaceDirectoryService.class, () -> mock(R2dbcWorkspaceDirectoryService.class))
                .withBean(R2dbcWorkspaceWriteService.class, () -> mock(R2dbcWorkspaceWriteService.class))
                .withBean(R2dbcWorkspacePolicyService.class, () -> mock(R2dbcWorkspacePolicyService.class))
                .withBean(R2dbcWorkspaceClosureService.class, () -> mock(R2dbcWorkspaceClosureService.class))
                .withBean(R2dbcMembershipAcceptanceService.class, () -> mock(R2dbcMembershipAcceptanceService.class))
                .withBean(R2dbcMembershipManagementService.class, () -> mock(R2dbcMembershipManagementService.class))
                .withBean(R2dbcPersonalWorkspaceService.class, () -> mock(R2dbcPersonalWorkspaceService.class));
    }

    static R2dbcWorkspaceDisplayAccess workspaceAccessFixture(PlatformAuthenticatedExecutor authenticated, AuthorizationService authorization) {
        var display = mock(R2dbcWorkspaceDisplayAccess.class);
        when(display.check(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> authorization.check(actor, call.getArgument(1))));
        when(display.batchCheck(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> authorization.batchCheck(actor, call.getArgument(1))));
        return display;
    }

    static R2dbcWorkspaceClosureService receiptQueryFixture(PlatformAuthenticatedExecutor authenticated, CommandReceiptQueryService receipts) {
        var lifecycle = mock(R2dbcWorkspaceClosureService.class);
        when(lifecycle.receipt(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> receipts.get(actor, call.getArgument(1))));
        return lifecycle;
    }

    static R2dbcWorkspaceDirectoryService workspaceDirectoryFixture(WorkspaceService workspaces, PlatformPersistenceExecutor executor) {
        var directory = mock(R2dbcWorkspaceDirectoryService.class);
        when(directory.browseAccessible(any(), any(), nullable(WorkspaceCandidateKey.class))).thenAnswer(call ->
                executor.read(() -> workspaces.browseAccessible(call.getArgument(0), call.getArgument(1), call.getArgument(2))));
        return directory;
    }

    static R2dbcWorkspaceDirectoryService workspaceDirectoryFixture(WorkspaceService workspaces, PlatformPersistenceExecutor executor,
                                                                     PlatformAuthenticatedExecutor authenticated) {
        var directory = workspaceDirectoryFixture(workspaces, executor);
        when(directory.directoryActor(nullable(Authentication.class))).thenAnswer(call ->
                authenticated.call(call.getArgument(0), java.util.function.Function.identity()));
        when(directory.listAccessible(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> workspaces.listAccessible(actor, call.getArgument(1))));
        when(directory.countAccessible(nullable(Authentication.class))).thenAnswer(call ->
                authenticated.call(call.getArgument(0), workspaces::countAccessible));
        return directory;
    }

    static R2dbcWorkspacePolicyService workspacePolicyFixture(PlatformAuthenticatedExecutor authenticated,
            com.arte.core.api.workspace.WorkspacePolicyService policies) {
        var reactive = mock(R2dbcWorkspacePolicyService.class);
        when(reactive.receipt(nullable(Authentication.class), any())).thenReturn(Mono.empty());
        when(reactive.getTenantPolicy(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> policies.getTenantPolicyView(actor, call.getArgument(1))));
        when(reactive.getWorkspacePolicy(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> policies.getWorkspacePolicyView(actor, call.getArgument(1))));
        when(reactive.previewWorkspacePolicy(nullable(Authentication.class), any(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> policies.previewWorkspacePolicy(actor, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3), call.getArgument(4), call.getArgument(5))));
        when(reactive.updateTenantPolicy(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> policies.updateTenantPolicy(actor, call.getArgument(1))));
        when(reactive.updateWorkspacePolicy(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> policies.updateWorkspacePolicy(actor, call.getArgument(1))));
        return reactive;
    }

    static R2dbcPersonalWorkspaceService personalWorkspaceFixture(PlatformAuthenticatedExecutor authenticated, PersonalWorkspaceService personal,
            com.arte.core.api.workspace.WorkspacePreferenceService preferences) {
        var reactive = mock(R2dbcPersonalWorkspaceService.class);
        when(reactive.receipt(nullable(Authentication.class), any())).thenReturn(Mono.empty());
        when(reactive.initialize(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> personal.initialize(actor, call.getArgument(1))));
        when(reactive.getPreference(nullable(Authentication.class))).thenAnswer(call ->
                authenticated.call(call.getArgument(0), preferences::get));
        when(reactive.updatePreference(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> preferences.update(actor, call.getArgument(1))));
        return reactive;
    }

    static R2dbcWorkspaceWriteService workspaceWriteFixture(PlatformAuthenticatedExecutor authenticated, WorkspaceService workspaces,
            com.arte.core.api.workspace.ScopeResolver scopes) {
        var writes = mock(R2dbcWorkspaceWriteService.class);
        when(writes.receipt(nullable(Authentication.class), any())).thenReturn(Mono.empty());
        when(writes.get(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> workspaces.get(actor, call.getArgument(1))));
        when(writes.verifyScope(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> scopes.verify(actor, call.getArgument(1))));
        when(writes.create(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> workspaces.create(actor, call.getArgument(1))));
        when(writes.rename(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> workspaces.rename(actor, call.getArgument(1))));
        return writes;
    }

    static R2dbcTenantGovernanceService tenantGovernanceFixture(PlatformAuthenticatedExecutor authenticated,
                                                               PlatformPersistenceExecutor executor,
                                                               TenantQueryService queries, TenantGovernanceService governance) {
        var reactive = mock(R2dbcTenantGovernanceService.class);
        when(reactive.receipt(nullable(Authentication.class), any())).thenReturn(Mono.empty());
        when(reactive.directoryActor(nullable(Authentication.class))).thenAnswer(call ->
                authenticated.call(call.getArgument(0), java.util.function.Function.identity()));
        when(reactive.browseDirectory(any(), any(), any(), nullable(String.class))).thenAnswer(call ->
                executor.read(() -> queries.browseAccessible(call.getArgument(0), call.getArgument(1), call.getArgument(3))));
        when(reactive.detail(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> queries.getTenant(actor, call.getArgument(1))));
        when(reactive.creationOptions(nullable(Authentication.class))).thenAnswer(call ->
                authenticated.call(call.getArgument(0), queries::getCreationOptions));
        when(reactive.create(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> governance.createOrganization(actor, call.getArgument(1))));
        when(reactive.update(nullable(Authentication.class), any())).thenAnswer(call ->
                authenticated.call(call.getArgument(0), actor -> governance.updateTenant(actor, call.getArgument(1))));
        return reactive;
    }

    PlatformServiceTestFactory(DataSource source, JdbcTransactionRunner tx, PlatformJson json, WorkspaceCursorStore cursors) {
        this.tx = tx;
        this.json = json;
        this.cursors = cursors;
        var properties = new PlatformPersistenceProperties(true, 1, 1, 5, 15, 0,
                null, null, null, null, null, false);
        this.session = config.platformFixtureSql(source, properties);
    }

    ModelAclScopeStoreServiceImpl aclScopes() {
        return new ModelAclScopeStoreServiceImpl(config.platformModelAclScopeQueries(session), tx, json);
    }

    ModelResourceStoreServiceImpl models() {
        return new ModelResourceStoreServiceImpl(config.platformModelResourceQueries(session), tx, json);
    }

    ResourceGrantStoreServiceImpl grants() {
        return new ResourceGrantStoreServiceImpl(config.platformResourceAclQueries(session), tx, json);
    }

    TenantStoreServiceImpl tenants() {
        return new TenantStoreServiceImpl(config.platformTenantQueries(session), tx);
    }

    WorkspaceStoreServiceImpl workspaces() {
        return new WorkspaceStoreServiceImpl(config.platformWorkspaceQueries(session), tx);
    }

    TenantMembershipStoreServiceImpl tenantMembers() {
        return new TenantMembershipStoreServiceImpl(config.platformTenantMemberQueries(session), tx);
    }

    WorkspaceMembershipStoreServiceImpl workspaceMembers() {
        return new WorkspaceMembershipStoreServiceImpl(config.platformWorkspaceMemberQueries(session), tx);
    }

    PreferenceStoreServiceImpl preferences() {
        return new PreferenceStoreServiceImpl(config.platformWorkspacePreferenceQueries(session), tx, json);
    }

    PersonalTenantPolicyTemplateStoreServiceImpl templates() {
        return new PersonalTenantPolicyTemplateStoreServiceImpl(config.platformPersonalPolicyTemplateQueries(session), tx, json);
    }

    PolicyStoreServiceImpl policies() {
        return new PolicyStoreServiceImpl(config.platformTenantPolicyQueries(session), tx, config.platformWorkspacePolicyQueries(session), json);
    }

    CommandReceiptStoreServiceImpl receipts() {
        return new CommandReceiptStoreServiceImpl(config.platformCommandQueries(session), tx, json);
    }

    OutboxFixture outbox() {
        return new OutboxFixture(config.platformOutboxQueries(session), tx, json);
    }

    AuditSinkServiceImpl audit() {
        return new AuditSinkServiceImpl(config.platformAuditQueries(session), tx);
    }

    WorkspaceAccessFactsStoreServiceImpl facts() {
        return new WorkspaceAccessFactsStoreServiceImpl(config.platformWorkspaceQueries(session), config.platformTenantQueries(session),
                config.platformTenantMemberQueries(session), config.platformWorkspaceMemberQueries(session), config.platformTenantPolicyQueries(session),
                config.platformWorkspacePolicyQueries(session), config.platformWorkspacePreferenceQueries(session), json);
    }

    /**
     * 保留既有 H2 用例的同步发件箱夹具，生产投递使用 R2DBC。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 13:31 ✾
     */
    static final class OutboxFixture extends PublicOutboxStoreServiceImpl {
        private final PlatformJson json;

        OutboxFixture(PlatformOutboxQueries mapper, JdbcTransactionRunner transactions, PlatformJson json) {
            super(mapper, transactions, json);
            this.json = json;
        }

        public List<Delivery> claim(int limit, Duration lease) {
            tx.requireActive();
            if (limit < 1 || limit > 100 || lease.isNegative() || lease.isZero())
                throw new IllegalArgumentException("Invalid lease batch");
            // 租约使用数据库时钟；提交领取事务后才由发布器访问 Redis。
            var now = baseMapper.databaseTime();
            var records = baseMapper.claimReady(limit).stream()
                    .map(row -> json.read(row.getEvent(), PublicEvent.class)).toList();
            var deliveries = new ArrayList<Delivery>();
            for (var event : records) {
                String token = UUID.randomUUID().toString();
                write(() -> {
                    int changed = baseMapper.lease(event.id(), token, now.plus(lease));
                    if (changed != 1) throw new IllegalStateException("Outbox lease update failed");
                    return changed;
                });
                deliveries.add(new Delivery(event, token));
            }
            return List.copyOf(deliveries);
        }

        public boolean acknowledge(Delivery delivery) {
            return updateRecord(() -> baseMapper.acknowledge(delivery.event().id(), delivery.leaseToken()));
        }

        public boolean retry(Delivery delivery, Duration delay) {
            if (delay.isNegative()) throw new IllegalArgumentException("Negative retry delay");
            tx.requireActive();
            var now = baseMapper.databaseTime();
            return updateRecord(() -> baseMapper.retry(delivery.event().id(), delivery.leaseToken(), now.plus(delay)));
        }
    }
}
