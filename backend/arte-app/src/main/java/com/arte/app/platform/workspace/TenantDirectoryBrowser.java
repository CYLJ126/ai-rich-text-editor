package com.arte.app.platform.workspace;

import com.arte.app.platform.persistence.WorkspaceCursorStore;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.workspace.TenantBrowseQuery;
import com.arte.core.pojo.workspace.TenantDirectoryViews;
import com.arte.core.pojo.workspace.WorkspaceBrowseBudget;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 租户目录游标只保存续扫位置和条件，当前资格由核心查询重新检查。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/05 13:11 ✾
 */
public final class TenantDirectoryBrowser {

    private final R2dbcTenantGovernanceService tenants;
    private final WorkspaceCursorStore cursors;
    private final WorkspaceBrowseBudget budget;

    public TenantDirectoryBrowser(R2dbcTenantGovernanceService tenants, WorkspaceCursorStore cursors, WorkspaceBrowseBudget budget) {
        this.tenants = tenants;
        this.cursors = cursors;
        this.budget = budget;
    }

    public record Page(List<TenantDirectoryViews.Summary> records, String nextCursor, boolean exhausted) {
        public Page {
            records = List.copyOf(records);
            if (exhausted != (nextCursor == null)) throw new IllegalArgumentException("Invalid tenant navigation page");
        }
    }

    public Mono<Page> browse(Authentication authentication, String token, TenantBrowseQuery query) {
        return tenants.directoryActor(authentication).flatMap(actor -> browseAs(actor, token, query));
    }

    private Mono<Page> browseAs(TrustedActor actor, String token, TenantBrowseQuery query) {
        if (token == null) {
            return browseFrom(actor, query, null);
        }
        return cursors.loadTenant(token).flatMap(cursor -> {
            if (!cursor.subjectId().equals(actor.principal().subjectId()) || cursor.size() != query.size()
                    || !cursor.search().equals(query.search()) || cursor.type() != query.type())
                throw new IllegalArgumentException("Cursor context mismatch");
            return browseFrom(actor, query, cursor.afterTenantId());
        });
    }

    private Mono<Page> browseFrom(TrustedActor actor, TenantBrowseQuery query, String after) {
        return tenants.browseDirectory(actor, query, budget, after).flatMap(result -> {
            if (result.exhausted()) return Mono.just(new Page(result.records(), null, true));
            return cursors.saveTenant(new WorkspaceCursorStore.TenantCursor(actor.principal().subjectId(),
                            1, query.size(), query.search(), query.type(), result.nextBoundary()))
                    .map(next -> new Page(result.records(), next, false));
        });
    }
}
