package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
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
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.workspace.OrganizationTenantPolicyTemplate;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.TenantCommands;
import com.arte.core.pojo.workspace.TenantDirectoryViews.CreationOptions;
import com.arte.core.pojo.workspace.WorkspaceViews.TenantView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 使用一个 R2DBC 事务完成组织创建、锁定授权、审计、发件箱和幂等回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:06 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcTenantCreationService {
    private static final String PERMISSION = "EnvironmentTenants:create";
    private static final String CREATE = "tenant:organization:create";
    private static final String CREATED = "tenant:organization:created";
    private static final String VIEW_SCHEMA = "tenant:view:v1";
    private static final CommandScope GLOBAL = new CommandScope(null, null);

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final boolean enabled;
    private final OrganizationTenantPolicyTemplate template;

    @Autowired
    public R2dbcTenantCreationService(DatabaseClient database, PublicTransactionRunner transactions,
                                      R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                      PublicOutboxStore outbox, PlatformJson json, PlatformIdGenerator ids,
                                      @Qualifier("platformWorkspaceClock") Clock clock, TenantGovernanceProperties governance) {
        this(database, transactions, identities, receipts, outbox, json, ids, clock,
                governance.organizationCreationEnabled(), PlatformWorkspaceConfiguration.organizationTemplate(governance, json));
    }

    public R2dbcTenantCreationService(DatabaseClient database, PublicTransactionRunner transactions,
                                      R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                      PublicOutboxStore outbox, PlatformJson json, PlatformIdGenerator ids, Clock clock,
                                      boolean enabled, OrganizationTenantPolicyTemplate template) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.outbox = outbox;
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
            return permitted(current.accountName()).map(allowed ->
                    new CreationOptions(true, allowed, allowed ? "ALLOWED" : "ACCESS_DENIED"));
        }));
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
                .then(Mono.defer(() -> effects(tenant, subject, operation)))
                .then(Mono.defer(() -> {
                    var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                            new TenantView(tenant, command.name(), TenantTypeEnum.ORGANIZATION, TenantStateEnum.ACTIVE,
                                    TenantRoleEnum.OWNER, 0), 0, accepted, PlatformTimes.notBefore(clock, accepted));
                    return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, VIEW_SCHEMA, receipt, 0))
                            .filter(Boolean::booleanValue)
                            .switchIfEmpty(Mono.error(() ->
                                    new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, command.meta().traceId())))
                            .thenReturn(receipt);
                }));
    }

    private Mono<Void> effects(String tenant, String subject, String operation) {
        var observed = PlatformTimes.businessNow(clock);
        var event = new PublicEvent(ids.nextId(), new CommandScope(tenant, null), CREATED, 1, 0, observed,
                Map.of("operationId", operation, "organizationTemplateVersion", Long.toString(template.version())));
        return outbox.append(event).then(insertOne(database.sql("""
                        INSERT INTO arte_platform_audit
                            (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                        VALUES (:id, :subject, :tenant, NULL, :action, :operation, '', :sec, :nano)
                        """)
                .bind("id", ids.nextId()).bind("subject", subject).bind("tenant", tenant).bind("action", CREATED)
                .bind("operation", operation).bind("sec", observed.getEpochSecond()).bind("nano", observed.getNano())));
    }

    private Mono<Void> requirePermission(String accountName) {
        return permitted(accountName).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
    }

    private Mono<Boolean> permitted(String accountName) {
        if (!enabled) return Mono.just(false);
        return relations(accountName, "user_to_operation").flatMap(direct ->
                relations(accountName, "user_to_role").flatMap(roles -> {
                    if (roles.isEmpty()) return Mono.just(direct.contains(PERMISSION));
                    return database.sql("""
                                    SELECT role_code, status FROM arte_rbac_role
                                    WHERE role_code IN (:roles) ORDER BY role_code FOR UPDATE
                                    """)
                            .bind("roles", roles)
                            .map((row, metadata) -> Map.entry(row.get("role_code", String.class), row.get("status", String.class)))
                            .all().filter(role -> "1".equals(role.getValue())).map(Map.Entry::getKey).collectList()
                            .flatMap(activeRoles -> activeRoles.isEmpty() ? Mono.just(direct.contains(PERMISSION))
                                    : inherited(activeRoles).map(inherited -> direct.contains(PERMISSION)
                                            || inherited.contains(PERMISSION)));
                }));
    }

    private Mono<List<String>> relations(String account, String kind) {
        return database.sql("""
                        SELECT target FROM arte_rbac_relation
                        WHERE source = :account AND binding_type = :kind ORDER BY target LIMIT 257 FOR UPDATE
                        """)
                .bind("account", account).bind("kind", kind).mapValue(String.class).all().collectList()
                .doOnNext(values -> {
                    if (values.size() > 256) throw new AccessDeniedException("RBAC relation capacity exceeded");
                });
    }

    private Mono<List<String>> inherited(List<String> activeRoles) {
        return database.sql("""
                        SELECT target FROM arte_rbac_relation
                        WHERE binding_type = 'role_to_operation' AND source IN (:roles)
                        ORDER BY source, target LIMIT 1025 FOR UPDATE
                        """)
                .bind("roles", activeRoles).mapValue(String.class).all().collectList().doOnNext(values -> {
                    if (values.size() > 1024) throw new AccessDeniedException("RBAC operation capacity exceeded");
                });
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
