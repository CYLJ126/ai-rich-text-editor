package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.workspace.WorkspaceViewMapper;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.WorkspaceBrowseBudget;
import com.arte.core.pojo.workspace.WorkspaceBrowseQuery;
import com.arte.core.pojo.workspace.WorkspaceBrowseResult;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceSummary;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 用当前主体、成员资格和策略批量验证工作区目录候选。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 08:34 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.platform.workspace", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceDirectoryService {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final WorkspaceBrowseBudget budget;

    public R2dbcWorkspaceDirectoryService(DatabaseClient database, PublicTransactionRunner transactions,
                                          R2dbcRbacIdentityService identities, PlatformJson json,
                                          @Qualifier("platformWorkspaceClock") Clock clock,
                                          PlatformWorkspaceProperties properties) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.budget = properties.directory().budget();
    }

    public Mono<TrustedActor> directoryActor(Authentication authentication) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.map(R2dbcRbacIdentityService.CurrentActor::actor));
    }

    public Mono<WorkspaceBrowseResult> browseAccessible(TrustedActor actor, WorkspaceBrowseQuery query, WorkspaceCandidateKey after) {
        if (after != null && query.tenantId() != null && !query.tenantId().equals(after.scope().tenantId())) {
            return Mono.error(new IllegalArgumentException("browse boundary outside tenant"));
        }
        return transactions.readOnly(() -> identities.displayName(actor.principal().subjectId())
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "workspace-directory")))
                .flatMap(ignored -> defaultScope(actor.principal()).flatMap(defaultScope -> scan(actor.principal(), query,
                        after, defaultScope, 0, 0, System.nanoTime(), new ArrayList<>()))));
    }

    private Mono<Optional<Scope>> defaultScope(Principal principal) {
        return database.sql("""
                        SELECT default_tenant_id, default_workspace_id FROM arte_platform_workspace_preference WHERE subject_id = :subject
                        """).bind("subject", principal.subjectId())
                .map((row, metadata) -> new Scope(row.get("default_tenant_id", String.class), row.get("default_workspace_id", String.class)))
                .one().singleOptional();
    }

    private Mono<WorkspaceBrowseResult> scan(Principal principal, WorkspaceBrowseQuery query, WorkspaceCandidateKey after,
                                              Optional<Scope> defaultScope, int batches, int processed, long started,
                                              List<WorkspaceSummary> records) {
        if (batches >= budget.maxBatches() || processed >= budget.maxCandidates()
                || (batches > 0 && System.nanoTime() - started >= budget.maxWorkTime().toNanos())) {
            return Mono.just(new WorkspaceBrowseResult(records, after, false));
        }
        int desired = batches == 0 ? Math.min(query.size() * 2, budget.batchSize()) : budget.batchSize();
        int limit = Math.min(desired, budget.maxCandidates() - processed);
        return access.workspaceCandidates(principal, query.tenantId(), after, limit).flatMap(page -> {
            if (page.records().isEmpty()) return Mono.just(new WorkspaceBrowseResult(records, null, true));
            var previous = after;
            for (var key : page.records()) {
                if ((previous != null && key.compareTo(previous) <= 0)
                        || (query.tenantId() != null && !query.tenantId().equals(key.scope().tenantId()))) {
                    throw unavailable(null);
                }
                previous = key;
            }
            return access.directoryWorkspaces(principal, page.records()).flatMap(visible -> {
                int consumed = 0;
                for (var key : page.records()) {
                    consumed++;
                    var snapshot = visible.get(key.scope());
                    if (snapshot == null) continue;
                    if (!WorkspaceCandidateKey.from(snapshot.workspace()).equals(key)) throw unavailable(null);
                    if (snapshot.workspace().name().toLowerCase(Locale.ROOT).contains(query.search())) {
                        records.add(summary(snapshot, defaultScope));
                        if (records.size() == query.size()) break;
                    }
                }
                boolean exhausted = page.exhausted() && consumed == page.records().size();
                var boundary = exhausted ? null : page.records().get(consumed - 1);
                if (exhausted || records.size() == query.size()) return Mono.just(new WorkspaceBrowseResult(records, boundary, exhausted));
                return scan(principal, query, boundary, defaultScope, batches + 1, processed + consumed, started, records);
            });
        }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcWorkspaceDirectoryService::unavailable);
    }

    private static WorkspaceSummary summary(WorkspaceSnapshot snapshot, Optional<Scope> defaultScope) {
        var view = WorkspaceViewMapper.workspace(snapshot);
        return new WorkspaceSummary(view.scope(), view.name(), view.state(), view.currentRole(),
                defaultScope.filter(view.scope()::equals).isPresent(), view.version(), view.identity());
    }

    private static PlatformException unavailable(Throwable cause) {
        var error = new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "workspace-directory");
        if (cause != null) error.initCause(cause);
        return error;
    }
}
