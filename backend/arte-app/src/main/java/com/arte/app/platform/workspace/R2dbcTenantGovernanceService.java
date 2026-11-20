package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.DefaultCommandReceiptQueryService;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.OrganizationTenantPolicyTemplate;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.TenantBrowseQuery;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.TenantDirectoryViews.BrowseResult;
import com.arte.core.pojo.workspace.TenantDirectoryViews.CreationOptions;
import com.arte.core.pojo.workspace.TenantDirectoryViews.Detail;
import com.arte.core.pojo.workspace.TenantDirectoryViews.Summary;
import com.arte.core.pojo.workspace.TenantDirectoryViews.ViewLevel;
import com.arte.core.pojo.workspace.WorkspaceBrowseBudget;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.arte.core.constant.platform.PlatformActions.TENANT_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.TENANT_READ;
import static com.arte.core.constant.platform.PlatformActions.TENANT_UPDATE;
import static com.arte.core.constant.platform.PlatformActions.TENANT_WORKSPACE_CREATE;

/**
 * 使用 R2DBC 处理组织创建与租户更新，同一事务内复核权限、保存审计、Outbox 和幂等回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:06 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcTenantGovernanceService {
    private static final String CREATE_PERMISSION = "EnvironmentTenants:create";
    private static final String CREATE = "tenant:organization:create";
    private static final String CREATED = "tenant:organization:created";
    private static final String UPDATE = "tenant:update";
    private static final String VIEW_SCHEMA = "tenant:view:v1";
    private static final CommandScope GLOBAL = new CommandScope(null, null);

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcCurrentOperations operations;
    private final R2dbcWorkspaceMutationEffects effects;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final boolean enabled;
    private final OrganizationTenantPolicyTemplate template;

    @Autowired
    public R2dbcTenantGovernanceService(DatabaseClient database, PublicTransactionRunner transactions,
                                      R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                      PublicOutboxStore outbox, PlatformJson json, PlatformIdGenerator ids,
                                      @Qualifier("platformWorkspaceClock") Clock clock, TenantGovernanceProperties governance) {
        this(database, transactions, identities, receipts, outbox, json, ids, clock,
                governance.organizationCreationEnabled(), PlatformWorkspaceConfiguration.organizationTemplate(governance, json));
    }

    public R2dbcTenantGovernanceService(DatabaseClient database, PublicTransactionRunner transactions,
                                      R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                      PublicOutboxStore outbox, PlatformJson json, PlatformIdGenerator ids, Clock clock,
                                      boolean enabled, OrganizationTenantPolicyTemplate template) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.effects = new R2dbcWorkspaceMutationEffects(database, transactions, outbox, ids, clock);
        this.json = json;
        this.ids = ids;
        this.clock = clock;
        this.enabled = enabled;
        this.template = template;
    }

    public Mono<CreationOptions> creationOptions(Authentication authentication) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            if (template == null) return Mono.just(new CreationOptions(false, false, "CAPABILITY_NOT_ENABLED"));
            return permittedToCreate(current.accountName()).map(allowed ->
                    new CreationOptions(true, allowed, allowed ? "ALLOWED" : "ACCESS_DENIED"));
        }));
    }

    public Mono<TrustedActor> directoryActor(Authentication authentication) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.map(R2dbcRbacIdentityService.CurrentActor::actor));
    }

    public Mono<BrowseResult> browseDirectory(TrustedActor actor, TenantBrowseQuery query, WorkspaceBrowseBudget budget, String after) {
        if (after != null) PlatformChecks.id(after, "afterTenantId");
        return transactions.readOnly(() -> identities.displayName(actor.principal().subjectId())
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "tenant-directory")))
                .flatMap(ignored -> scanDirectory(actor.principal(), query, budget, after, 0, 0,
                        System.nanoTime(), new ArrayList<>())));
    }

    private Mono<BrowseResult> scanDirectory(Principal principal, TenantBrowseQuery query, WorkspaceBrowseBudget budget,
                                              String after, int batches, int processed, long started, List<Summary> records) {
        if (batches >= budget.maxBatches() || processed >= budget.maxCandidates()
                || (batches > 0 && System.nanoTime() - started >= budget.maxWorkTime().toNanos())) {
            return Mono.just(new BrowseResult(records, after, false));
        }
        int desired = batches == 0 ? Math.min(query.size() * 2, budget.batchSize()) : budget.batchSize();
        int limit = Math.min(desired, budget.maxCandidates() - processed);
        return access.tenantCandidates(principal, after, limit).flatMap(page -> {
            if (page.records().isEmpty()) return Mono.just(new BrowseResult(records, null, true));
            byte[] previous = after == null ? null : after.getBytes(StandardCharsets.UTF_8);
            for (String candidate : page.records()) {
                byte[] next = candidate.getBytes(StandardCharsets.UTF_8);
                if (previous != null && Arrays.compareUnsigned(next, previous) <= 0) throw directoryUnavailable(null);
                previous = next;
            }
            return access.directoryTenants(principal, page.records()).collectMap(snapshot -> snapshot.tenant().id()).flatMap(visible -> {
                int consumed = 0;
                for (String candidate : page.records()) {
                    consumed++;
                    var snapshot = visible.get(candidate);
                    if (snapshot != null && (query.type() == null || query.type() == snapshot.tenant().type())
                            && snapshot.tenant().name().toLowerCase(Locale.ROOT).contains(query.search())) {
                        records.add(directorySummary(snapshot));
                        if (records.size() == query.size()) break;
                    }
                }
                boolean exhausted = page.exhausted() && consumed == page.records().size();
                String boundary = exhausted ? null : page.records().get(consumed - 1);
                if (exhausted || records.size() == query.size()) return Mono.just(new BrowseResult(records, boundary, exhausted));
                return scanDirectory(principal, query, budget, boundary, batches + 1, processed + consumed, started, records);
            });
        }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcTenantGovernanceService::directoryUnavailable);
    }

    private static PlatformException directoryUnavailable(Throwable cause) {
        var error = new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "tenant-directory");
        if (cause != null) error.initCause(cause);
        return error;
    }

    public Mono<Detail> detail(Authentication authentication, String tenantId) {
        PlatformChecks.id(tenantId, "tenantId");
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return access.lockTenant(tenantId).flatMap(tenant -> access.lockTenantMember(tenantId, principal.subjectId()).singleOptional()
                    .flatMap(member -> access.tenantSnapshot(principal, tenantId, tenant, member, true)))
                    .flatMap(snapshot -> {
                        boolean governance = DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED;
                        var mayRename = governance ? operations.permitted(current.accountName(), PlatformWorkspaceConfiguration.UPDATE_TENANT_PERMISSION)
                                .onErrorReturn(false) : Mono.just(false);
                        return mayRename.map(allowed -> directoryDetail(snapshot, governance, allowed));
                    });
        })).onErrorMap(PlatformException.class, error -> error.getCode() == PlatformErrorCodeEnum.TENANT_INACTIVE
                ? new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "tenant-directory") : error);
    }

    public Mono<CommandReceipt<?>> receipt(Authentication authentication, String operationId) {
        PlatformChecks.id(operationId, "operationId");
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> receipts.findByOperationId(operationId, List.of(CREATE, UPDATE)).flatMap(located -> {
            var principal = current.actor().principal();
            if (!located.identity().actorSubjectId().equals(principal.subjectId())) {
                return Mono.error(new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "command-receipt"));
            }
            DefaultCommandReceiptQueryService.validateAndTargets(located);
            var tenant = (TenantView) located.receipt().value();
            var allowed = CREATE.equals(located.identity().commandType())
                    ? verifyVisibleOrganization(tenant.id(), principal.subjectId()).then(requirePermission(current.accountName()))
                    : access.lockTenant(tenant.id()).flatMap(row ->
                            access.lockTenantMember(tenant.id(), principal.subjectId()).singleOptional()
                                    .flatMap(member -> access.tenantSnapshot(principal, tenant.id(), row, member)))
                            .flatMap(snapshot -> requireUpdate(current.accountName(), snapshot)).then();
            return allowed.then(receipts.lockUnchanged(located))
                    .<CommandReceipt<?>>map(stored -> DefaultCommandReceiptQueryService.replay(stored.receipt()));
        })));
    }

    private static Detail directoryDetail(TenantSnapshot snapshot, boolean governance, boolean mayRename) {
        var tenant = directorySummary(snapshot);
        var actions = new ArrayList<String>();
        actions.add(TENANT_READ.value());
        if (governance) actions.add(TENANT_POLICY_WRITE.value());
        if (mayRename) actions.add(TENANT_UPDATE.value());
        if (DefaultRolePermissions.mayCreateWorkspace(snapshot)) actions.add(TENANT_WORKSPACE_CREATE.value());
        return new Detail(tenant.id(), tenant.name(), tenant.type(), tenant.state(), tenant.currentRole(), tenant.version(),
                tenant.isPersonal(), governance ? ViewLevel.GOVERNANCE : ViewLevel.BASIC, actions);
    }

    private static Summary directorySummary(TenantSnapshot snapshot) {
        var tenant = snapshot.tenant();
        return new Summary(tenant.id(), tenant.name(), tenant.type(), tenant.state(), snapshot.member().role(), tenant.version(),
                snapshot.principal().subjectId().equals(tenant.personalSubjectId()));
    }

    public Mono<CommandReceipt<TenantView>> create(Authentication authentication, TenantCommands.CreateOrganization command) {
        var actor = identities.requireCurrentActor(authentication);
        String digest = DefaultCommandExecutor.digest(List.of(command.name()));
        return transactions.required(() -> actor.flatMap(current -> {
            String subject = current.actor().principal().subjectId();
            var identity = new CommandIdentity(subject, GLOBAL, CREATE, command.meta().operationKey());
            return receipts.findCurrent(identity)
                    .flatMap(stored -> replay(stored, digest, current.accountName(), command.meta().traceId()))
                    .switchIfEmpty(Mono.defer(() -> {
                        if (template == null) return Mono.error(error(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
                        return requirePermission(current.accountName()).then(Mono.defer(() -> insert(command, identity, digest)));
                    }));
        }));
    }

    public Mono<CommandReceipt<TenantView>> update(Authentication authentication, TenantCommands.UpdateTenant command) {
        var actor = identities.requireCurrentActor(authentication);
        String tenantId = command.tenantId();
        var scope = new CommandScope(tenantId, null);
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(command.expectedTenantVersion()), command.name()));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, UPDATE, command.meta().operationKey());
            return access.lockTenant(tenantId).flatMap(tenant -> access.lockTenantMember(tenantId, principal.subjectId()).singleOptional()
                    .flatMap(member -> {
                        var authorized = access.tenantSnapshot(principal, tenantId, tenant, member)
                                .flatMap(snapshot -> requireUpdate(current.accountName(), snapshot));
                        return receipts.findCurrent(identity)
                                .flatMap(saved -> replayUpdate(saved, command, digest, authorized))
                                .switchIfEmpty(Mono.defer(() -> authorized.flatMap(snapshot -> update(command, identity, digest, snapshot))));
                    }));
        }));
    }

    private Mono<CommandReceipt<TenantView>> replayUpdate(StoredCommandReceipt stored, TenantCommands.UpdateTenant command,
                                                           String digest, Mono<TenantSnapshot> authorized) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, command.meta().traceId()));
        }
        var receipt = stored.receipt();
        if (!VIEW_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof TenantView view) || !command.tenantId().equals(view.id())
                || receipt.resultVersion() != view.version()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return authorized.thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                view, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<TenantView>> update(TenantCommands.UpdateTenant command, CommandIdentity identity, String digest,
                                                    TenantSnapshot snapshot) {
        var tenant = snapshot.tenant();
        if (tenant.version() != command.expectedTenantVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        }
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        long version = Math.incrementExact(tenant.version());
        return database.sql("""
                        UPDATE arte_platform_tenant SET name = :name, version = :version, updated_at = :time
                        WHERE id = :id AND version = :expected
                        """).bind("id", tenant.id()).bind("name", command.name()).bind("version", version)
                .bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, tenant.updatedAt())))
                .bind("expected", tenant.version()).fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .then(effects.append(identity.actorSubjectId(), identity.scope(), "tenant:updated", operation, version,
                        Map.of("previousTenantVersion", Long.toString(tenant.version()))))
                .then(Mono.defer(() -> saveReceipt(identity, digest, operation, accepted,
                        new TenantView(tenant.id(), command.name(), tenant.type(), tenant.state(), snapshot.member().role(), version),
                        command.meta().traceId())));
    }

    private Mono<TenantSnapshot> requireUpdate(String accountName, TenantSnapshot snapshot) {
        if (DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot) != AccessReasonEnum.ALLOWED) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "authorization-check"));
        }
        return operations.permitted(accountName, PlatformWorkspaceConfiguration.UPDATE_TENANT_PERMISSION)
                .onErrorMap(failure -> !(failure instanceof PlatformException), failure -> {
                    var denied = new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "authorization-check");
                    denied.initCause(failure);
                    return denied;
                }).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "authorization-check")))
                .thenReturn(snapshot);
    }

    private Mono<CommandReceipt<TenantView>> replay(StoredCommandReceipt stored, String digest, String accountName, String traceId) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, traceId));
        }
        var receipt = stored.receipt();
        if (!VIEW_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || receipt.resultVersion() != 0L || !(receipt.value() instanceof TenantView view)
                || view.type() != TenantTypeEnum.ORGANIZATION || view.version() != 0L || view.currentRole() != TenantRoleEnum.OWNER) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, traceId));
        }
        String subject = stored.identity().actorSubjectId();
        return verifyVisibleOrganization(view.id(), subject).then(Mono.defer(() -> requirePermission(accountName)))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                        view, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<Void> verifyVisibleOrganization(String tenantId, String subject) {
        // Match governance lock order: subject/account, tenant, membership, policy.
        return database.sql("""
                        SELECT state, type, created_by FROM arte_platform_tenant WHERE id = :tenant FOR UPDATE
                        """)
                .bind("tenant", tenantId)
                .map((row, metadata) -> {
                    Integer state = row.get("state", Integer.class);
                    Integer type = row.get("type", Integer.class);
                    boolean creator = TenantTypeEnum.ORGANIZATION.getValue().equals(type)
                            && subject.equals(row.get("created_by", String.class));
                    return Map.entry(state, creator);
                }).one().switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .flatMap(tenant -> database.sql("""
                                SELECT state FROM arte_platform_tenant_member
                                WHERE tenant_id = :tenant AND subject_id = :subject FOR UPDATE
                                """)
                        .bind("tenant", tenantId).bind("subject", subject).mapValue(Integer.class).one()
                        .filter(MembershipStateEnum.ACTIVE.getValue()::equals)
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                        .flatMap(member -> {
                            if (!TenantStateEnum.ACTIVE.getValue().equals(tenant.getKey())) {
                                return Mono.error(error(PlatformErrorCodeEnum.TENANT_INACTIVE));
                            }
                            return database.sql("""
                                            SELECT rules, policy_schema_version, role_preset_version
                                            FROM arte_platform_tenant_policy WHERE tenant_id = :tenant FOR UPDATE
                                            """)
                                    .bind("tenant", tenantId).map((row, metadata) -> {
                                        json.read(row.get("rules", String.class), PolicyRules.class);
                                        WorkspaceAccessSupport.requirePolicyVersion(row.get("policy_schema_version", Integer.class),
                                                row.get("role_preset_version", Integer.class));
                                        return tenant.getValue();
                                    }).one().filter(Boolean::booleanValue)
                                    .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
                        })).onErrorMap(failure -> !(failure instanceof PlatformException), failure -> {
                    var unavailable = error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    unavailable.initCause(failure);
                    return unavailable;
                }).then();
    }

    private Mono<CommandReceipt<TenantView>> insert(TenantCommands.CreateOrganization command, CommandIdentity identity, String digest) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        String tenant = ids.nextId();
        String subject = identity.actorSubjectId();
        var policy = template.initialPolicy(tenant);
        var tenantInsert = database.sql("""
                        INSERT INTO arte_platform_tenant
                            (id, name, type, personal_subject_id, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, :name, :type, NULL, :state, :subject, 0, 0, :now, :now)
                        """)
                .bind("tenant", tenant).bind("name", command.name()).bind("subject", subject)
                .bind("type", TenantTypeEnum.ORGANIZATION.getValue()).bind("state", TenantStateEnum.ACTIVE.getValue())
                .bind("now", PlatformUtcTimes.encode(accepted));
        var memberInsert = database.sql("""
                        INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                        VALUES (:id, :tenant, :subject, :role, :state, 0, 0)
                        """)
                .bind("id", ids.nextId()).bind("tenant", tenant).bind("subject", subject)
                .bind("role", TenantRoleEnum.OWNER.getValue()).bind("state", MembershipStateEnum.ACTIVE.getValue());
        var policyInsert = database.sql("""
                        INSERT INTO arte_platform_tenant_policy
                            (tenant_id, rules, members_may_create_workspace, policy_schema_version, role_preset_version, version)
                        VALUES (:tenant, :rules, :creation, :schema, :preset, 0)
                        """)
                .bind("tenant", tenant).bind("rules", json.write(policy.rules()))
                .bind("creation", policy.membersMayCreateWorkspace()).bind("schema", policy.policySchemaVersion())
                .bind("preset", policy.rolePresetVersion());
        return insertOne(tenantInsert).then(insertOne(memberInsert)).then(insertOne(policyInsert))
                .then(effects.append(subject, new CommandScope(tenant, null), CREATED, operation, 0,
                        Map.of("organizationTemplateVersion", Long.toString(template.version()))))
                .then(Mono.defer(() -> saveReceipt(identity, digest, operation, accepted,
                        new TenantView(tenant, command.name(), TenantTypeEnum.ORGANIZATION, TenantStateEnum.ACTIVE, TenantRoleEnum.OWNER, 0),
                        command.meta().traceId())));
    }

    private Mono<CommandReceipt<TenantView>> saveReceipt(CommandIdentity identity, String digest, String operation, Instant accepted,
                                                         TenantView view, String traceId) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                view, view.version(), accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, VIEW_SCHEMA, receipt, 0))
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, traceId)))
                .thenReturn(receipt);
    }

    private Mono<Void> requirePermission(String accountName) {
        return permittedToCreate(accountName).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
    }

    private Mono<Boolean> permittedToCreate(String accountName) {
        return enabled ? operations.permitted(accountName, CREATE_PERMISSION) : Mono.just(false);
    }

    private static Mono<Void> insertOne(DatabaseClient.GenericExecuteSpec insert) {
        return insert.fetch().rowsUpdated().filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, conflict -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)).then();
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "tenant-governance");
    }
}
