package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.application.platform.CurrentPrincipalResolver;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;

/**
 * 为目录、集合和共享写操作统一处理授权、幂等和审计。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 22:40 ✾
 */
public final class ArticleOrganizationCommands {

    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final SynchronousTransactionRunner transactions;
    private final DefaultCommandExecutor executor;
    private final SynchronousOutboxStore outbox;
    private final AuditSink audit;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final CommandReceiptStore receipts;

    public ArticleOrganizationCommands(AuthorizationService authorization, WorkspaceWriteGuard guard,
                                       SynchronousTransactionRunner transactions, IdentityProvider identities,
                                       CommandReceiptStore receipts, SynchronousOutboxStore outbox, AuditSink audit,
                                       PlatformIdGenerator ids, Clock clock) {
        this.authorization = authorization;
        this.guard = guard;
        this.transactions = transactions;
        this.executor = new DefaultCommandExecutor(transactions, new CurrentPrincipalResolver(identities), receipts, ids, clock);
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.receipts = receipts;
    }

    CommandReceipt<?> receipt(TrustedActor actor, Scope scope, String type, String key) {
        return receipts.find(new CommandIdentity(actor.principal().subjectId(), commandScope(scope), type, key))
                .orElseThrow(() -> new ArticleFailure(NOT_FOUND)).receipt();
    }

    <T> CommandReceipt<T> execute(TrustedActor actor, Scope scope, CommandMeta meta, String type, String schema,
                                  Class<T> resultClass, List<String> fields, List<AccessRequest> checks,
                                  Consumer<T> replay, Function<String, DefaultCommandExecutor.Result<T>> work) {
        return guarded(actor, checks, () -> executor.execute(actor, meta, commandScope(scope), type, schema, resultClass, fields,
                () -> {
                }, replay, work));
    }

    <T> T guarded(TrustedActor actor, List<AccessRequest> checks, Supplier<T> work) {
        return transactions.required(() -> guard.inCurrentTransaction(actor, checks, work));
    }

    void changed(TrustedActor actor, Scope scope, String type, String operation, String resourceId, long version) {
        Instant now = now();
        audit.append(new AuditEntry(id(), actor.principal().subjectId(), commandScope(scope), type, operation, resourceId, now));
        outbox.append(new PublicEvent(id(), commandScope(scope), type, 1, version, now, Map.of("resourceId", resourceId)));
    }

    boolean allows(TrustedActor actor, Scope scope, ResourceRef ref, Action action) {
        return authorization.check(actor, request(scope, ref, action)).allowed();
    }

    void requireCurrent(TrustedActor actor, Scope scope, ResourceRef ref, Action action) {
        authorization.requireInCurrentTransaction(actor, request(scope, ref, action));
    }

    static AccessRequest request(Scope scope, ResourceRef ref, Action action) {
        return new AccessRequest(scope, ref, action, "article-organization");
    }

    static CommandScope commandScope(Scope scope) {
        return new CommandScope(scope.tenantId(), scope.workspaceId());
    }

    static void expect(boolean match) {
        if (!match) {
            throw new ArticleFailure(VERSION_CONFLICT);
        }
    }

    String id() {
        return ids.nextId();
    }

    Instant now() {
        return PlatformTimes.businessNow(clock);
    }
}
