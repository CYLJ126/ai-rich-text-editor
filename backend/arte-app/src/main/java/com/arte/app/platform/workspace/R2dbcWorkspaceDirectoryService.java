package com.arte.app.platform.workspace;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.identity.R2dbcRbacIdentityService.CurrentActor;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.application.workspace.WorkspaceViewMapper;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.WorkspaceBrowseBudget;
import com.arte.core.pojo.workspace.WorkspaceBrowseQuery;
import com.arte.core.pojo.workspace.WorkspaceBrowseResult;
import com.arte.core.pojo.workspace.WorkspaceCandidateKey;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceSummary;
import com.arte.core.pojo.workspace.WorkspaceViews.WorkspaceView;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 用当前主体、成员资格和策略批量验证工作区目录候选。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 08:34 ✾
 */
@Component
public final class R2dbcWorkspaceDirectoryService {
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore access;
    private final R2dbcWorkspaceDirectoryCandidateStore candidates;
    private final WorkspaceBrowseBudget budget;
    private final WorkspaceDefaultScopeStore defaultScopes;
    private final WorkspacePersonalLabels personalLabels;

    public R2dbcWorkspaceDirectoryService(DatabaseClient database, PublicTransactionRunner transactions,
                                          R2dbcRbacIdentityService identities, PlatformJson json,
                                          @Qualifier("platformWorkspaceClock") Clock clock,
                                          WorkspaceDirectoryProperties properties, WorkspaceDefaultScopeStore defaultScopes) {
        this.transactions = transactions;
        this.identities = identities;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.candidates = new R2dbcWorkspaceDirectoryCandidateStore(database);
        this.budget = properties.budget();
        this.defaultScopes = defaultScopes;
        this.personalLabels = new WorkspacePersonalLabels(identities, defaultScopes);
    }

    public Mono<TrustedActor> directoryActor(Authentication authentication) {
        Mono<CurrentActor> actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.map(CurrentActor::actor));
    }

    public Mono<WorkspaceBrowseResult> browseAccessible(TrustedActor actor, WorkspaceBrowseQuery query, WorkspaceCandidateKey after) {
        if (after != null && query.tenantId() != null && !query.tenantId().equals(after.scope().tenantId())) {
            return Mono.error(new IllegalArgumentException("browse boundary outside tenant"));
        }
        Principal principal = actor.principal();
        return readDirectory(principal, () -> defaultScopes.findDefaultScope(principal.subjectId()).flatMap(defaultScope ->
                scan(principal, query, after, 0, 0, System.nanoTime(), new ArrayList<>())
                        .flatMap(slice -> personalLabels.views(slice.records()).map(views ->
                                new WorkspaceBrowseResult(views.stream().map(view -> summary(view, defaultScope)).toList(),
                                        slice.nextBoundary(), slice.exhausted())))));
    }

    public Mono<PageResult<WorkspaceSummary>> listAccessible(Authentication authentication, PageQuery query) {
        long offset = Math.multiplyExact(query.current() - 1, query.size());
        return directoryActor(authentication).flatMap(actor -> {
            Principal principal = actor.principal();
            List<WorkspaceSummary> records = new ArrayList<>();
            return readDirectory(principal, () -> defaultScopes.findDefaultScope(principal.subjectId()))
                    .flatMap(scope -> scanAll(principal, null, 0, offset, query.size(), scope, records))
                    .map(total -> new PageResult<>(query.current(), query.size(), total, records));
        });
    }

    public Mono<Long> countAccessible(Authentication authentication) {
        return directoryActor(authentication).flatMap(actor ->
                scanAll(actor.principal(), null, 0, 0, 0, Optional.empty(), new ArrayList<>()));
    }

    private <T> Mono<T> readDirectory(Principal principal, Supplier<Mono<T>> read) {
        return transactions.readOnly(() -> identities.displayName(principal.subjectId())
                        .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "workspace-directory")))
                        .then(Mono.defer(read)))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcWorkspaceDirectoryService::unavailable);
    }

    private Mono<Long> scanAll(Principal principal, WorkspaceCandidateKey after, long total, long offset,
                               long size, Optional<Scope> defaultScope, List<WorkspaceSummary> records) {
        return readDirectory(principal, () -> candidates.workspaceCandidates(principal, null, after, 100).flatMap(page -> {
            if (page.records().isEmpty()) {
                return Mono.just(new ScanProgress(total, null, true));
            }
            verifyOrder(page.records(), after, null);
            return access.directoryWorkspaces(principal, page.records()).map(visible -> {
                long count = total;
                for (WorkspaceCandidateKey key : page.records()) {
                    WorkspaceSnapshot snapshot = visible.get(key.scope());
                    if (snapshot == null) {
                        continue;
                    }
                    if (count >= offset && records.size() < size) {
                        records.add(summary(WorkspaceViewMapper.workspace(snapshot), defaultScope));
                    }
                    count = Math.incrementExact(count);
                }
                return new ScanProgress(count, page.records().getLast(), page.exhausted());
            });
        })).flatMap(progress -> progress.exhausted() ? Mono.just(progress.total())
                : scanAll(principal, progress.after(), progress.total(), offset, size, defaultScope, records));
    }

    private Mono<BrowseSlice> scan(Principal principal, WorkspaceBrowseQuery query, WorkspaceCandidateKey after,
                                   int batches, int processed, long started, List<WorkspaceSnapshot> records) {
        if (batches >= budget.maxBatches() || processed >= budget.maxCandidates()
                || (batches > 0 && System.nanoTime() - started >= budget.maxWorkTime().toNanos())) {
            return Mono.just(new BrowseSlice(records, after, false));
        }
        int desired = batches == 0 ? Math.min(query.size() * 2, budget.batchSize()) : budget.batchSize();
        int limit = Math.min(desired, budget.maxCandidates() - processed);
        return candidates.workspaceCandidates(principal, query.tenantId(), after, limit).flatMap(page -> {
            if (page.records().isEmpty()) {
                return Mono.just(new BrowseSlice(records, null, true));
            }
            verifyOrder(page.records(), after, query.tenantId());
            return access.directoryWorkspaces(principal, page.records()).flatMap(visible -> {
                int consumed = 0;
                for (WorkspaceCandidateKey key : page.records()) {
                    consumed++;
                    WorkspaceSnapshot snapshot = visible.get(key.scope());
                    if (snapshot == null) {
                        continue;
                    }
                    if (!WorkspaceCandidateKey.from(snapshot.workspace()).equals(key)) {
                        throw unavailable(null);
                    }
                    if (snapshot.workspace().name().toLowerCase(Locale.ROOT).contains(query.search())) {
                        records.add(snapshot);
                        if (records.size() == query.size()) {
                            break;
                        }
                    }
                }
                boolean exhausted = page.exhausted() && consumed == page.records().size();
                WorkspaceCandidateKey boundary = exhausted ? null : page.records().get(consumed - 1);
                if (exhausted || records.size() == query.size()) {
                    return Mono.just(new BrowseSlice(records, boundary, exhausted));
                }
                return scan(principal, query, boundary, batches + 1, processed + consumed, started, records);
            });
        });
    }

    private static void verifyOrder(List<WorkspaceCandidateKey> keys, WorkspaceCandidateKey previous, String tenantId) {
        for (WorkspaceCandidateKey key : keys) {
            if ((previous != null && key.compareTo(previous) <= 0) || (tenantId != null && !tenantId.equals(key.scope().tenantId()))) {
                throw unavailable(null);
            }
            previous = key;
        }
    }

    private static WorkspaceSummary summary(WorkspaceView view, Optional<Scope> defaultScope) {
        return new WorkspaceSummary(view.scope(), view.name(), view.state(), view.currentRole(),
                defaultScope.filter(view.scope()::equals).isPresent(), view.version(), view.identity());
    }

    private record BrowseSlice(List<WorkspaceSnapshot> records, WorkspaceCandidateKey nextBoundary, boolean exhausted) {
    }

    private static PlatformException unavailable(Throwable cause) {
        PlatformException error = new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "workspace-directory");
        if (cause != null) {
            error.initCause(cause);
        }
        return error;
    }

    /**
     * 全量目录扫描已计入的可见记录及下一批边界。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 08:42 ✾
     */
    private record ScanProgress(long total, WorkspaceCandidateKey after, boolean exhausted) {
    }
}
