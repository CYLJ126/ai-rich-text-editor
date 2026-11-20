package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.Tenant;
import com.arte.core.pojo.workspace.TenantCandidatePage;
import com.arte.core.pojo.workspace.TenantMembership;
import com.arte.core.pojo.workspace.TenantPolicy;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import com.arte.core.pojo.workspace.WorkspaceCandidatePage;
import com.arte.core.pojo.workspace.WorkspaceMembership;
import com.arte.core.pojo.workspace.WorkspacePolicy;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * 按既有治理顺序锁定范围授权事实，并为目录提供只读的批量授权事实。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:51 ✾
 */
public final class R2dbcWorkspaceAccessStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final PlatformJson json;
    private final Clock clock;

    public R2dbcWorkspaceAccessStore(DatabaseClient database, PublicTransactionRunner transactions, PlatformJson json, Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.json = json;
        this.clock = clock;
    }

    /** 在调用方写事务中核验当前成员资格、工作区生命周期与策略。调用方先锁定可信主体。 */
    public Mono<WorkspaceSnapshot> currentSnapshot(Principal principal, Scope scope) {
        return lock(principal, scope).flatMap(locked -> snapshot(principal, scope, locked))
                .onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.SPACE_CLOSING
                        ? new PlatformException(PlatformErrorCodeEnum.SPACE_READ_ONLY, "authorization-check") : failure);
    }

    public Mono<TenantSnapshot> currentTenantSnapshot(Principal principal, String tenantId) {
        return transactions.requireWritable().then(lockTenant(tenantId))
                .flatMap(tenant -> lockTenantMember(tenantId, principal.subjectId()).singleOptional()
                        .flatMap(member -> tenantSnapshot(principal, tenantId, tenant, member)));
    }

    public Mono<WorkspaceSnapshot> currentReconciliationSnapshot(Principal principal, Scope scope) {
        return lock(principal, scope).flatMap(locked -> snapshot(principal, scope, locked, true));
    }

    /**
     * 取得模型管理范围的治理锁。共享模型的实际权限仍由执行空间核验。
     */
    public Mono<Void> lockGovernanceScope(Principal principal, Scope scope) {
        return lock(principal, scope).then();
    }

    /** 按全局顺序锁定多个父范围及成员事实，供跨空间事务复核。 */
    public Mono<Void> lockGovernanceScopes(Principal principal, Collection<Scope> scopes) {
        var ordered = scopes.stream().distinct().sorted(Comparator.comparing(Scope::tenantId).thenComparing(Scope::workspaceId)).toList();
        var tenants = ordered.stream().map(Scope::tenantId).distinct().toList();
        var subject = principal.subjectId();
        return transactions.requireWritable()
                .thenMany(Flux.fromIterable(tenants).concatMap(this::lockTenant, 1))
                .thenMany(Flux.fromIterable(ordered).concatMap(this::lockWorkspace, 1))
                .thenMany(Flux.fromIterable(tenants).concatMap(tenant -> lockTenantMember(tenant, subject), 1))
                .thenMany(Flux.fromIterable(ordered).concatMap(scope -> lockWorkspaceMember(scope, subject), 1))
                .then();
    }

    Mono<LockedWorkspace> lock(Principal principal, Scope scope) {
        String subject = principal.subjectId();
        return transactions.requireWritable()
                .then(lockTenant(scope.tenantId()))
                .flatMap(tenant -> lockWorkspace(scope).flatMap(workspace ->
                        lockTenantMember(scope.tenantId(), subject).singleOptional().flatMap(tenantMember ->
                                lockWorkspaceMember(scope, subject).singleOptional().map(member ->
                                        new LockedWorkspace(tenant, workspace, tenantMember, member)))));
    }

    Mono<WorkspaceSnapshot> snapshot(Principal principal, Scope scope, LockedWorkspace facts) {
        return snapshot(principal, scope, facts, false);
    }

    private Mono<WorkspaceSnapshot> snapshot(Principal principal, Scope scope, LockedWorkspace facts, boolean allowClosing) {
        return tenantSnapshot(principal, scope.tenantId(), facts.tenant(), facts.tenantMember()).flatMap(tenant -> {
            var member = facts.member().orElseThrow(R2dbcWorkspaceAccessStore::missing);
            return workspacePolicy(scope).singleOptional()
                    .map(policy -> WorkspaceAccessSupport.validateWorkspaceSnapshot(tenant, scope, facts.workspace(), member,
                            () -> policy.orElseThrow(R2dbcWorkspaceAccessStore::unavailable).get(), allowClosing, clock));
        }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcWorkspaceAccessStore::unavailable);
    }

    Mono<TenantSnapshot> tenantSnapshot(Principal principal, String tenantId, Tenant tenant, Optional<TenantMembership> member) {
        return tenantSnapshot(principal, tenantId, tenant, member, false);
    }

    Mono<TenantSnapshot> tenantSnapshot(Principal principal, String tenantId, Tenant tenant, Optional<TenantMembership> member, boolean formalOnly) {
        return Mono.defer(() -> {
            var currentMember = member.orElseThrow(R2dbcWorkspaceAccessStore::missing);
            return tenantPolicy(tenantId).singleOptional()
                    .map(policy -> WorkspaceAccessSupport.validateTenantSnapshot(principal, tenantId, tenant, currentMember,
                            () -> policy.orElseThrow(R2dbcWorkspaceAccessStore::unavailable).get(), formalOnly));
        }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcWorkspaceAccessStore::unavailable);
    }

    Mono<Tenant> lockTenant(String tenantId) {
        return database.sql("""
                        SELECT id, name, type, personal_subject_id, state, created_by, version, auth_epoch, created_at, updated_at
                        FROM arte_platform_tenant WHERE id = :tenant FOR UPDATE
                        """).bind("tenant", tenantId)
                .map((row, metadata) -> readTenant(row)).one()
                .switchIfEmpty(Mono.error(R2dbcWorkspaceAccessStore::missing));
    }

    Mono<TenantCandidatePage> tenantCandidates(Principal principal, String after, int limit) {
        String where = after == null ? "" : " AND tenant_id > :after";
        var query = database.sql("SELECT tenant_id FROM arte_platform_tenant_member WHERE subject_id = :subject"
                        + where + " ORDER BY tenant_id LIMIT :limit")
                .bind("subject", principal.subjectId()).bind("limit", limit + 1);
        if (after != null) query = query.bind("after", after);
        return query.mapValue(String.class).all().collectList()
                .map(rows -> new TenantCandidatePage(rows.subList(0, Math.min(limit, rows.size())), rows.size() <= limit));
    }

    Flux<TenantSnapshot> directoryTenants(Principal principal, List<String> candidates) {
        return tenantRows(principal, candidates, row -> directoryTenant(principal, row, true))
                .handle((tenant, sink) -> tenant.ifPresent(sink::next));
    }

    Mono<Map<String, Mono<TenantSnapshot>>> displayTenants(Principal principal, List<String> ids) {
        if (ids.isEmpty()) return Mono.just(Map.of());
        return tenantRows(principal, ids, row -> Map.entry(row.get("id", String.class),
                        displayFact(() -> readTenantSnapshot(principal, row, false))))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private <T> Flux<T> tenantRows(Principal principal, List<String> candidates, Function<Row, T> mapper) {
        return database.sql("""
                        SELECT t.id, t.name, t.type, t.personal_subject_id, t.state, t.created_by, t.version, t.auth_epoch,
                               t.created_at, t.updated_at, m.id AS member_id, m.role, m.state AS member_state, m.generation,
                               m.version AS member_version, p.tenant_id AS policy_tenant_id, p.rules, p.members_may_create_workspace,
                               p.policy_schema_version, p.role_preset_version, p.version AS policy_version, p.personal_template_version
                        FROM arte_platform_tenant t
                        JOIN arte_platform_tenant_member m ON m.tenant_id = t.id AND m.subject_id = :subject
                        LEFT JOIN arte_platform_tenant_policy p ON p.tenant_id = t.id
                        WHERE t.id IN (:candidates)
                        """).bind("subject", principal.subjectId()).bind("candidates", candidates)
                .map((row, metadata) -> mapper.apply(row)).all();
    }

    private Optional<TenantSnapshot> directoryTenant(Principal principal, Row row, boolean formalOnly) {
        try {
            return Optional.of(readTenantSnapshot(principal, row, formalOnly));
        } catch (PlatformException failure) {
            if (failure.getCode() == PlatformErrorCodeEnum.NOT_FOUND || failure.getCode() == PlatformErrorCodeEnum.TENANT_INACTIVE) {
                return Optional.empty();
            }
            throw failure;
        }
    }

    private TenantSnapshot readTenantSnapshot(Principal principal, Row row, boolean formalOnly) {
        var tenant = readTenant(row);
        var member = new TenantMembership(row.get("member_id", String.class), tenant.id(), principal.subjectId(),
                value(TenantRoleEnum.values(), TenantRoleEnum::getValue, row.get("role", Integer.class)),
                value(MembershipStateEnum.values(), MembershipStateEnum::getValue, row.get("member_state", Integer.class)),
                row.get("generation", Long.class), row.get("member_version", Long.class));
        return WorkspaceAccessSupport.validateTenantSnapshot(principal, tenant.id(), tenant, member,
                () -> readTenantPolicy(row, "policy_tenant_id", "policy_version").get(), formalOnly);
    }

    private static Tenant readTenant(Row row) {
        return new Tenant(row.get("id", String.class), row.get("name", String.class),
                value(TenantTypeEnum.values(), TenantTypeEnum::getValue, row.get("type", Integer.class)),
                row.get("personal_subject_id", String.class),
                value(TenantStateEnum.values(), TenantStateEnum::getValue, row.get("state", Integer.class)),
                row.get("created_by", String.class), row.get("version", Long.class), row.get("auth_epoch", Long.class),
                PlatformUtcTimes.decode(row.get("created_at", LocalDateTime.class)),
                PlatformUtcTimes.decode(row.get("updated_at", LocalDateTime.class)));
    }

    Mono<WorkspaceCandidatePage> workspaceCandidates(Principal principal, String tenant, WorkspaceCandidateKey after, int limit) {
        String tenantFilter = tenant == null ? "" : " AND tenant_id = :tenant";
        String keyFilter = after == null ? "" : """
                 AND (workspace_created_at < :date OR (workspace_created_at = :date AND
                     (tenant_id > :afterTenant OR (tenant_id = :afterTenant AND workspace_id > :afterWorkspace))))
                """;
        var query = database.sql("""
                        SELECT tenant_id, workspace_id, workspace_created_at FROM arte_platform_workspace_member
                        WHERE subject_digest = :digest AND subject_id = :subject
                        """ + tenantFilter + keyFilter + " ORDER BY workspace_created_at DESC, tenant_id, workspace_id LIMIT :limit")
                .bind("subject", principal.subjectId()).bind("digest", ContentDigests.sha256(principal.subjectId())).bind("limit", limit + 1);
        if (tenant != null) query = query.bind("tenant", tenant);
        if (after != null) query = query.bind("date", PlatformUtcTimes.encode(after.createdAt()))
                .bind("afterTenant", after.scope().tenantId()).bind("afterWorkspace", after.scope().workspaceId());
        return query.map((row, metadata) -> new WorkspaceCandidateKey(
                        PlatformUtcTimes.decode(row.get("workspace_created_at", LocalDateTime.class)), scope(row)))
                .all().collectList()
                .map(rows -> new WorkspaceCandidatePage(rows.subList(0, Math.min(limit, rows.size())), rows.size() <= limit));
    }

    Mono<Map<Scope, WorkspaceSnapshot>> directoryWorkspaces(Principal principal, List<WorkspaceCandidateKey> candidates) {
        return workspaceRows(principal, candidates.stream().map(WorkspaceCandidateKey::scope).toList(),
                        row -> directoryWorkspace(principal, row))
                .<WorkspaceSnapshot>handle((workspace, sink) -> workspace.ifPresent(sink::next))
                .collectMap(snapshot -> snapshot.workspace().scope());
    }

    public Mono<Map<Scope, Mono<WorkspaceSnapshot>>> displayWorkspaces(Principal principal, Set<Scope> scopes, boolean reconciliation) {
        if (scopes.isEmpty()) return Mono.just(Map.of());
        return workspaceRows(principal, List.copyOf(scopes), row -> Map.entry(scope(row),
                        displayFact(() -> readWorkspaceSnapshot(readTenantSnapshot(principal, row, false), row, reconciliation))))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    /** 在当前事务快照内读取通知接收者的可见范围。 */
    public Mono<WorkspaceSnapshot> displaySnapshot(Principal principal, Scope scope) {
        return workspaceRows(principal, List.of(scope), row -> readWorkspaceSnapshot(readTenantSnapshot(principal, row, false), row, false))
                .singleOrEmpty();
    }

    private <T> Flux<T> workspaceRows(Principal principal, List<Scope> candidates, Function<Row, T> mapper) {
        var scopes = candidates.stream().map(key -> new Object[]{key.tenantId(), key.workspaceId()}).toList();
        return database.sql("""
                        SELECT t.id, t.name, t.type, t.personal_subject_id, t.state, t.created_by, t.version, t.auth_epoch,
                               t.created_at, t.updated_at, m.id AS member_id, m.role, m.state AS member_state, m.generation,
                               m.version AS member_version, p.tenant_id AS policy_tenant_id, p.rules, p.members_may_create_workspace,
                               p.policy_schema_version, p.role_preset_version, p.version AS policy_version, p.personal_template_version,
                               w.tenant_id, w.id AS workspace_id, w.name AS workspace_name, w.description, w.state AS workspace_state,
                               w.created_by AS workspace_creator, w.version AS workspace_version, w.auth_epoch AS workspace_epoch,
                               w.created_at AS workspace_created_at, w.updated_at AS workspace_updated_at,
                               wm.id AS ws_member_id, wm.role AS ws_role, wm.state AS ws_member_state,
                               wm.generation AS ws_generation, wm.version AS ws_member_version,
                               wp.workspace_id AS ws_policy_id, wp.rules AS ws_rules, wp.policy_schema_version AS ws_policy_schema,
                               wp.role_preset_version AS ws_role_preset, wp.version AS ws_policy_version
                        FROM arte_platform_workspace w
                        JOIN arte_platform_workspace_member wm ON wm.tenant_id = w.tenant_id AND wm.workspace_id = w.id AND wm.subject_id = :subject
                        JOIN arte_platform_tenant t ON t.id = w.tenant_id
                        JOIN arte_platform_tenant_member m ON m.tenant_id = t.id AND m.subject_id = :subject
                        LEFT JOIN arte_platform_tenant_policy p ON p.tenant_id = t.id
                        LEFT JOIN arte_platform_workspace_policy wp ON wp.tenant_id = w.tenant_id AND wp.workspace_id = w.id
                        WHERE (w.tenant_id, w.id) IN (:scopes)
                        """).bind("subject", principal.subjectId()).bind("scopes", scopes)
                .map((row, metadata) -> mapper.apply(row)).all();
    }

    private Optional<WorkspaceSnapshot> directoryWorkspace(Principal principal, Row row) {
        var tenant = directoryTenant(principal, row, false);
        if (tenant.isEmpty()) return Optional.empty();
        try {
            return Optional.of(readWorkspaceSnapshot(tenant.get(), row, false));
        } catch (PlatformException failure) {
            if (failure.getCode() == PlatformErrorCodeEnum.NOT_FOUND || failure.getCode() == PlatformErrorCodeEnum.SPACE_CLOSING) {
                return Optional.empty();
            }
            throw failure;
        }
    }

    private WorkspaceSnapshot readWorkspaceSnapshot(TenantSnapshot tenant, Row row, boolean reconciliation) {
        Scope scope = scope(row);
        var workspace = new Workspace(scope, row.get("workspace_name", String.class), row.get("description", String.class),
                value(WorkspaceStateEnum.values(), WorkspaceStateEnum::getValue, row.get("workspace_state", Integer.class)),
                row.get("workspace_creator", String.class), row.get("workspace_version", Long.class), row.get("workspace_epoch", Long.class),
                PlatformUtcTimes.decode(row.get("workspace_created_at", LocalDateTime.class)),
                PlatformUtcTimes.decode(row.get("workspace_updated_at", LocalDateTime.class)));
        var member = new WorkspaceMembership(row.get("ws_member_id", String.class), scope, tenant.principal().subjectId(),
                WorkspaceRoleEnum.fromValue(row.get("ws_role", Integer.class)),
                value(MembershipStateEnum.values(), MembershipStateEnum::getValue, row.get("ws_member_state", Integer.class)),
                row.get("ws_generation", Long.class), row.get("ws_member_version", Long.class));
        return WorkspaceAccessSupport.validateWorkspaceSnapshot(tenant, scope, workspace, member, () -> {
            if (row.get("ws_policy_id", String.class) == null) throw unavailable();
            return new WorkspacePolicy(scope, json.read(row.get("ws_rules", String.class), PolicyRules.class),
                    row.get("ws_policy_schema", Integer.class), row.get("ws_role_preset", Integer.class),
                    row.get("ws_policy_version", Long.class));
        }, reconciliation, clock);
    }

    private static <T> Mono<T> displayFact(Supplier<T> mapper) {
        // 在行回调中取值，失败只影响引用该事实的请求。
        try {
            return Mono.just(mapper.get());
        } catch (RuntimeException failure) {
            return Mono.error(failure);
        }
    }

    Mono<Workspace> lockWorkspace(Scope scope) {
        return scoped("""
                        SELECT tenant_id, id, name, description, state, created_by, version, auth_epoch, created_at, updated_at
                        FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace FOR UPDATE
                        """, scope)
                .map((row, metadata) -> new Workspace(new Scope(row.get("tenant_id", String.class), row.get("id", String.class)),
                        row.get("name", String.class), row.get("description", String.class),
                        value(WorkspaceStateEnum.values(), WorkspaceStateEnum::getValue, row.get("state", Integer.class)),
                        row.get("created_by", String.class), row.get("version", Long.class), row.get("auth_epoch", Long.class),
                        PlatformUtcTimes.decode(row.get("created_at", LocalDateTime.class)),
                        PlatformUtcTimes.decode(row.get("updated_at", LocalDateTime.class)))).one()
                .switchIfEmpty(Mono.error(R2dbcWorkspaceAccessStore::missing));
    }

    Mono<TenantMembership> lockTenantMember(String tenantId, String subject) {
        return database.sql("""
                        SELECT id, tenant_id, subject_id, role, state, generation, version
                        FROM arte_platform_tenant_member WHERE tenant_id = :tenant AND subject_id = :subject FOR UPDATE
                        """).bind("tenant", tenantId).bind("subject", subject)
                .map((row, metadata) -> new TenantMembership(row.get("id", String.class), row.get("tenant_id", String.class),
                        row.get("subject_id", String.class),
                        value(TenantRoleEnum.values(), TenantRoleEnum::getValue, row.get("role", Integer.class)),
                        membershipState(row), row.get("generation", Long.class), row.get("version", Long.class))).one();
    }

    Mono<WorkspaceMembership> lockWorkspaceMember(Scope scope, String subject) {
        return scoped("""
                        SELECT id, tenant_id, workspace_id, subject_id, role, state, generation, version
                        FROM arte_platform_workspace_member
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject FOR UPDATE
                        """, scope).bind("subject", subject)
                .map((row, metadata) -> new WorkspaceMembership(row.get("id", String.class), scope(row),
                        row.get("subject_id", String.class), WorkspaceRoleEnum.fromValue(row.get("role", Integer.class)),
                        membershipState(row), row.get("generation", Long.class), row.get("version", Long.class))).one();
    }

    private Mono<Supplier<TenantPolicy>> tenantPolicy(String tenantId) {
        return database.sql("""
                        SELECT tenant_id, rules, members_may_create_workspace, policy_schema_version,
                               role_preset_version, version, personal_template_version
                        FROM arte_platform_tenant_policy WHERE tenant_id = :tenant FOR UPDATE
                        """).bind("tenant", tenantId)
                .map((row, metadata) -> readTenantPolicy(row, "tenant_id", "version")).one();
    }

    private Supplier<TenantPolicy> readTenantPolicy(Row row, String tenantColumn, String versionColumn) {
        String id = row.get(tenantColumn, String.class);
        if (id == null) throw unavailable();
        String rules = row.get("rules", String.class);
        boolean membersMayCreate = row.get("members_may_create_workspace", Boolean.class);
        int schemaVersion = row.get("policy_schema_version", Integer.class);
        int presetVersion = row.get("role_preset_version", Integer.class);
        long version = row.get(versionColumn, Long.class);
        Long templateVersion = row.get("personal_template_version", Long.class);
        return () -> new TenantPolicy(id, json.read(rules, PolicyRules.class), membersMayCreate,
                schemaVersion, presetVersion, version, templateVersion);
    }

    private Mono<Supplier<WorkspacePolicy>> workspacePolicy(Scope scope) {
        return scoped("""
                        SELECT tenant_id, workspace_id, rules, policy_schema_version, role_preset_version, version
                        FROM arte_platform_workspace_policy WHERE tenant_id = :tenant AND workspace_id = :workspace FOR UPDATE
                        """, scope)
                .<Supplier<WorkspacePolicy>>map((row, metadata) -> {
                    Scope storedScope = scope(row);
                    String rules = row.get("rules", String.class);
                    int schemaVersion = row.get("policy_schema_version", Integer.class);
                    int presetVersion = row.get("role_preset_version", Integer.class);
                    long version = row.get("version", Long.class);
                    return () -> new WorkspacePolicy(storedScope, json.read(rules, PolicyRules.class), schemaVersion, presetVersion, version);
                }).one();
    }

    private DatabaseClient.GenericExecuteSpec scoped(String sql, Scope scope) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    private static Scope scope(Row row) {
        return new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
    }

    private static MembershipStateEnum membershipState(Row row) {
        return value(MembershipStateEnum.values(), MembershipStateEnum::getValue, row.get("state", Integer.class));
    }

    private static <E> E value(E[] candidates, ToIntFunction<E> code, int stored) {
        for (E candidate : candidates) {
            if (code.applyAsInt(candidate) == stored) return candidate;
        }
        throw unavailable();
    }

    private static PlatformException missing() {
        return new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "governance-lock");
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "authorization-check");
    }

    private static PlatformException unavailable(Throwable failure) {
        var denied = unavailable();
        denied.initCause(failure);
        return denied;
    }

    /**
     * 已取得父范围、空间及成员行锁的事实，成员缺失用空值表达。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 15:51 ✾
     */
    record LockedWorkspace(Tenant tenant, Workspace workspace, Optional<TenantMembership> tenantMember,
                           Optional<WorkspaceMembership> member) {
    }
}
