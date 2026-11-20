package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.DefaultCommandReceiptQueryService;
import com.arte.core.application.workspace.DefaultWorkspacePolicies;
import com.arte.core.application.workspace.DefaultWorkspacePreferenceService;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.WorkspaceViewMapper;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantRoleEnum;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.PersonalTenantPolicyTemplate;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.UpdatePreference;
import com.arte.core.pojo.workspace.WorkspaceViews.PersonalWorkspaceView;
import com.arte.core.pojo.workspace.WorkspaceViews.PreferenceView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.arte.app.platform.workspace.R2dbcWorkspaceWriteService.writeOne;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;

/**
 * 使用同一 R2DBC 事务初始化个人租户、默认空间、策略和偏好，并复核回执引用的可见性。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 16:48 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcPersonalWorkspaceService {
    private static final String INITIALIZE = "personal:initialize";
    private static final String SCHEMA = "personal:view:v1";
    private static final String PREFERENCE_UPDATE = "preference:update";
    private static final String PREFERENCE_SCHEMA = "preference:view:v1";
    private static final Comparator<Scope> SCOPE_ORDER = Comparator.comparing(Scope::tenantId).thenComparing(Scope::workspaceId);
    private static final CommandScope GLOBAL = new CommandScope(null, null);
    private static final String REQUEST_DIGEST = DefaultCommandExecutor.digest(List.of());

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceWriteService workspaces;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcWorkspaceMutationEffects effects;
    private final DefaultWorkspacePolicies defaults;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcPersonalWorkspaceService(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                         R2dbcCommandReceiptStore receipts, R2dbcWorkspaceWriteService workspaces, PublicOutboxStore outbox,
                                         DefaultWorkspacePolicies defaults, PlatformJson json, PlatformIdGenerator ids,
                                         @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.workspaces = workspaces;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.effects = new R2dbcWorkspaceMutationEffects(database, transactions, outbox, ids, clock);
        this.defaults = defaults;
        this.json = json;
        this.ids = ids;
        this.clock = clock;
    }

    public Mono<CommandReceipt<PersonalWorkspaceView>> initialize(Authentication authentication, CommandMeta meta) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), GLOBAL, INITIALIZE, meta.operationKey());
            return currentPreference(principal.subjectId()).singleOptional().flatMap(preference -> receipts.findCurrent(identity)
                    .singleOptional().flatMap(saved -> {
                        if (preference.isEmpty()) {
                            if (saved.isPresent()) return Mono.error(unavailable());
                            return initializeMissing(current.actor(), identity, meta);
                        }
                        var latest = preference.get();
                        var cached = saved.orElse(null);
                        var refs = references(latest);
                        if (cached != null && SCHEMA.equals(cached.resultSchema())
                                && cached.receipt().value() instanceof PersonalWorkspaceView recorded) {
                            refs.addAll(references(recorded.preference()));
                        }
                        return lockParents(refs).then(Mono.defer(() -> cached == null
                                ? saveExisting(principal, latest, identity, meta) : replay(principal, latest, cached, meta)));
                    }));
        }));
    }

    public Mono<PreferenceView> getPreference(Authentication authentication) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return ownPreference(principal).flatMap(preference -> lockParents(references(preference))
                    .then(requirePreferenceRead(principal, preference.defaultScope())).then(visiblePreferences(principal, preference)));
        }));
    }

    public Mono<CommandReceipt<?>> receipt(Authentication authentication, String operationId) {
        PlatformChecks.id(operationId, "operationId");
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> receipts.findByOperationId(operationId, List.of(INITIALIZE, PREFERENCE_UPDATE))
                .flatMap(located -> {
                    var principal = current.actor().principal();
                    if (!located.identity().actorSubjectId().equals(principal.subjectId())) {
                        return Mono.error(new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "command-receipt"));
                    }
                    var scopes = DefaultCommandReceiptQueryService.validateAndTargets(located);
                    var value = located.receipt().value();
                    PreferenceView saved = value instanceof PersonalWorkspaceView view ? view.preference() : (PreferenceView) value;
                    return ownPreference(principal).flatMap(preference -> {
                                if (!preference.defaultScope().equals(saved.defaultScope())) return Mono.error(unavailable());
                                return lockParents(scopes).thenMany(Flux.fromStream(() -> scopes.stream().sorted(SCOPE_ORDER)))
                                        .concatMap(scope -> requirePreferenceRead(principal, scope)
                                                .onErrorMap(PlatformException.class, DefaultCommandReceiptQueryService::workspaceVisibilityError), 1).then();
                            }).then(Mono.defer(() -> value instanceof PersonalWorkspaceView view ? validatePersonalReceipt(principal, view) : Mono.empty()))
                            .then(receipts.lockUnchanged(located))
                            .<CommandReceipt<?>>map(stored -> DefaultCommandReceiptQueryService.replay(stored.receipt()));
                })));
    }

    private Mono<Void> validatePersonalReceipt(Principal principal, PersonalWorkspaceView view) {
        Scope scope = view.workspace().scope();
        if (!scope.equals(view.preference().defaultScope())) return Mono.error(unavailable());
        return access.currentSnapshot(principal, scope).filter(snapshot -> {
            var tenant = snapshot.tenant().tenant();
            return tenant.id().equals(view.tenant().id()) && tenant.type() == TenantTypeEnum.PERSONAL
                    && principal.subjectId().equals(tenant.personalSubjectId()) && snapshot.tenant().member().role() == TenantRoleEnum.OWNER
                    && snapshot.member().role() == WorkspaceRoleEnum.OWNER;
        }).switchIfEmpty(Mono.error(R2dbcPersonalWorkspaceService::unavailable)).then();
    }

    public Mono<CommandReceipt<PreferenceView>> updatePreference(Authentication authentication, UpdatePreference command) {
        var meta = command.meta();
        if (command.favorites().size() > 100) return Mono.error(new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, meta.traceId()));
        String digest = DefaultCommandExecutor.digest(DefaultWorkspacePreferenceService.digestFields(command));
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), GLOBAL, PREFERENCE_UPDATE, meta.operationKey());
            return ownPreference(principal).flatMap(preference -> receipts.findCurrent(identity)
                    .flatMap(saved -> replayPreference(principal, preference, saved, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> savePreference(principal, preference, command, identity, digest))));
        }));
    }

    private Mono<CommandReceipt<PreferenceView>> replayPreference(Principal principal, PreferenceView current, StoredCommandReceipt saved,
                                                                  String digest, CommandMeta meta) {
        if (!saved.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = saved.receipt();
        if (!PREFERENCE_SCHEMA.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof PreferenceView value) || !value.defaultScope().equals(current.defaultScope())
                || value.version() != receipt.resultVersion()) return Mono.error(unavailable());
        return requirePreferenceScopes(principal, references(value)).thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(),
                CommandDeliveryEnum.REPLAYED, value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<PreferenceView>> savePreference(Principal principal, PreferenceView current, UpdatePreference command,
                                                                 CommandIdentity identity, String digest) {
        var meta = command.meta();
        if (current.version() != command.expectedPreferenceVersion())
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId()));
        var value = new PreferenceView(current.defaultScope(), command.startupScope(), command.lastScope(), command.favorites(),
                Math.incrementExact(current.version()));
        return requirePreferenceScopes(principal, references(value)).then(Mono.defer(() -> {
            String operation = ids.nextId();
            Instant accepted = PlatformTimes.businessNow(clock);
            var update = database.sql("""
                            UPDATE arte_platform_workspace_preference
                            SET startup_tenant_id = :startTenant, startup_workspace_id = :startWorkspace,
                                last_tenant_id = :lastTenant, last_workspace_id = :lastWorkspace, favorites = :favorites, version = :version
                            WHERE subject_id = :subject AND version = :expected
                            """).bind("subject", principal.subjectId()).bind("expected", current.version())
                    .bind("favorites", json.writeWorkspaceFavorites(value.favorites())).bind("version", value.version());
            update = bindScope(update, "startTenant", "startWorkspace", value.startupScope());
            update = bindScope(update, "lastTenant", "lastWorkspace", value.lastScope());
            return writeOne(update, meta).then(effects.append(principal.subjectId(), GLOBAL, "preference:updated", operation, value.version(), Map.of()))
                    .then(Mono.defer(() -> workspaces.save(identity, digest, meta, operation, accepted, PREFERENCE_SCHEMA, value, value.version())));
        }));
    }

    private Mono<PreferenceView> ownPreference(Principal principal) {
        return currentPreference(principal.subjectId())
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "preference-read")));
    }

    private Mono<Void> requirePreferenceScopes(Principal principal, Set<Scope> refs) {
        return lockParents(refs).thenMany(Flux.fromStream(() -> refs.stream().sorted(SCOPE_ORDER))
                .concatMap(scope -> requirePreferenceRead(principal, scope))).then();
    }

    private Mono<Void> requirePreferenceRead(Principal principal, Scope scope) {
        return access.currentSnapshot(principal, scope).map(snapshot -> DefaultRolePermissions.workspace(WORKSPACE_READ, snapshot))
                .flatMap(reason -> reason == AccessReasonEnum.ALLOWED ? Mono.empty()
                        : Mono.error(new PlatformException(switch (reason) {
                            case LIFECYCLE_DENIED -> PlatformErrorCodeEnum.SPACE_READ_ONLY;
                            case POLICY_DENIED -> PlatformErrorCodeEnum.POLICY_DENIED;
                            default -> PlatformErrorCodeEnum.ACCESS_DENIED;
                        }, "preference-target")));
    }

    private static DatabaseClient.GenericExecuteSpec bindScope(DatabaseClient.GenericExecuteSpec statement, String tenant, String workspace, Scope scope) {
        return scope == null ? statement.bindNull(tenant, String.class).bindNull(workspace, String.class)
                : statement.bind(tenant, scope.tenantId()).bind(workspace, scope.workspaceId());
    }

    private Mono<CommandReceipt<PersonalWorkspaceView>> initializeMissing(TrustedActor actor, CommandIdentity identity, CommandMeta meta) {
        String subject = actor.principal().subjectId();
        return database.sql("SELECT id FROM arte_platform_tenant WHERE personal_subject_id = :subject FOR UPDATE")
                .bind("subject", subject).mapValue(String.class).one().hasElement().flatMap(exists -> exists
                        ? Mono.error(unavailable())
                        : currentTemplate().flatMap(template -> create(actor, identity, meta, template)));
    }

    private Mono<PersonalTenantPolicyTemplate> currentTemplate() {
        return database.sql("""
                        SELECT revision.rules, revision.members_may_create_workspace, revision.policy_schema_version,
                               revision.role_preset_version, revision.version
                        FROM arte_platform_personal_policy_template_head head
                        JOIN arte_platform_personal_policy_template revision ON revision.version = head.version
                        WHERE head.id = 1 FOR UPDATE
                        """).map((row, metadata) -> new PersonalTenantPolicyTemplate(json.read(row.get("rules", String.class), PolicyRules.class),
                        row.get("members_may_create_workspace", Boolean.class), row.get("policy_schema_version", Integer.class),
                        row.get("role_preset_version", Integer.class), row.get("version", Long.class))).one()
                .switchIfEmpty(Mono.error(R2dbcPersonalWorkspaceService::unavailable))
                .onErrorMap(failure -> !(failure instanceof PlatformException), failure -> {
                    var unavailable = unavailable();
                    unavailable.initCause(failure);
                    return unavailable;
                });
    }

    private Mono<CommandReceipt<PersonalWorkspaceView>> create(TrustedActor actor, CommandIdentity identity, CommandMeta meta,
                                                               PersonalTenantPolicyTemplate template) {
        WorkspaceAccessSupport.requirePolicyVersion(template.policySchemaVersion(), template.rolePresetVersion());
        Instant acceptedAt = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var scope = new Scope(ids.nextId(), ids.nextId());
        var principal = actor.principal();
        String subject = principal.subjectId();
        Instant createdAt = PlatformTimes.businessNow(clock);
        var workspace = new Workspace(scope, "个人空间", "", WorkspaceStateEnum.ACTIVE, subject, 0, 0, createdAt, createdAt);
        var policy = template.instantiate(scope.tenantId());
        var tenantInsert = database.sql("""
                        INSERT INTO arte_platform_tenant (id, name, type, personal_subject_id, state, created_by, version, auth_epoch, created_at, updated_at)
                        VALUES (:tenant, '个人', :type, :subject, :state, :subject, 0, 0, :now, :now)
                        """).bind("tenant", scope.tenantId()).bind("type", TenantTypeEnum.PERSONAL.getValue()).bind("subject", subject)
                .bind("state", TenantStateEnum.ACTIVE.getValue()).bind("now", PlatformUtcTimes.encode(createdAt));
        var memberInsert = database.sql("""
                        INSERT INTO arte_platform_tenant_member (id, tenant_id, subject_id, role, state, generation, version)
                        VALUES (:id, :tenant, :subject, :owner, :state, 0, 0)
                        """).bind("id", ids.nextId()).bind("tenant", scope.tenantId()).bind("subject", subject)
                .bind("owner", TenantRoleEnum.OWNER.getValue()).bind("state", MembershipStateEnum.ACTIVE.getValue());
        var policyInsert = database.sql("""
                        INSERT INTO arte_platform_tenant_policy (tenant_id, rules, members_may_create_workspace, policy_schema_version,
                            role_preset_version, version, personal_template_version)
                        VALUES (:tenant, :rules, :creation, :schema, :preset, 0, :template)
                        """).bind("tenant", scope.tenantId()).bind("rules", json.write(policy.rules()))
                .bind("creation", policy.membersMayCreateWorkspace()).bind("schema", policy.policySchemaVersion())
                .bind("preset", policy.rolePresetVersion()).bind("template", template.version());
        var preferenceInsert = database.sql("""
                        INSERT INTO arte_platform_workspace_preference (subject_id, default_tenant_id, default_workspace_id, favorites, version)
                        VALUES (:subject, :tenant, :workspace, :favorites, 0)
                        """).bind("subject", subject).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                .bind("favorites", json.writeWorkspaceFavorites(Set.of()));
        return writeOne(tenantInsert, meta).then(writeOne(memberInsert, meta)).then(writeOne(policyInsert, meta))
                .then(workspaces.insertWorkspace(workspace, defaults.workspace(scope, policy), meta)).then(writeOne(preferenceInsert, meta))
                .then(workspaces.provision(actor, scope, operation))
                .then(effects.append(subject, new CommandScope(scope.tenantId(), scope.workspaceId()), "personal:initialized", operation, 0,
                        Map.of("tenantEpoch", "0", "workspaceEpoch", "0", "personalTemplateVersion", Long.toString(template.version()))))
                .then(currentPreference(subject).switchIfEmpty(Mono.error(R2dbcPersonalWorkspaceService::unavailable)))
                .flatMap(preference -> existing(principal, preference))
                .flatMap(view -> workspaces.save(identity, REQUEST_DIGEST, meta, operation, acceptedAt, SCHEMA, view, 0));
    }

    private Mono<CommandReceipt<PersonalWorkspaceView>> saveExisting(Principal principal, PreferenceView preference, CommandIdentity identity,
                                                                     CommandMeta meta) {
        Instant acceptedAt = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return existing(principal, preference)
                .flatMap(view -> workspaces.save(identity, REQUEST_DIGEST, meta, operation, acceptedAt, SCHEMA, view, preference.version()));
    }

    private Mono<CommandReceipt<PersonalWorkspaceView>> replay(Principal principal, PreferenceView preference, StoredCommandReceipt saved, CommandMeta meta) {
        if (!REQUEST_DIGEST.equals(saved.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = saved.receipt();
        if (!SCHEMA.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof PersonalWorkspaceView recorded)) return Mono.error(unavailable());
        return existing(principal, preference).flatMap(current -> {
            if (!recorded.tenant().id().equals(current.tenant().id()) || !recorded.workspace().scope().equals(current.workspace().scope())) {
                return Mono.error(unavailable());
            }
            var refs = references(recorded.preference());
            refs.remove(recorded.workspace().scope());
            return Flux.fromIterable(refs).concatMap(scope -> access.currentSnapshot(principal, scope)).then(Mono.just(
                    new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                            recorded, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt())));
        });
    }

    private Mono<PersonalWorkspaceView> existing(Principal principal, PreferenceView preference) {
        Scope scope = preference.defaultScope();
        return access.lockTenant(scope.tenantId()).onErrorMap(R2dbcPersonalWorkspaceService::notFound, ignored -> unavailable())
                .filter(tenant -> tenant.type() == TenantTypeEnum.PERSONAL && principal.subjectId().equals(tenant.personalSubjectId()))
                .switchIfEmpty(Mono.error(R2dbcPersonalWorkspaceService::unavailable))
                .then(access.currentSnapshot(principal, scope))
                .filter(snapshot -> snapshot.tenant().member().role() == TenantRoleEnum.OWNER && snapshot.member().role() == WorkspaceRoleEnum.OWNER)
                .switchIfEmpty(Mono.error(R2dbcPersonalWorkspaceService::unavailable))
                .flatMap(snapshot -> visiblePreferences(principal, preference).map(visible -> new PersonalWorkspaceView(
                        WorkspaceViewMapper.tenant(snapshot.tenant()), WorkspaceViewMapper.workspace(snapshot), visible)));
    }

    private Mono<PreferenceView> visiblePreferences(Principal principal, PreferenceView preference) {
        var optional = references(preference);
        var primary = preference.defaultScope();
        optional.remove(primary);
        return Flux.fromStream(() -> optional.stream().sorted(SCOPE_ORDER)).concatMap(scope -> requirePreferenceRead(principal, scope).thenReturn(scope)
                        .onErrorResume(PlatformException.class, failure -> switch (failure.getCode()) {
                            case NOT_FOUND, TENANT_INACTIVE, SPACE_READ_ONLY, POLICY_DENIED, ACCESS_DENIED -> Mono.empty();
                            default -> Mono.error(failure);
                        })).collect(HashSet<Scope>::new, HashSet::add).map(visible -> {
                    visible.add(primary);
                    var startup = preference.startupScope();
                    var last = preference.lastScope();
                    var favorites = new HashSet<>(preference.favorites());
                    favorites.retainAll(visible);
                    return new PreferenceView(primary, startup == null || visible.contains(startup) ? startup : primary,
                            visible.contains(last) ? last : null, favorites, preference.version());
                });
    }

    private Mono<Void> lockParents(Set<Scope> references) {
        return Flux.fromStream(() -> references.stream().map(Scope::tenantId).distinct().sorted())
                .concatMap(tenant -> access.lockTenant(tenant).onErrorResume(R2dbcPersonalWorkspaceService::notFound, ignored -> Mono.empty())).then();
    }

    private Mono<PreferenceView> currentPreference(String subject) {
        return database.sql("""
                        SELECT default_tenant_id, default_workspace_id, startup_tenant_id, startup_workspace_id,
                               last_tenant_id, last_workspace_id, favorites, version
                        FROM arte_platform_workspace_preference WHERE subject_id = :subject FOR UPDATE
                        """).bind("subject", subject).map((row, metadata) -> new PreferenceView(
                        new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class)),
                        optionalScope(row.get("startup_tenant_id", String.class), row.get("startup_workspace_id", String.class)),
                        optionalScope(row.get("last_tenant_id", String.class), row.get("last_workspace_id", String.class)),
                        json.readWorkspaceFavorites(row.get("favorites", String.class)), row.get("version", Long.class))).one();
    }

    private static Set<Scope> references(PreferenceView preference) {
        var refs = new HashSet<>(preference.favorites());
        refs.add(preference.defaultScope());
        if (preference.startupScope() != null) refs.add(preference.startupScope());
        if (preference.lastScope() != null) refs.add(preference.lastScope());
        return refs;
    }

    private static Scope optionalScope(String tenant, String workspace) {
        return tenant == null && workspace == null ? null : new Scope(tenant, workspace);
    }

    private static boolean notFound(Throwable failure) {
        return failure instanceof PlatformException rejected && rejected.getCode() == PlatformErrorCodeEnum.NOT_FOUND;
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "personal-initialize");
    }
}
