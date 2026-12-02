package com.arte.app.platform.article;

import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.tag.R2dbcResourceTagQueries;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.tag.ResourceTags;
import com.arte.core.pojo.tag.ResourceTags.Bindings;
import com.arte.core.pojo.tag.ResourceTags.Node;
import com.arte.core.pojo.tag.ResourceTags.State;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.*;
import static com.arte.core.pojo.tag.ResourceTags.BINDINGS_RECEIPT;

/**
 * 在 R2DBC 事务内核验文章授权并读取、替换公共标签绑定，保存文章版本和检索工作项。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 11:09 ✾
 */
@Component
public final class R2dbcArticleTagBindings {
    private static final String SET_BINDINGS = "tag:bindings:set";
    private static final int BATCH = 100;
    private final R2dbcArticleTagBindingStore store;
    private final R2dbcResourceTagQueries tags;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcArticleWriteAccess access;
    private final R2dbcArticleRevisionProjections projections;
    private final PlatformIdGenerator ids;
    private final PublicOutboxStore outbox;
    private final Clock clock;
    private final boolean enabled;

    public R2dbcArticleTagBindings(DatabaseClient database, PublicTransactionRunner transactions, R2dbcResourceTagQueries tags,
                                   R2dbcCommandReceiptStore receipts, PlatformJson json, PlatformIdGenerator ids, PublicOutboxStore outbox,
                                   @Qualifier("platformWorkspaceClock") Clock clock, Environment environment) {
        this.store = new R2dbcArticleTagBindingStore(database);
        this.tags = tags;
        this.receipts = receipts;
        this.ids = ids;
        this.outbox = outbox;
        this.clock = clock;
        this.enabled = environment.getProperty("arte.article.writing.enabled", Boolean.class, false);
        this.access = new R2dbcArticleWriteAccess(database, new R2dbcWorkspaceAccessStore(database, transactions, json, clock), json, clock, enabled);
        boolean indexed = enabled && environment.getProperty("arte.article.search.elasticsearch.enabled", Boolean.class, false);
        this.projections = new R2dbcArticleRevisionProjections(database, enabled, indexed, false, false);
    }

    public Mono<Bindings> get(Authentication auth, ResourceTags.Target resource) {
        requireArticle(resource.resource().type());
        var target = article(resource);
        return tags.authorized(auth, target.scope(), false, (principal, workspace) -> access.requireRead(principal, target, workspace)
                .then(store.version(target)).flatMap(current -> tags.bindingsInCurrentTransaction(resource).map(nodes -> new Bindings(resource, current, nodes))));
    }

    public Mono<CommandReceipt<Bindings>> set(Authentication auth, ResourceTags.Target resource, List<String> tagIds, long expected, CommandMeta meta) {
        PlatformChecks.version(expected, "expectedResourceVersion");
        PlatformChecks.require(tagIds != null, "tagIds required");
        Set<String> requested = new TreeSet<>();
        for (String id : tagIds) {
            ResourceTags.tagId(id, "tagId");
            requested.add(id);
        }
        requireArticle(resource.resource().type());
        var target = article(resource);
        var scope = target.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        List<String> fields = new ArrayList<>(List.of(ARTICLE.value(), target.articleId(), Long.toString(expected)));
        fields.addAll(requested);
        String digest = DefaultCommandExecutor.digest(fields);
        return tags.authorized(auth, scope, false, (principal, workspace) -> {
            var identity = new CommandIdentity(principal.subjectId(), range, SET_BINDINGS, meta.operationKey());
            var edit = new AccessRequest(scope, resource.resource(), ARTICLE_EDIT, "resource-tags");
            return access.requireRead(principal, target, workspace).then(receipts.findCurrent(identity)).map(stored -> replay(stored, resource, digest))
                    .switchIfEmpty(Mono.defer(() -> access.require(principal, workspace, edit).then(store.version(target)).flatMap(current -> {
                        if (current != expected) return Mono.error(failure(VERSION_CONFLICT));
                        return tags.bindingsInCurrentTransaction(resource)
                                .flatMap(old -> update(resource, target, identity, digest, current, old, requested));
                    })));
        });
    }

    private Mono<CommandReceipt<Bindings>> update(ResourceTags.Target resource, Target target, CommandIdentity identity, String digest,
                                                  long version, List<Node> old, Set<String> requested) {
        Set<String> existing = old.stream().map(Node::id).collect(Collectors.toCollection(TreeSet::new));
        Set<String> added = new TreeSet<>(requested);
        added.removeAll(existing);
        existing.removeAll(requested);
        Instant now = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        if (added.isEmpty() && existing.isEmpty()) {
            return save(identity, digest, operation, now, new Bindings(resource, version, old));
        }
        long next = Math.incrementExact(version);
        Mono<Void> verify = Flux.fromIterable(added).concatMap(id -> tags.getInCurrentTransaction(target.scope(), id).flatMap(node ->
                node.state() == State.ACTIVE ? Mono.empty() : Mono.error(failure(TAG_ARCHIVED))), 1).then();
        return verify.thenMany(Flux.fromIterable(existing).concatMap(id -> store.remove(target, id), 1))
                .thenMany(Flux.fromIterable(added).concatMap(id -> store.insert(target, identity.actorSubjectId(), id, now), 1))
                .then(store.advanceVersion(target, version, next))
                .then(projections.metadata(target, next, now))
                .then(Mono.defer(() -> changed(target, identity, operation, next, now)))
                .then(Mono.defer(() -> tags.bindingsInCurrentTransaction(resource)))
                .flatMap(nodes -> save(identity, digest, operation, now, new Bindings(resource, next, nodes)));
    }

    private Mono<Void> changed(Target target, CommandIdentity identity, String operation, long version, Instant now) {
        return store.audit(target, identity, operation, now, ids.nextId(), SET_BINDINGS)
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), SET_BINDINGS, 1, version, now,
                        Map.of("resourceType", ARTICLE.value(), "resourceId", target.articleId())))));
    }

    private Mono<CommandReceipt<Bindings>> save(CommandIdentity identity, String digest, String operation, Instant now, Bindings value) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED, value,
                value.resourceVersion(), now, PlatformTimes.notBefore(clock, now));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, BINDINGS_RECEIPT, receipt, 0))
                .filter(Boolean::booleanValue).switchIfEmpty(Mono.error(() -> failure(VERSION_CONFLICT))).thenReturn(receipt);
    }

    private static CommandReceipt<Bindings> replay(StoredCommandReceipt stored, ResourceTags.Target resource, String digest) {
        if (!stored.requestDigest().equals(digest)) throw failure(IDEMPOTENCY_CONFLICT);
        var receipt = stored.receipt();
        if (!BINDINGS_RECEIPT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Bindings value) || !resource.equals(value.target()) || value.resourceVersion() != receipt.resultVersion()) {
            throw failure(AUTHORITY_UNAVAILABLE);
        }
        return new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt());
    }

    public Mono<PageResult<ResourceRef>> resources(Authentication auth, Scope scope, String tag, ResourceType type, PageQuery page) {
        ResourceTags.tagId(tag, "tagId");
        return tags.authorized(auth, scope, false, (principal, workspace) -> tags.getInCurrentTransaction(scope, tag).flatMap(found -> {
            if (type != null) requireArticle(type);
            if (!enabled) return Mono.just(new PageResult<>(page.current(), page.size(), 0, List.of()));
            return resources(principal, workspace, scope, tag, page, "", 0, new ArrayList<>());
        }));
    }

    private Mono<PageResult<ResourceRef>> resources(Principal principal, WorkspaceSnapshot workspace, Scope scope, String tag, PageQuery page,
                                                    String after, long total, List<ResourceRef> visible) {
        long skip = (page.current() - 1) * page.size();
        return store.resources(scope, tag, after, BATCH).flatMap(candidates -> Flux.fromIterable(candidates).concatMap(id ->
                        access.requireRead(principal, new Target(scope, id), workspace).thenReturn(id).onErrorResume(PlatformException.class,
                                error -> error.getCode() == AUTHORITY_UNAVAILABLE ? Mono.error(error) : Mono.empty()), 1).collectList().flatMap(allowed -> {
                    long count = total;
                    for (String id : allowed) {
                        if (count++ >= skip && visible.size() < page.size()) {
                            visible.add(new ResourceRef(scope.tenantId(), ARTICLE, id));
                        }
                    }
                    return candidates.size() < BATCH ? Mono.just(new PageResult<>(page.current(), page.size(), count, visible))
                            : resources(principal, workspace, scope, tag, page, candidates.getLast(), count, visible);
                }));
    }

    private void requireArticle(ResourceType type) {
        if (!enabled || !ARTICLE.equals(type)) throw failure(INVALID_ARGUMENT);
    }

    private static Target article(ResourceTags.Target resource) {
        return new Target(resource.scope(), resource.resource().resourceId());
    }

    private static PlatformException failure(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-tags");
    }
}
