package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.workspace.WorkspaceViewMapper;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.pojo.workspace.WorkspaceCommands.RenameWorkspace;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceView;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_UPDATE;

/**
 * 工作区改名的响应式事务，保持既有授权、版本校验和幂等结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 15:51 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceRenameService {
    private static final String COMMAND = "workspace:rename";
    private static final String SCHEMA = "workspace:view:v1";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceMutationEffects effects;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcWorkspaceRenameService(DatabaseClient database, PublicTransactionRunner transactions,
                                      R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                      PublicOutboxStore outbox, PlatformJson json, PlatformIdGenerator ids,
                                      @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.receipts = receipts;
        this.effects = new R2dbcWorkspaceMutationEffects(database, transactions, outbox, ids, clock);
        this.ids = ids;
        this.clock = clock;
    }

    public Mono<CommandReceipt<WorkspaceView>> rename(Authentication authentication, RenameWorkspace command) {
        var actor = identities.requireCurrentActor(authentication);
        var scope = command.scope();
        var commandScope = new CommandScope(scope.tenantId(), scope.workspaceId());
        String digest = DefaultCommandExecutor.digest(List.of(
                Long.toString(command.expectedVersion()), command.name(), command.description()));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), commandScope, COMMAND, command.meta().operationKey());
            return access.lock(principal, scope).flatMap(locked -> {
                Mono<WorkspaceSnapshot> snapshot = access.snapshot(principal, scope, locked)
                        .onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.SPACE_CLOSING
                                ? new PlatformException(PlatformErrorCodeEnum.SPACE_READ_ONLY, "authorization-check") : failure);
                return receipts.findCurrent(identity)
                        .flatMap(saved -> replay(saved, command, digest, snapshot))
                        .switchIfEmpty(Mono.defer(() -> snapshot.flatMap(value -> apply(command, identity, digest, value))));
            });
        }));
    }

    private Mono<CommandReceipt<WorkspaceView>> replay(StoredCommandReceipt stored, RenameWorkspace command, String digest,
                                                       Mono<WorkspaceSnapshot> snapshot) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(error(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, command));
        }
        var receipt = stored.receipt();
        if (!SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof WorkspaceView view) || !view.scope().equals(command.scope())
                || receipt.resultVersion() != view.version()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, command));
        }
        return snapshot.thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                view, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<WorkspaceView>> apply(RenameWorkspace command, CommandIdentity identity, String digest,
                                                       WorkspaceSnapshot snapshot) {
        var permission = DefaultRolePermissions.workspace(WORKSPACE_UPDATE, snapshot);
        if (permission != AccessReasonEnum.ALLOWED) {
            var code = permission == AccessReasonEnum.LIFECYCLE_DENIED
                    ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
            return Mono.error(new PlatformException(code, "authorization-check"));
        }
        var previous = snapshot.workspace();
        if (previous.version() != command.expectedVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT, command));
        }
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var updated = new Workspace(previous.scope(), command.name(), command.description(), previous.state(), previous.createdBy(),
                Math.incrementExact(previous.version()), previous.authEpoch(), previous.createdAt(),
                PlatformTimes.notBefore(clock, previous.updatedAt()));
        return database.sql("""
                        UPDATE arte_platform_workspace SET name = :name, description = :description, version = :version, updated_at = :time
                        WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                        """).bind("name", updated.name()).bind("description", updated.description()).bind("version", updated.version())
                .bind("time", PlatformUtcTimes.encode(updated.updatedAt())).bind("tenant", updated.scope().tenantId())
                .bind("workspace", updated.scope().workspaceId()).bind("expected", previous.version()).fetch().rowsUpdated()
                .filter(changed -> changed == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, command)))
                .then(effects.append(identity.actorSubjectId(), identity.scope(), "workspace:renamed", operation, updated.version(),
                        Map.of("workspaceEpoch", Long.toString(updated.authEpoch()))))
                .then(Mono.defer(() -> {
                    var changed = WorkspaceAccessSupport.validateWorkspaceSnapshot(snapshot.tenant(), updated.scope(), updated,
                            snapshot.member(), snapshot::policy, false, clock);
                    var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                            WorkspaceViewMapper.workspace(changed), updated.version(), accepted, PlatformTimes.notBefore(clock, accepted));
                    return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, SCHEMA, receipt, 0))
                            .filter(Boolean::booleanValue)
                            .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT, command)))
                            .thenReturn(receipt);
                }));
    }

    private static PlatformException error(PlatformErrorCodeEnum code, RenameWorkspace command) {
        return new PlatformException(code, command.meta().traceId());
    }
}
