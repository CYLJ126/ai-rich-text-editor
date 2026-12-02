package com.arte.app.platform.tag;

import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.tag.DefaultResourceTagService;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.tag.ResourceTags;
import com.arte.core.pojo.tag.ResourceTags.*;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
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
import java.util.*;
import java.util.function.BiFunction;

import static com.arte.core.enums.platform.PlatformErrorCodeEnum.*;

/**
 * 在同一 R2DBC 事务内变更公共标签树，并原子保存父节点状态、审计、Outbox 和回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 11:01 ✾
 */
@Component
public final class R2dbcResourceTagCommands {
    private final DatabaseClient database;
    private final R2dbcResourceTagTreeStore store;
    private final R2dbcResourceTagQueries queries;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final boolean articleSearch;

    public R2dbcResourceTagCommands(DatabaseClient database, R2dbcResourceTagQueries queries, R2dbcCommandReceiptStore receipts,
                                     PublicOutboxStore outbox, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock,
                                     Environment environment) {
        this.database = database;
        this.store = new R2dbcResourceTagTreeStore(database);
        this.queries = queries;
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.clock = clock;
        this.articleSearch = environment.getProperty("arte.article.writing.enabled", Boolean.class, false)
                && environment.getProperty("arte.article.search.elasticsearch.enabled", Boolean.class, false);
    }

    public Mono<CommandReceipt<Node>> create(Authentication auth, Scope scope, String parent, String name, CommandMeta meta) {
        ResourceTags.optionalTagId(parent, "parentId");
        String display = PlatformChecks.name(name);
        String normalized = DefaultResourceTagService.normalize(display);
        return treeCommand(auth, scope, meta, "tag:tree:create", Arrays.asList(parent, display), (identity, operation) ->
                checkParents(scope, parent, new HashSet<>()).then(store.uniqueName(scope, normalized, null))
                        .then(store.appendRank(scope, parent)).flatMap(rank -> {
                            String id = ids.nextId();
                            ResourceTags.tagId(id, "tagId");
                            return store.insert(scope, id, parent, rank, display, normalized, identity.actorSubjectId(), PlatformTimes.businessNow(clock))
                                    .then(Mono.defer(() -> changed(scope, identity, operation, id, 0)))
                                    .then(Mono.defer(() -> view(scope, id, parent)));
                        }));
    }

    public Mono<CommandReceipt<Node>> archive(Authentication auth, Scope scope, String id, long expected, CommandMeta meta) {
        validateVersion(id, expected);
        return treeCommand(auth, scope, meta, "tag:tree:archive", List.of(id, Long.toString(expected)), (identity, operation) ->
                requireVersion(scope, id, expected, State.ACTIVE).flatMap(old -> {
                    if (old.hasChildren()) return Mono.error(failure(TAG_HAS_ACTIVE_CHILDREN));
                    return updateState(scope, identity, operation, old, old.parentId(), old.rank(), State.ARCHIVED, PlatformTimes.businessNow(clock));
                }));
    }

    public Mono<CommandReceipt<Node>> rename(Authentication auth, Scope scope, String id, String name, long expected, CommandMeta meta) {
        validateVersion(id, expected);
        String display = PlatformChecks.name(name);
        String normalized = DefaultResourceTagService.normalize(display);
        return treeCommand(auth, scope, meta, "tag:tree:rename", List.of(id, Long.toString(expected), display), (identity, operation) ->
                requireVersion(scope, id, expected, State.ACTIVE).flatMap(old -> {
                    if (old.name().equals(display)) {
                        return queries.getInCurrentTransaction(scope, id);
                    }
                    long version = Math.incrementExact(expected);
                    Instant now = PlatformTimes.businessNow(clock);
                    return store.uniqueName(scope, normalized, id).then(store.rename(scope, id, display, normalized, version, expected))
                            .then(Mono.defer(() -> changed(scope, identity, operation, id, version, now)))
                            .then(Mono.defer(() -> refreshArticleSearch(scope, id, now)))
                            .then(Mono.defer(() -> queries.getInCurrentTransaction(scope, id)));
                }));
    }

    public Mono<CommandReceipt<Node>> move(Authentication auth, Scope scope, Move request, CommandMeta meta) {
        var fields = Arrays.asList(request.tagId(), Long.toString(request.expectedVersion()), request.targetParentId(),
                request.placement().name(), request.siblingId(), Objects.toString(request.expectedSiblingVersion(), null));
        return treeCommand(auth, scope, meta, "tag:tree:move", fields, (identity, operation) ->
                requireVersion(scope, request.tagId(), request.expectedVersion(), State.ACTIVE).flatMap(old ->
                        checkParents(scope, request.targetParentId(), new HashSet<>(Set.of(old.id())))
                                .then(queries.currentChildren(scope, request.targetParentId()))
                                .flatMap(children -> move(scope, identity, operation, request, old, children))));
    }

    private Mono<Node> move(Scope scope, CommandIdentity identity, String operation, Move request, Node old, List<Node> children) {
        var ordered = new ArrayList<>(children);
        int previous = indexOf(ordered, old.id());
        if (previous >= 0) ordered.remove(previous);
        int index = destinationIndex(request, ordered);
        if (previous == index) return queries.getInCurrentTransaction(scope, old.id());
        ordered.add(index, old);
        Set<String> affected = new LinkedHashSet<>();
        return Flux.range(0, ordered.size()).concatMap(rank -> {
            var node = ordered.get(rank);
            if (rank != index && node.rank() == rank) return Mono.empty();
            if (rank != index) affected.add(node.id());
            return store.writeState(scope, node, request.targetParentId(), rank, State.ACTIVE, null)
                    .flatMap(version -> changed(scope, identity, operation, node.id(), version));
        }, 1).then(Mono.defer(() -> {
            if (old.parentId() != null) affected.add(old.parentId());
            if (request.targetParentId() != null) affected.add(request.targetParentId());
            return view(scope, old.id(), List.copyOf(affected));
        }));
    }

    private static int destinationIndex(Move request, List<Node> nodes) {
        if (request.placement() == Placement.LAST) return nodes.size();
        int sibling = indexOf(nodes, request.siblingId());
        if (sibling < 0 || nodes.get(sibling).version() != request.expectedSiblingVersion()) throw failure(VERSION_CONFLICT);
        return request.placement() == Placement.BEFORE ? sibling : sibling + 1;
    }

    private static int indexOf(List<Node> nodes, String id) {
        for (int i = 0; i < nodes.size(); i++) {
            if (nodes.get(i).id().equals(id)) return i;
        }
        return -1;
    }

    public Mono<CommandReceipt<Node>> restore(Authentication auth, Scope scope, String id, String parent, long expected, CommandMeta meta) {
        validateVersion(id, expected);
        ResourceTags.optionalTagId(parent, "targetParentId");
        return treeCommand(auth, scope, meta, "tag:tree:restore", Arrays.asList(id, Long.toString(expected), parent), (identity, operation) ->
                requireVersion(scope, id, expected, State.ARCHIVED).flatMap(old ->
                        checkParents(scope, parent, new HashSet<>(Set.of(id))).then(store.appendRank(scope, parent))
                                .flatMap(rank -> updateState(scope, identity, operation, old, parent, rank, State.ACTIVE, null))));
    }

    private Mono<CommandReceipt<Node>> treeCommand(Authentication auth, Scope scope, CommandMeta meta, String type, List<String> fields,
                                                    BiFunction<CommandIdentity, String, Mono<Node>> work) {
        String digest = DefaultCommandExecutor.digest(fields);
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return queries.authorized(auth, scope, true, (principal, snapshot) -> {
            var identity = new CommandIdentity(principal.subjectId(), range, type, meta.operationKey());
            return receipts.findCurrent(identity).map(stored -> replay(stored, digest)).switchIfEmpty(Mono.defer(() -> {
                Instant accepted = PlatformTimes.businessNow(clock);
                String operation = ids.nextId();
                return work.apply(identity, operation).flatMap(node -> {
                    var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                            node, node.version(), accepted, PlatformTimes.notBefore(clock, accepted));
                    return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, ResourceTags.TAG_RECEIPT, receipt, 0))
                            .filter(Boolean::booleanValue).switchIfEmpty(Mono.error(() -> failure(VERSION_CONFLICT))).thenReturn(receipt);
                });
            }));
        });
    }

    private static CommandReceipt<Node> replay(StoredCommandReceipt stored, String digest) {
        if (!stored.requestDigest().equals(digest)) throw failure(IDEMPOTENCY_CONFLICT);
        var receipt = stored.receipt();
        if (!ResourceTags.TAG_RECEIPT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Node node) || receipt.resultVersion() != node.version()) throw failure(AUTHORITY_UNAVAILABLE);
        return new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                node, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt());
    }

    private Mono<Node> updateState(Scope scope, CommandIdentity identity, String operation, Node old, String parent, long rank, State state, Instant archived) {
        return store.writeState(scope, old, parent, rank, state, archived).flatMap(version -> changed(scope, identity, operation, old.id(), version))
                .then(Mono.defer(() -> view(scope, old.id(), parent)));
    }

    private Mono<Node> view(Scope scope, String id, String changedParent) {
        return view(scope, id, changedParent == null ? List.of() : List.of(changedParent));
    }

    private Mono<Node> view(Scope scope, String id, List<String> affected) {
        return queries.getInCurrentTransaction(scope, id).flatMap(node -> Flux.fromIterable(affected).concatMap(part -> queries.find(scope, part)
                        .map(row -> new BranchChange(row.id(), row.rank(), row.version(), row.hasChildren())), 1).collectList()
                .map(changes -> new Node(node.id(), node.parentId(), node.rank(), node.name(), node.state(), node.version(), node.archivedAt(),
                        node.hasChildren(), node.path(), changes)));
    }

    private Mono<Void> changed(Scope scope, CommandIdentity identity, String operation, String id, long version) {
        return changed(scope, identity, operation, id, version, PlatformTimes.businessNow(clock));
    }

    private Mono<Void> changed(Scope scope, CommandIdentity identity, String operation, String id, long version, Instant now) {
        String type = identity.commandType();
        var audit = scoped(scope, """
                INSERT INTO arte_platform_audit (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                VALUES (:id, :actor, :tenant, :workspace, :action, :operation, :reason, :sec, :nano)
                """).bind("id", ids.nextId()).bind("actor", identity.actorSubjectId()).bind("action", type).bind("operation", operation)
                .bind("reason", id).bind("sec", now.getEpochSecond()).bind("nano", now.getNano());
        return written(audit).then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), type, 1, version, now, Map.of("tagId", id)))));
    }

    private Mono<Void> refreshArticleSearch(Scope scope, String tag, Instant now) {
        if (!articleSearch) return Mono.empty();
        return scoped(scope, """
                        SELECT d.id, d.version FROM arte_platform_resource_tag b
                        JOIN arte_article_document d ON d.tenant_id = b.tenant_id AND d.workspace_id = b.workspace_id AND d.id = b.resource_id
                        WHERE b.tenant_id = :tenant AND b.workspace_id = :workspace AND b.tag_id = :tag AND b.resource_type = 'article' AND d.state = 'ACTIVE'
                        ORDER BY d.id FOR UPDATE
                        """).bind("tag", tag).map((row, metadata) -> Map.entry(row.get("id", String.class), row.get("version", Long.class)))
                .all().collectList().flatMapMany(Flux::fromIterable)
                .concatMap(article -> refreshArticleSearch(scope, article.getKey(), article.getValue(), now), 1).then();
    }

    private Mono<Void> refreshArticleSearch(Scope scope, String article, long version, Instant now) {
        return database.sql("""
                        UPDATE arte_article_search_work SET source_version = :version, state = 'PENDING', attempts = 0,
                            fencing = fencing + 1, run_at = :now, lease_until = NULL, error_code = NULL
                        WHERE kind = 'PRIVATE' AND resource_id = :id AND source_version <= :version
                        """).bind("id", article).bind("version", version).bind("now", now).fetch().rowsUpdated().flatMap(updated -> {
                    if (updated != 0) return Mono.empty();
                    return database.sql("SELECT source_version FROM arte_article_search_work WHERE kind = 'PRIVATE' AND resource_id = :id FOR UPDATE")
                            .bind("id", article).mapValue(Long.class).one().hasElement().flatMap(exists -> exists ? Mono.empty() :
                                    scoped(scope, """
                                            INSERT INTO arte_article_search_work (kind, resource_id, tenant_id, workspace_id, source_version, state,
                                                attempts, run_at, fencing) VALUES ('PRIVATE', :id, :tenant, :workspace, :version, 'PENDING', 0, :now, 0)
                                            """).bind("id", article).bind("version", version).bind("now", now).then());
                });
    }

    private Mono<Void> checkParents(Scope scope, String id, Set<String> visited) {
        if (id == null) return Mono.empty();
        if (!visited.add(id)) return Mono.error(failure(TAG_INVALID_PARENT));
        return queries.find(scope, id).flatMap(parent -> parent.state() == State.ACTIVE
                ? checkParents(scope, parent.parentId(), visited) : Mono.error(failure(VERSION_CONFLICT)));
    }

    private Mono<Node> requireVersion(Scope scope, String id, long version, State state) {
        return queries.find(scope, id).filter(node -> node.state() == state && node.version() == version)
                .switchIfEmpty(Mono.error(() -> failure(VERSION_CONFLICT)));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    private static void validateVersion(String id, long version) {
        ResourceTags.tagId(id, "tagId");
        PlatformChecks.version(version, "expectedVersion");
    }

    private static Mono<Void> written(DatabaseClient.GenericExecuteSpec sql) {
        return sql.fetch().rowsUpdated().filter(updated -> updated == 1).switchIfEmpty(Mono.error(() -> failure(VERSION_CONFLICT))).then();
    }

    private static PlatformException failure(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-tags");
    }
}
