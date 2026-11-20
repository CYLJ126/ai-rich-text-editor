package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.DefaultWorkspaceLifecycleService;
import com.arte.core.application.workspace.DefaultWorkspaceLifecycleService.Capabilities;
import com.arte.core.application.workspace.DefaultWorkspaceLifecycleService.Record;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.workspace.ClosureWorkStateEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.workspace.ClosureBlocker;
import com.arte.core.pojo.workspace.ClosureOperation;
import com.arte.core.pojo.workspace.ClosurePreview;
import com.arte.core.pojo.workspace.ClosureView;
import com.arte.core.pojo.workspace.WorkspaceCommands.CloseWorkspace;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Qualifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/**
 * 在平台写事务内处理保留型关闭命令、进度查询和后台推进。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 20:01 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceClosureService {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcWorkspaceClosureService.class);
    private static final String CLOSE = "workspace:close";
    private static final String CLOSURE_WORKER_ACTOR = "system:workspace-closure";
    private static final Duration WORK_LEASE = Duration.ofSeconds(30);
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcWorkspaceWriteService writes;
    private final R2dbcWorkspaceClosureStore store;
    private final R2dbcWorkspaceRetentionChecks retention;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceMutationEffects effects;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final String worker = UUID.randomUUID().toString();

    public R2dbcWorkspaceClosureService(DatabaseClient database, PublicTransactionRunner transactions,
                                       R2dbcRbacIdentityService identities, R2dbcWorkspaceWriteService writes,
                                       PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock,
                                       R2dbcWorkspaceRetentionChecks retention, R2dbcCommandReceiptStore receipts,
                                       PublicOutboxStore outbox, PlatformIdGenerator ids) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.writes = writes;
        this.store = new R2dbcWorkspaceClosureStore(database, json);
        this.retention = retention;
        this.receipts = receipts;
        this.effects = new R2dbcWorkspaceMutationEffects(database, transactions, outbox, ids, clock);
        this.ids = ids;
        this.clock = clock;
    }

    public Mono<ClosurePreview> preview(Authentication authentication, Scope scope) {
        return currentScope(authentication, scope, current -> {
            if (!current.governor()) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
            if (current.defaultSpace()) return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
            var space = current.workspace();
            if (space.state() != WorkspaceStateEnum.ACTIVE && space.state() != WorkspaceStateEnum.ARCHIVED)
                return Mono.error(error(PlatformErrorCodeEnum.SPACE_CLOSING));
            return retention.inspect(scope).map(inspections -> {
                var blockers = new ArrayList<ClosureBlocker>();
                var counts = new TreeMap<String, Long>();
                retention.domains().forEach(domain -> {
                    var inspection = inspections.get(domain);
                    blockers.addAll(inspection.blockers());
                    inspection.retainedResources().forEach((key, value) -> counts.put(domain + ":" + key, value));
                });
                return new ClosurePreview(scope, blockers, counts, space.version());
            });
        });
    }

    public Mono<CommandReceipt<ClosureView>> close(Authentication authentication, CloseWorkspace command) {
        var scope = command.scope();
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(command.expectedWorkspaceVersion()), command.reason()));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()), CLOSE, meta.operationKey());
            return access.lock(principal, scope).flatMap(locked -> {
                var governance = Mono.defer(() -> writes.lifecycleContext(principal, scope, locked))
                        .filter(R2dbcWorkspaceWriteService.LifecycleContext::governor)
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)));
                return receipts.findCurrent(identity)
                        .flatMap(saved -> replay(saved, command, digest, governance))
                        .switchIfEmpty(Mono.defer(() -> governance.flatMap(current -> apply(command, identity, digest, current))));
            });
        }));
    }

    private Mono<CommandReceipt<ClosureView>> replay(StoredCommandReceipt saved, CloseWorkspace command, String digest,
                                                     Mono<R2dbcWorkspaceWriteService.LifecycleContext> governance) {
        if (!saved.requestDigest().equals(digest))
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, command.meta().traceId()));
        var receipt = saved.receipt();
        if (!DefaultWorkspaceLifecycleService.CLOSE_SCHEMA.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ClosureView view) || !view.scope().equals(command.scope())
                || !view.operationId().equals(receipt.operationId()) || view.version() != receipt.resultVersion())
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, command.meta().traceId()));
        return governance.then(lockOperation(command.scope(), receipt.operationId()))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                        view, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<ClosureView>> apply(CloseWorkspace command, CommandIdentity identity, String digest,
                                                    R2dbcWorkspaceWriteService.LifecycleContext current) {
        if (current.defaultSpace()) return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
        var workspace = current.workspace();
        var scope = workspace.scope();
        return store.ready().flatMap(installed -> {
            if (!installed) return Mono.error(error(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
            if (workspace.version() != command.expectedWorkspaceVersion()
                    || workspace.state() != WorkspaceStateEnum.ACTIVE && workspace.state() != WorkspaceStateEnum.ARCHIVED)
                return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
            return retention.inspect(scope).flatMap(inspections -> {
                if (inspections.values().stream().flatMap(inspection -> inspection.blockers().stream()).anyMatch(blocker -> !blocker.retryable()))
                    return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
                var now = PlatformTimes.businessNow(clock);
                var operation = new ClosureOperation(ids.nextId(), scope, identity.actorSubjectId(), command.reason(),
                        ClosureWorkStateEnum.PENDING, 0, now, now);
                long epoch = Math.incrementExact(workspace.authEpoch());
                return writes.transitionWorkspace(workspace, WorkspaceStateEnum.CLOSING, Math.incrementExact(workspace.version()), epoch, command.meta())
                        .then(database.sql("""
                                        UPDATE arte_platform_membership_invitation SET state = 2, version = version + 1
                                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = 0
                                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).then())
                        .then(store.insertOperation(operation, command.meta()))
                        .thenMany(Flux.fromIterable(retention.domains()).concatMap(domain -> store.ensureWork(operation, domain), 1)).then()
                        .then(effects.append(identity.actorSubjectId(), identity.scope(), CLOSE, operation.id(), epoch, Map.of("state", "CLOSING")))
                        .then(store.view(operation)).flatMap(view -> writes.save(identity, digest, command.meta(), operation.id(), now,
                                DefaultWorkspaceLifecycleService.CLOSE_SCHEMA, view, 0));
            });
        });
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    public Mono<Void> scan() {
        return Mono.defer(() -> store.ready().filter(Boolean::booleanValue).flatMap(ignored -> store.unfinished()))
                .flatMapMany(Flux::fromIterable)
                .concatMap(operation -> advance(operation.scope(), operation.id())
                        .onErrorResume(failure -> {
                            LOG.warn("Workspace closure remains pending, operation={}", operation.id(), failure);
                            return Mono.empty();
                        }), 1)
                .then();
    }

    /** 只推进旧事务或当前事务已登记的关闭操作。 */
    public Mono<Void> advance(Scope scope, String operationId) {
        var meta = new CommandMeta(operationId, "workspace-closure");
        return cleanArticleWork(scope, operationId).then(transactions.required(() -> lockWorkspaceForClosure(scope)
                .flatMap(workspace -> lockOperation(scope, operationId).flatMap(operation -> {
                    if (operation.state() == ClosureWorkStateEnum.DONE) return Mono.empty();
                    if (workspace.state() != WorkspaceStateEnum.CLOSING)
                        return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                    return Flux.fromIterable(retention.domains()).concatMap(domain -> store.ensureWork(operation, domain), 1).then()
                            .then(store.lockWork(operation)).flatMap(items -> recordProgress(workspace, operation, items, meta));
                }))));
    }

    private Mono<Void> cleanArticleWork(Scope scope, String operationId) {
        if (!retention.articleInstalled()) return Mono.empty();
        return transactions.required(() -> lockWorkspaceForClosure(scope)
                        .filter(workspace -> workspace.state() == WorkspaceStateEnum.CLOSING)
                        .flatMap(workspace -> lockOperation(scope, operationId))
                        .filter(operation -> operation.state() != ClosureWorkStateEnum.DONE)
                        .flatMap(operation -> retention.cancelArticleWork(scope, PlatformTimes.businessNow(clock))))
                .onErrorResume(failure -> {
                    LOG.warn("Article closure cleanup remains pending, operation={}", operationId, failure);
                    return Mono.empty();
                });
    }

    private Mono<Workspace> lockWorkspaceForClosure(Scope scope) {
        return access.lockTenant(scope.tenantId()).then(access.lockWorkspace(scope));
    }

    private Mono<ClosureOperation> lockOperation(Scope scope, String operationId) {
        return store.lockOperation(scope, operationId).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private Mono<Void> recordProgress(Workspace workspace, ClosureOperation operation,
                                      List<R2dbcWorkspaceClosureStore.WorkSnapshot> items, CommandMeta meta) {
        if (items.size() > 100) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        return retention.inspect(operation.scope()).flatMap(inspections -> Flux.fromIterable(items)
                .concatMap(item -> store.claim(item, worker, PlatformTimes.businessNow(clock), WORK_LEASE, meta)
                        .flatMap(claim -> {
                            var inspection = inspections.get(claim.domain());
                            if (inspection == null) inspection = retention.unavailable(claim.domain(), "PARTICIPANT_UNAVAILABLE");
                            var blockers = inspection.blockers();
                            return store.saveProgress(claim, blockers, meta).thenReturn(blockers.isEmpty());
                        }).defaultIfEmpty(false), 1)
                .collectList()
                .flatMap(results -> finishProgress(workspace, operation, !results.isEmpty() && results.stream().allMatch(Boolean::booleanValue), meta)));
    }

    private Mono<Void> finishProgress(Workspace workspace, ClosureOperation operation, boolean done, CommandMeta meta) {
        var state = done ? ClosureWorkStateEnum.DONE : ClosureWorkStateEnum.WAITING_EVIDENCE;
        var persisted = store.replaceOperation(operation, state, PlatformTimes.notBefore(clock, operation.updatedAt()), meta);
        if (!done) return persisted;
        var scope = operation.scope();
        long epoch = Math.incrementExact(workspace.authEpoch());
        return persisted.then(writes.transitionWorkspace(workspace, WorkspaceStateEnum.DELETED, Math.incrementExact(workspace.version()), epoch, meta))
                .then(effects.append(CLOSURE_WORKER_ACTOR, new CommandScope(scope.tenantId(), scope.workspaceId()), "workspace:deleted",
                        operation.id(), epoch, Map.of("retention", "PRESERVE")));
    }

    public Mono<Capabilities> capabilities(Authentication authentication, Scope scope) {
        return currentScope(authentication, scope, current -> store.ready().map(installed -> {
            boolean allowed = current.governor() && !current.defaultSpace();
            var state = current.workspace().state();
            boolean active = state == WorkspaceStateEnum.ACTIVE;
            boolean archived = state == WorkspaceStateEnum.ARCHIVED;
            return new Capabilities(allowed && active, allowed && archived, allowed && installed && (active || archived),
                    installed, current.defaultSpace());
        }));
    }

    public Mono<ClosureView> progress(Authentication authentication, Scope scope, String operationId) {
        return currentScope(authentication, scope, current -> {
            if (!current.governor()) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
            return lockOperation(scope, operationId).flatMap(store::view);
        });
    }

    public Mono<PageResult<Record>> list(Authentication authentication, PageQuery query) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> store.ready()
                .flatMap(installed -> installed ? store.listForGovernor(actor.actor().principal().subjectId(), query)
                        : Mono.just(new PageResult<>(query.current(), query.size(), 0, List.of())))));
    }

    public Mono<CommandReceipt<?>> receipt(Authentication authentication, String operationId) {
        PlatformChecks.id(operationId, "operationId");
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return receipts.findWorkspaceLifecycleReceipt(operationId).<CommandReceipt<?>>flatMap(located -> {
                var identity = located.identity();
                if (!identity.actorSubjectId().equals(principal.subjectId())) return Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
                var scope = new Scope(identity.scope().tenantId(), identity.scope().workspaceId());
                return access.lock(principal, scope).flatMap(locked -> writes.lifecycleContext(principal, scope, locked))
                        .filter(R2dbcWorkspaceWriteService.LifecycleContext::governor)
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                        .then(receipts.findCurrent(identity).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND))))
                        .map(stored -> lifecycleReceipt(located, stored, scope));
            });
        })).onErrorMap(failure -> !(failure instanceof PlatformException), failure -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
    }

    private static CommandReceipt<?> lifecycleReceipt(StoredCommandReceipt located, StoredCommandReceipt current, Scope scope) {
        var receipt = current.receipt();
        boolean expectedPayload = switch (current.identity().commandType()) {
            case CLOSE -> DefaultWorkspaceLifecycleService.CLOSE_SCHEMA.equals(current.resultSchema())
                    && receipt.value() instanceof ClosureView view && view.scope().equals(scope)
                    && view.operationId().equals(receipt.operationId()) && view.version() == receipt.resultVersion();
            case "workspace:archive", "workspace:restore" -> "workspace:view:v1".equals(current.resultSchema())
                    && receipt.value() instanceof WorkspaceView view && view.scope().equals(scope)
                    && view.version() == receipt.resultVersion();
            default -> false;
        };
        if (!current.equals(located) || receipt.status() != CommandStatusEnum.APPLIED || !expectedPayload)
            throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        return new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                receipt.value(), receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt());
    }

    private <T> Mono<T> currentScope(Authentication authentication, Scope scope,
                                     Function<R2dbcWorkspaceWriteService.LifecycleContext, Mono<T>> work) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            return access.lock(principal, scope).flatMap(locked -> writes.lifecycleContext(principal, scope, locked)).flatMap(work);
        }));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-lifecycle");
    }
}
