package com.arte.app.platform.assistant;

import com.arte.ai.pojo.assistant.Assistants.*;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.arte.ai.application.assistant.AssistantDefinitions.*;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.ASSISTANT;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.*;

/**
 * 助手目录、草稿、发布和停用的响应式事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 13:10 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class R2dbcAssistantManagement {
    private static final int SCAN_SIZE = 100;
    private final DatabaseClient database;
    private final R2dbcAssistantDefinitionStore rows;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcResourceAcl acl;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final PlatformJson json;
    private final ObjectProvider<R2dbcAssistantTrialStore> trials;

    public R2dbcAssistantManagement(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                    PlatformJson json, R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox,
                                    PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock,
                                    ObjectProvider<R2dbcAssistantTrialStore> trials) {
        this.database = database;
        this.rows = new R2dbcAssistantDefinitionStore(database, json);
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.clock = clock;
        this.json = json;
        this.trials = trials;
    }

    public Mono<CommandReceipt<Receipt>> create(Authentication auth, Scope scope, Content content, CommandMeta meta) {
        requireValidDraft(content);
        return write(auth, scope, meta, "create", ASSISTANT_READ, contentFields(content),
                (snapshot, operation) -> create(snapshot, content, operation));
    }

    public Mono<CommandReceipt<Receipt>> copy(Authentication auth, Scope scope, String sourceId, Long sourceVersion,
                                             Long sourceDraftRevision, CommandMeta meta) {
        requireId(sourceId);
        check((sourceVersion == null) != (sourceDraftRevision == null), INVALID_ARGUMENT);
        long version = sourceVersion == null ? sourceDraftRevision : sourceVersion;
        check(version > 0, INVALID_ARGUMENT);
        return write(auth, scope, meta, "copy", ASSISTANT_READ,
                List.of(sourceId, sourceVersion == null ? "draft" : "release", Long.toString(version)), (snapshot, operation) ->
                        requireResource(snapshot, sourceId, ASSISTANT_READ, true).flatMap(source -> {
                            Mono<Content> content = sourceVersion == null ? rows.draft(source.id(), true).map(draft -> {
                                check(draft.revision() == version, VERSION_CONFLICT);
                                return draft.content();
                            }) : rows.release(source.id(), version, true).map(Release::content);
                            return content.flatMap(value -> create(snapshot, value, operation));
                        }));
    }

    private Mono<Receipt> create(WorkspaceSnapshot snapshot, Content content, String operation) {
        requireRole(snapshot, ASSISTANT_CREATE);
        Scope scope = snapshot.workspace().scope();
        var now = PlatformTimes.businessNow(clock);
        String subject = snapshot.member().subjectId();
        var resource = new Resource(UUID.randomUUID().toString(), scope, UUID.randomUUID().toString(),
                State.DRAFT, null, 0, subject, now, subject, now);
        var draft = new Draft(resource.id(), 1, content, subject, now);
        return rows.insert(resource, draft).then(Mono.defer(() -> register(snapshot, resource, operation, now)))
                .thenReturn(receipt(resource, draft));
    }

    private Mono<Void> register(WorkspaceSnapshot snapshot, Resource resource, String operation, Instant now) {
        var scope = resource.scope();
        var ref = resource.ref();
        var descriptor = resource.descriptor();
        var root = new ResourceAccess(ref, descriptor.ownership(), ResourceVisibilityEnum.EXPLICIT, 0);
        var subject = resource.createdBy();
        var commandScope = new CommandScope(scope.tenantId(), scope.workspaceId());
        var identity = new CommandIdentity(subject, commandScope, "resource:register", "assistant-register:" + operation);
        var registration = ids.nextId();
        var digest = DefaultCommandExecutor.digest(List.of(scope.tenantId(), scope.workspaceId(), ref.type().value(),
                ref.resourceId(), Long.toString(resource.version()), subject, descriptor.domainState()));
        var target = new GrantTarget.Subject(subject, commandScope, snapshot.member().generation());
        var info = Map.of("resourceType", ref.type().value(), "resourceId", ref.resourceId(), "operationId", registration);
        return written(scoped(scope, """
                        INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                        VALUES (:key, :tenant, :workspace, :type, :id, :payload, 0)
                        """).bind("key", resourceKey(ref)).bind("type", ref.type().value()).bind("id", ref.resourceId()).bind("payload", json.write(root)))
                .thenMany(Flux.fromIterable(DefaultResourceAccessService.initialActions(ASSISTANT)).concatMap(action -> acl.insertGrant(
                        new ResourceGrant(ids.nextId(), ref, target, action, GrantStateEnum.ACTIVE, null, GrantSourceEnum.CREATION,
                                registration, subject, now, 0))))
                .then(Mono.defer(() -> acl.publishChange(root, snapshot, identity, "resource:registered", registration, now, 0, ids, outbox, info)))
                .then(Mono.defer(() -> acl.saveApplied(receipts, identity, "resource:access:v1", digest, registration, now,
                        DefaultResourceAccessService.view(root), 0)))
                .then(emit(resource, 1, operation, "created"));
    }

    public Mono<CommandReceipt<Receipt>> saveDraft(Authentication auth, Scope scope, String id, long expectedRevision,
                                                Content content, CommandMeta meta) {
        requireId(id);
        check(expectedRevision > 0, INVALID_ARGUMENT);
        requireValidDraft(content);
        var fields = new ArrayList<>(List.of(id, Long.toString(expectedRevision)));
        fields.addAll(contentFields(content));
        return write(auth, scope, meta, "save-draft", ASSISTANT_EDIT, fields, (snapshot, operation) ->
                requireResource(snapshot, id, ASSISTANT_EDIT, true).flatMap(resource -> {
                    check(resource.state() != State.DISABLED, ACCESS_DENIED);
                    return rows.draft(id, true).flatMap(old -> {
                        check(old.revision() == expectedRevision, VERSION_CONFLICT);
                        if (old.content().equals(content)) return Mono.just(receipt(resource, old));
                        var next = advance(snapshot, resource, resource.state(), resource.releaseVersion());
                        var draft = new Draft(id, Math.incrementExact(old.revision()), content, next.updatedBy(), next.updatedAt());
                        return rows.replaceDraft(draft, expectedRevision).then(rows.replaceResource(next, resource.version()))
                                .then(Mono.defer(() -> emit(next, draft.revision(), operation, "draft-saved"))).thenReturn(receipt(next, draft));
                    });
                }));
    }

    public Mono<CommandReceipt<Receipt>> publish(Authentication auth, Scope scope, String id, long expectedVersion,
                                               long expectedRevision, String trialId, CommandMeta meta) {
        requireId(id);
        requireId(trialId);
        check(expectedVersion >= 0 && expectedRevision > 0, INVALID_ARGUMENT);
        return write(auth, scope, meta, "publish", ASSISTANT_PUBLISH,
                List.of(id, Long.toString(expectedVersion), Long.toString(expectedRevision), trialId), (snapshot, operation) ->
                        requireResource(snapshot, id, ASSISTANT_PUBLISH, true).flatMap(resource -> {
                            check(resource.state() != State.DISABLED, ACCESS_DENIED);
                            return rows.draft(id, true).flatMap(draft -> {
                                check(resource.version() == expectedVersion && draft.revision() == expectedRevision, VERSION_CONFLICT);
                                requireComplete(draft.content());
                                var verifier = trials.getIfAvailable();
                                if (verifier == null) return Mono.error(error(CAPABILITY_NOT_ENABLED));
                                var previous = resource.releaseVersion() == null ? Mono.<Release>empty() : rows.release(id, resource.releaseVersion(), true);
                                String digest = contentDigest(draft.content());
                                return previous.doOnNext(value -> check(value.draftRevision() < expectedRevision, VERSION_CONFLICT))
                                        .then(trial(id, trialId)).flatMap(trial -> {
                                            check(trial.draftRevision() == expectedRevision && trial.contentDigest().equals(digest), VERSION_CONFLICT);
                                            return verifier.requireSucceeded(scope, trial);
                                        }).then(Mono.defer(() -> publish(snapshot, resource, draft, trialId, digest, operation)));
                            });
                        }));
    }

    private Mono<Receipt> publish(WorkspaceSnapshot snapshot, Resource resource, Draft draft, String trialId, String digest, String operation) {
        long version = resource.releaseVersion() == null ? 1 : Math.incrementExact(resource.releaseVersion());
        var next = advance(snapshot, resource, State.ACTIVE, version);
        var release = new Release(resource.id(), version, draft.revision(), trialId, digest, draft.content(), next.updatedBy(), next.updatedAt());
        return rows.insert(release).then(rows.replaceResource(next, resource.version()))
                .then(Mono.defer(() -> emit(next, draft.revision(), operation, "published"))).thenReturn(receipt(next, draft));
    }

    public Mono<CommandReceipt<Receipt>> disable(Authentication auth, Scope scope, String id, long expectedVersion, CommandMeta meta) {
        requireId(id);
        check(expectedVersion >= 0, INVALID_ARGUMENT);
        return write(auth, scope, meta, "disable", ASSISTANT_DISABLE, List.of(id, Long.toString(expectedVersion)), (snapshot, operation) ->
                requireResource(snapshot, id, ASSISTANT_DISABLE, true).flatMap(resource -> {
                    check(resource.version() == expectedVersion, VERSION_CONFLICT);
                    return rows.draft(id, true).flatMap(draft -> {
                        if (resource.state() == State.DISABLED) return Mono.just(receipt(resource, draft));
                        var next = advance(snapshot, resource, State.DISABLED, resource.releaseVersion());
                        return rows.replaceResource(next, expectedVersion)
                                .then(Mono.defer(() -> emit(next, draft.revision(), operation, "disabled"))).thenReturn(receipt(next, draft));
                    });
                }));
    }

    public Mono<Detail> get(Authentication auth, Scope scope, String id) {
        return withCurrent(auth, scope, snapshot -> detail(snapshot, id, true));
    }

    private Mono<Detail> detail(WorkspaceSnapshot snapshot, String id, boolean lock) {
        return requireResource(snapshot, id, ASSISTANT_READ, lock).flatMap(resource -> {
            var published = resource.releaseVersion() == null ? Mono.<Long>empty() :
                    rows.release(id, resource.releaseVersion(), lock).map(Release::draftRevision);
            return published.singleOptional().flatMap(revision -> rows.draft(id, lock)
                    .map(draft -> new Detail(resource, draft, revision.orElse(null))));
        });
    }

    public Mono<Capabilities> capabilities(Authentication auth, Scope scope, String id) {
        return read(auth, scope, snapshot -> {
            boolean create = DefaultRolePermissions.workspace(ASSISTANT_CREATE, snapshot) == AccessReasonEnum.ALLOWED;
            var denied = new Capabilities(create, false, false, false, false);
            if (id == null) return Mono.just(denied);
            return detail(snapshot, id, false).flatMap(detail -> {
                var resource = detail.resource();
                if (resource.state() == State.DISABLED) return Mono.just(denied);
                return Flux.fromIterable(List.of(ASSISTANT_EDIT, ASSISTANT_USE, ASSISTANT_PUBLISH, ASSISTANT_DISABLE))
                        .concatMap(action -> allowed(resource, snapshot, action, false)).collectList()
                        .map(values -> new Capabilities(create, values.get(0), values.get(0) && values.get(1), values.get(2), values.get(3)));
            });
        });
    }

    public Mono<Page<Managed>> managed(Authentication auth, Scope scope, String after, String name, int limit) {
        return directory(auth, scope, after, name, limit, ASSISTANT_READ, resource ->
                rows.draft(resource.id(), false).map(value -> new Managed(resource, value.content().displayName(), value.revision())), Managed::displayName);
    }

    public Mono<Page<Summary>> usable(Authentication auth, Scope scope, String after, String name, int limit) {
        return directory(auth, scope, after, name, limit, ASSISTANT_USE, resource ->
                rows.release(resource.id(), resource.releaseVersion(), false).map(release -> {
                    var content = release.content();
                    return new Summary(resource.id(), content.displayName(), content.description(), content.examplePrompts(), resource.profile(release.version()));
                }), Summary::displayName);
    }

    private <T> Mono<Page<T>> directory(Authentication auth, Scope scope, String after, String name, int limit, Action action,
                                        Function<Resource, Mono<T>> project, Function<T, String> displayName) {
        check(limit > 0 && limit <= SCAN_SIZE, INVALID_ARGUMENT);
        if (after != null) requireId(after);
        String query = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
        check(query.codePointCount(0, query.length()) <= 80, INVALID_ARGUMENT);
        return read(auth, scope, snapshot -> scan(snapshot, after == null ? "" : after, query, limit, action, project, displayName, new ArrayList<>()));
    }

    private <T> Mono<Page<T>> scan(WorkspaceSnapshot snapshot, String after, String query, int limit, Action action,
                                   Function<Resource, Mono<T>> project, Function<T, String> displayName, List<Tuple2<String, T>> matched) {
        String active = ASSISTANT_USE.equals(action) ? " AND state = 1" : "";
        return scoped(snapshot.workspace().scope(), "SELECT * FROM arte_ai_assistant_resource WHERE tenant_id = :tenant AND workspace_id = :workspace"
                        + " AND assistant_id > :after" + active + " ORDER BY assistant_id LIMIT :limit")
                .bind("after", after).bind("limit", SCAN_SIZE).map((row, metadata) -> rows.resource(row)).all().collectList().flatMap(resources ->
                        Flux.fromIterable(resources)
                                .concatMap(resource -> allowed(resource, snapshot, action, false).filter(Boolean::booleanValue)
                                        .flatMap(ignored -> project.apply(resource))
                                        .filter(value -> displayName.apply(value).toLowerCase(Locale.ROOT).contains(query))
                                        .map(value -> Tuples.of(resource.id(), value)))
                                .take(limit + 1L - matched.size()).collectList().flatMap(qualified -> {
                                    matched.addAll(qualified);
                                    if (matched.size() > limit)
                                        return Mono.just(new Page<>(matched.subList(0, limit).stream().map(Tuple2::getT2).toList(), matched.get(limit - 1).getT1()));
                                    if (resources.size() < SCAN_SIZE)
                                        return Mono.just(new Page<>(matched.stream().map(Tuple2::getT2).toList(), null));
                                    return scan(snapshot, resources.getLast().id(), query, limit, action, project, displayName, matched);
                                }));
    }

    public Mono<Page<Release>> versions(Authentication auth, Scope scope, String id, long after, int limit) {
        check(after >= 0 && limit > 0 && limit <= SCAN_SIZE, INVALID_ARGUMENT);
        return withCurrent(auth, scope, snapshot -> requireResource(snapshot, id, ASSISTANT_READ, true)
                .thenMany(rows.versions(id, after, limit + 1)).collectList()
                .map(values -> values.size() <= limit ? new Page<>(values, null)
                        : new Page<>(values.subList(0, limit), Long.toString(values.get(limit - 1).version()))));
    }

    private <T> Mono<T> withCurrent(Authentication auth, Scope scope, Function<WorkspaceSnapshot, Mono<T>> work) {
        return transactions.required(() -> identities.requireCurrentActor(auth)
                .flatMap(actor -> workspaces.currentSnapshot(actor.actor().principal(), scope)).flatMap(work));
    }

    private <T> Mono<T> read(Authentication auth, Scope scope, Function<WorkspaceSnapshot, Mono<T>> work) {
        return transactions.required(() -> identities.requireCurrentActor(auth)).flatMap(actor ->
                transactions.readOnly(() -> workspaces.displaySnapshot(actor.actor().principal(), scope)
                        .switchIfEmpty(Mono.error(() -> error(NOT_FOUND))).flatMap(snapshot -> {
                            requireRole(snapshot, WORKSPACE_READ);
                            return work.apply(snapshot);
                        })));
    }

    private Mono<CommandReceipt<Receipt>> write(Authentication auth, Scope scope, CommandMeta meta, String action, Action replayAction,
                                                  List<String> fields, BiFunction<WorkspaceSnapshot, String, Mono<Receipt>> work) {
        String digest = DefaultCommandExecutor.digest(fields);
        return withCurrent(auth, scope, snapshot -> {
            var identity = new CommandIdentity(snapshot.member().subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "assistant:" + action, meta.operationKey());
            return receipts.findCurrent(identity).flatMap(saved -> replay(snapshot, saved, meta, digest, replayAction))
                    .switchIfEmpty(Mono.defer(() -> {
                        var operation = ids.nextId();
                        var at = PlatformTimes.businessNow(clock);
                        return work.apply(snapshot, operation).flatMap(value ->
                                acl.saveApplied(receipts, identity, RECEIPT_SCHEMA, digest, operation, at, value, value.resourceVersion()));
                    }));
        });
    }

    private Mono<CommandReceipt<Receipt>> replay(WorkspaceSnapshot snapshot, StoredCommandReceipt stored, CommandMeta meta,
                                                  String digest, Action action) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(IDEMPOTENCY_CONFLICT, meta.traceId()));
        var saved = stored.receipt();
        if (!RECEIPT_SCHEMA.equals(stored.resultSchema()) || saved.status() != CommandStatusEnum.APPLIED
                || !(saved.value() instanceof Receipt value) || value.resourceVersion() != saved.resultVersion())
            return Mono.error(error(AUTHORITY_UNAVAILABLE));
        return requireResource(snapshot, value.assistantId(), action, true)
                .thenReturn(new CommandReceipt<>(saved.operationId(), saved.status(), CommandDeliveryEnum.REPLAYED, value,
                        saved.resultVersion(), saved.acceptedAt(), saved.completedAt()));
    }

    private Mono<Resource> requireResource(WorkspaceSnapshot snapshot, String id, Action action, boolean lock) {
        requireId(id);
        return rows.findResource(snapshot.workspace().scope(), id, lock)
                .flatMap(resource -> acl.check(resource.descriptor(), snapshot, action, AssistantAccessAdapter.domainDecision(action, resource.state().name()), lock)
                        .map(decision -> {
                            requireAllowed(decision.reason());
                            return resource;
                        }));
    }

    private Mono<Boolean> allowed(Resource resource, WorkspaceSnapshot snapshot, Action action, boolean lock) {
        return acl.check(resource.descriptor(), snapshot, action, AssistantAccessAdapter.domainDecision(action, resource.state().name()), lock)
                .map(decision -> decision.allowed()).onErrorResume(PlatformException.class, failure ->
                        failure.getCode() == NOT_FOUND ? Mono.just(false) : Mono.error(failure));
    }

    private Mono<Trial> trial(String id, String trialId) {
        return database.sql("""
                        SELECT draft_revision, actor_id, content_digest, context_snapshot_id, invocation_id FROM arte_ai_assistant_trial
                        WHERE assistant_id = :id AND trial_id = :trial FOR UPDATE
                        """).bind("id", id).bind("trial", trialId).map((row, metadata) -> new Trial(trialId, id, row.get("draft_revision", Long.class),
                        row.get("actor_id", String.class), row.get("content_digest", String.class), row.get("context_snapshot_id", String.class),
                        row.get("invocation_id", String.class))).one().switchIfEmpty(Mono.error(() -> error(NOT_FOUND)));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    private Resource advance(WorkspaceSnapshot snapshot, Resource old, State state, Long releaseVersion) {
        return new Resource(old.id(), old.scope(), old.profileId(), state, releaseVersion, Math.incrementExact(old.version()),
                old.createdBy(), old.createdAt(), snapshot.member().subjectId(), PlatformTimes.notBefore(clock, old.updatedAt()));
    }

    private Mono<Void> emit(Resource resource, long draftRevision, String operation, String event) {
        var scope = new CommandScope(resource.scope().tenantId(), resource.scope().workspaceId());
        var identity = new CommandIdentity(resource.updatedBy(), scope, "assistant:" + event, operation);
        var attributes = Map.of("assistantId", resource.id(), "draftRevision", Long.toString(draftRevision), "operationId", operation);
        return acl.appendChange(identity, "assistant:" + event, operation, PlatformTimes.businessNow(clock), resource.version(), ids, outbox, attributes);
    }

    private static Receipt receipt(Resource resource, Draft draft) {
        return new Receipt(resource.id(), resource.version(), draft.revision(),
                resource.releaseVersion() == null ? null : resource.profile(resource.releaseVersion()));
    }

    static Mono<Void> written(DatabaseClient.GenericExecuteSpec spec) {
        return spec.fetch().rowsUpdated().filter(count -> count == 1)
                .switchIfEmpty(Mono.error(() -> error(VERSION_CONFLICT))).then();
    }

    private static void requireRole(WorkspaceSnapshot snapshot, Action action) {
        requireAllowed(DefaultRolePermissions.workspace(action, snapshot));
    }

    private static void requireAllowed(AccessReasonEnum reason) {
        if (reason != AccessReasonEnum.ALLOWED) throw error(switch (reason) {
            case POLICY_DENIED -> POLICY_DENIED;
            case LIFECYCLE_DENIED -> SPACE_READ_ONLY;
            case TENANT_INACTIVE -> TENANT_INACTIVE;
            case NOT_FOUND, MEMBERSHIP_REQUIRED -> NOT_FOUND;
            case AUTHORITY_UNAVAILABLE -> AUTHORITY_UNAVAILABLE;
            default -> ACCESS_DENIED;
        });
    }

    static void check(boolean valid, PlatformErrorCodeEnum code) {
        if (!valid) throw error(code);
    }

    static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "assistant-management");
    }
}
