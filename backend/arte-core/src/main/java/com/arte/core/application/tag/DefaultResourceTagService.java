package com.arte.core.application.tag;

import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.tag.ResourceTagService;
import com.arte.core.application.platform.CurrentPrincipalResolver;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceGovernanceLocks;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.tag.ResourceTags;
import com.arte.core.pojo.tag.ResourceTags.*;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.tag.ResourceTagAdapter;
import com.arte.core.spi.tag.ResourceTagStore;
import com.arte.core.spi.tag.TagDictionaryListener;
import com.arte.core.utils.platform.PlatformChecks;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_TAG_MANAGE;
import static com.arte.core.constant.platform.PlatformResourceTypes.WORKSPACE;
import static com.arte.core.enums.platform.PlatformErrorCodeEnum.*;

/**
 * 在工作空间门控和公共本地事务内维护标签树及受权资源绑定。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public final class DefaultResourceTagService implements ResourceTagService {

    private static final int RESOURCE_BATCH = 100;

    private final ResourceTagStore store;
    private final Map<ResourceType, ResourceTagAdapter> adapters;
    private final AuthorizationService authorization;
    private final WorkspaceWriteGuard guard;
    private final SynchronousTransactionRunner tx;
    private final DefaultCommandExecutor commands;
    private final SynchronousOutboxStore outbox;
    private final AuditSink audit;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final List<TagDictionaryListener> listeners;

    public DefaultResourceTagService(ResourceTagStore store, List<ResourceTagAdapter> adapters,
                                     AuthorizationService authorization, WorkspaceWriteGuard guard,
                                     SynchronousTransactionRunner tx, IdentityProvider identities, CommandReceiptStore receipts,
                                     SynchronousOutboxStore outbox, AuditSink audit, PlatformIdGenerator ids, Clock clock,
                                     List<TagDictionaryListener> listeners) {
        this.store = store;
        this.adapters = adapters.stream().collect(Collectors.toUnmodifiableMap(ResourceTagAdapter::resourceType, a -> a));
        this.authorization = authorization;
        this.guard = guard;
        this.tx = tx;
        this.commands = new DefaultCommandExecutor(tx, new CurrentPrincipalResolver(identities), receipts, ids, clock);
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.listeners = List.copyOf(listeners);
    }

    @Override
    public PageResult<Node> list(TrustedActor actor, Scope scope, String parentId, PageQuery page) {
        ResourceTags.optionalTagId(parentId, "parentId");
        return read(() -> {
            authorization.require(actor, workspace(scope, WORKSPACE_READ));
            if (parentId != null && tag(scope, parentId, false).state() != State.ACTIVE) {
                throw failure(NOT_FOUND);
            }
            var views = new Views(scope, false, true);
            return store.children(scope, parentId, page).map(views::node);
        });
    }

    @Override
    public PageResult<Node> search(TrustedActor actor, Scope scope, String term, boolean includeArchived, PageQuery page) {
        return search(actor, scope, term, includeArchived ? null : State.ACTIVE, false, page);
    }

    @Override
    public PageResult<Node> listArchived(TrustedActor actor, Scope scope, String term, PageQuery page) {
        return search(actor, scope, term, State.ARCHIVED, true, page);
    }

    private PageResult<Node> search(TrustedActor actor, Scope scope, String term, State state, boolean manage, PageQuery page) {
        String query = term == null || term.isBlank() ? "" : normalize(term);
        return read(() -> {
            authorization.require(actor, workspace(scope, WORKSPACE_READ));
            if (manage) authorization.require(actor, workspace(scope, WORKSPACE_TAG_MANAGE));
            var views = new Views(scope, false, true);
            return store.search(scope, query, state, page).map(views::node);
        });
    }

    @Override
    public Node get(TrustedActor actor, Scope scope, String tagId) {
        ResourceTags.tagId(tagId, "tagId");
        return read(() -> {
            authorization.require(actor, workspace(scope, WORKSPACE_READ));
            return new Views(scope, false, true).node(tag(scope, tagId, false));
        });
    }

    @Override
    public CommandReceipt<Node> create(TrustedActor actor, Scope scope, String parentId, String name, CommandMeta meta) {
        ResourceTags.optionalTagId(parentId, "parentId");
        String display = PlatformChecks.name(name);
        String normalized = normalize(display);
        return treeCommand(actor, scope, meta, "create", Arrays.asList(parentId, display), (operation, affected) -> {
            checkParent(scope, null, parentId);
            uniqueName(scope, normalized, null);
            Tag created = new Tag(ids.nextId(), parentId, appendRank(scope, parentId), display, normalized,
                    State.ACTIVE, 0, actor.principal().subjectId(), now(), null);
            ResourceTags.tagId(created.id(), "tagId");
            store.insert(scope, created);
            markParent(affected, parentId);
            dictionaryChanged(actor, scope, "create", operation, created);
            return created;
        });
    }

    @Override
    public CommandReceipt<Node> rename(TrustedActor actor, Scope scope, String tagId, String name, long expectedVersion,
                                       CommandMeta meta) {
        validateVersion(tagId, expectedVersion);
        String display = PlatformChecks.name(name);
        String normalized = normalize(display);
        return treeCommand(actor, scope, meta, "rename", List.of(tagId, Long.toString(expectedVersion), display), (operation, affected) -> {
            Tag previous = requireVersion(scope, tagId, expectedVersion, State.ACTIVE);
            if (previous.name().equals(display)) return previous;
            uniqueName(scope, normalized, tagId);
            Tag next = new Tag(previous.id(), previous.parentId(), previous.rank(), display, normalized, previous.state(),
                    Math.incrementExact(previous.version()), previous.createdBy(), previous.createdAt(), null);
            return update(actor, scope, "rename", operation, previous, next);
        });
    }

    @Override
    public CommandReceipt<Node> move(TrustedActor actor, Scope scope, Move move, CommandMeta meta) {
        return treeCommand(actor, scope, meta, "move", Arrays.asList(move.tagId(), Long.toString(move.expectedVersion()),
                move.targetParentId(), move.placement().name(), move.siblingId(),
                Objects.toString(move.expectedSiblingVersion(), null)), (operation, affected) -> {
            Tag previous = requireVersion(scope, move.tagId(), move.expectedVersion(), State.ACTIVE);
            checkParent(scope, previous.id(), move.targetParentId());
            List<Tag> children = new ArrayList<>(store.currentChildren(scope, move.targetParentId()));
            int oldIndex = indexOf(children, previous.id());
            if (oldIndex >= 0) children.remove(oldIndex);
            int index = children.size();
            if (move.placement() != Placement.LAST) {
                int sibling = indexOf(children, move.siblingId());
                if (sibling < 0 || children.get(sibling).version() != move.expectedSiblingVersion()) {
                    throw failure(VERSION_CONFLICT);
                }
                index = move.placement() == Placement.BEFORE ? sibling : sibling + 1;
            }
            if (oldIndex == index) return previous;
            children.add(index, previous);
            // 密集排序只写顺序改变的节点，源父级留下的间隙可继续使用。
            Tag moved = null;
            for (int i = 0; i < children.size(); i++) {
                Tag child = children.get(i);
                boolean moving = i == index;
                if (moving || child.rank() != i) {
                    Tag next = reposition(child, move.targetParentId(), i, State.ACTIVE, null);
                    update(actor, scope, "move", operation, child, next);
                    if (moving) moved = next;
                    else affected.add(next.id());
                }
            }
            markParent(affected, previous.parentId());
            markParent(affected, move.targetParentId());
            return Objects.requireNonNull(moved);
        });
    }

    @Override
    public CommandReceipt<Node> archive(TrustedActor actor, Scope scope, String tagId, long expectedVersion, CommandMeta meta) {
        validateVersion(tagId, expectedVersion);
        return treeCommand(actor, scope, meta, "archive", List.of(tagId, Long.toString(expectedVersion)), (operation, affected) -> {
            Tag previous = requireVersion(scope, tagId, expectedVersion, State.ACTIVE);
            if (store.hasChildren(scope, tagId, true)) throw failure(TAG_HAS_ACTIVE_CHILDREN);
            Tag next = reposition(previous, previous.parentId(), previous.rank(), State.ARCHIVED, now());
            markParent(affected, previous.parentId());
            return update(actor, scope, "archive", operation, previous, next);
        });
    }

    @Override
    public CommandReceipt<Node> restore(TrustedActor actor, Scope scope, String tagId, String targetParentId,
                                        long expectedVersion, CommandMeta meta) {
        validateVersion(tagId, expectedVersion);
        ResourceTags.optionalTagId(targetParentId, "targetParentId");
        return treeCommand(actor, scope, meta, "restore", Arrays.asList(tagId, Long.toString(expectedVersion), targetParentId),
                (operation, affected) -> {
                    Tag previous = requireVersion(scope, tagId, expectedVersion, State.ARCHIVED);
                    checkParent(scope, tagId, targetParentId);
                    Tag next = reposition(previous, targetParentId, appendRank(scope, targetParentId), State.ACTIVE, null);
                    markParent(affected, targetParentId);
                    return update(actor, scope, "restore", operation, previous, next);
                });
    }

    @Override
    public Bindings getBindings(TrustedActor actor, Target target) {
        return read(() -> {
            var adapter = adapter(target.resource().type());
            authorization.require(actor, access(target, adapter.readAction()));
            var descriptor = descriptor(adapter, target, false);
            boolean paths = checkedRead(actor, workspace(target.scope(), WORKSPACE_READ));
            return bindings(target, descriptor.version(), false, paths);
        });
    }

    @Override
    public CommandReceipt<Bindings> setBindings(TrustedActor actor, Target target, List<String> tagIds,
                                                long expectedResourceVersion, CommandMeta meta) {
        PlatformChecks.version(expectedResourceVersion, "expectedResourceVersion");
        PlatformChecks.require(tagIds != null, "tagIds required");
        Set<String> requested = new TreeSet<>();
        for (String id : tagIds) {
            ResourceTags.tagId(id, "tagId");
            requested.add(id);
        }
        ResourceTagAdapter adapter = adapter(target.resource().type());
        var readAccess = access(target, adapter.readAction());
        var editAccess = access(target, adapter.editAction());
        var workspaceRead = workspace(target.scope(), WORKSPACE_READ);
        List<String> fields = new ArrayList<>(List.of(target.resource().type().value(), target.resource().resourceId(),
                Long.toString(expectedResourceVersion)));
        fields.addAll(requested);
        // 范围门控与资源读取先于字典锁。字典命令在相同空间门控下执行。
        return tx.required(() -> guard.inCurrentTransaction(actor, List.of(readAccess), () ->
                commands.execute(actor, meta, commandScope(target.scope()), "tag:bindings:set", ResourceTags.BINDINGS_RECEIPT,
                        Bindings.class, fields, () -> {
                        }, saved -> {
                            descriptor(adapter, target, true);
                            if (saved.tags().stream().anyMatch(node -> node.parentId() != null || node.hasChildren() || node.rank() != 0)) {
                                authorization.requireInCurrentTransaction(actor, workspaceRead);
                            }
                        }, operation -> {
                            authorization.requireInCurrentTransaction(actor, editAccess);
                            long version = descriptor(adapter, target, true).version();
                            if (version != expectedResourceVersion) throw failure(VERSION_CONFLICT);
                            Set<String> existing = store.bindings(target, true).stream()
                                    .map(Tag::id).collect(Collectors.toCollection(TreeSet::new));
                            Set<String> added = new TreeSet<>(requested);
                            added.removeAll(existing);
                            Set<String> removed = new TreeSet<>(existing);
                            removed.removeAll(requested);
                            boolean paths;
                            if (!added.isEmpty()) {
                                authorization.requireInCurrentTransaction(actor, workspaceRead);
                                paths = true;
                            } else {
                                paths = checkedReadInCurrentTransaction(actor, workspaceRead);
                            }
                            if (added.isEmpty() && removed.isEmpty()) {
                                return new Result<>(bindings(target, version, true, paths), version);
                            }
                            for (String id : added) {
                                if (tag(target.scope(), id, true).state() != State.ACTIVE) throw failure(TAG_ARCHIVED);
                            }
                            store.changeBindings(target, added, removed, actor.principal().subjectId(), now());
                            long next = adapter.bindingsChanged(actor, target, version, operation);
                            if (next <= version || descriptor(adapter, target, true).version() != next) {
                                throw failure(AUTHORITY_UNAVAILABLE);
                            }
                            changed(actor, target.scope(), "tag:bindings:set", operation, next,
                                    Map.of("resourceType", target.resource().type().value(),
                                            "resourceId", target.resource().resourceId()));
                            return new Result<>(bindings(target, next, true, paths), next);
                        })));
    }

    @Override
    public PageResult<ResourceRef> listResources(TrustedActor actor, Scope scope, String tagId, ResourceType type, PageQuery page) {
        ResourceTags.tagId(tagId, "tagId");
        return read(() -> {
            authorization.require(actor, workspace(scope, WORKSPACE_READ));
            tag(scope, tagId, false);
            if (type != null) adapter(type);
            long skip = Math.multiplyExact(page.current() - 1, page.size());
            long total = 0;
            List<ResourceRef> visible = new ArrayList<>();
            ResourceRef after = null;
            while (true) {
                List<ResourceRef> candidates = store.resources(scope, tagId, type, after, RESOURCE_BATCH);
                List<AccessRequest> requests = new ArrayList<>();
                for (ResourceRef ref : candidates) {
                    var adapter = adapters.get(ref.type());
                    if (adapter == null) continue;
                    var target = new Target(scope, ref);
                    if (adapter.describe(ref, false).filter(data -> owns(data, target)).isPresent()) {
                        requests.add(access(target, adapter.readAction()));
                    }
                }
                if (!requests.isEmpty()) {
                    var decisions = authorization.batchCheck(actor, requests);
                    for (int i = 0; i < requests.size(); i++) {
                        var decision = decisions.get(i);
                        if (decision.reason() == AccessReasonEnum.AUTHORITY_UNAVAILABLE)
                            throw failure(AUTHORITY_UNAVAILABLE);
                        if (decision.allowed()) {
                            if (total >= skip && visible.size() < page.size()) visible.add(requests.get(i).resource());
                            total++;
                        }
                    }
                }
                if (candidates.size() < RESOURCE_BATCH) break;
                after = candidates.getLast();
            }
            return new PageResult<>(page.current(), page.size(), total, visible);
        });
    }

    @Override
    public void purgeBindingsInCurrentTransaction(ResourceTagAdapter caller, Target target) {
        WorkspaceGovernanceLocks.requireHeldWorkspace(tx, target.scope());
        if (caller != adapter(target.resource().type())) throw failure(ACCESS_DENIED);
        descriptor(caller, target, true);
        store.purgeBindings(target);
    }

    private static void markParent(Set<String> affected, String parentId) {
        if (parentId != null) affected.add(parentId);
    }

    private CommandReceipt<Node> treeCommand(TrustedActor actor, Scope scope, CommandMeta meta, String action,
                                             List<String> fields, BiFunction<String, Set<String>, Tag> work) {
        List<AccessRequest> checks = List.of(workspace(scope, WORKSPACE_READ), workspace(scope, WORKSPACE_TAG_MANAGE));
        return tx.required(() -> guard.inCurrentTransaction(actor, checks, () ->
                commands.execute(actor, meta, commandScope(scope), "tag:tree:" + action, ResourceTags.TAG_RECEIPT, Node.class,
                        fields, () -> {
                        }, saved -> {
                        }, operation -> {
                            Set<String> affected = new LinkedHashSet<>();
                            Tag changed = work.apply(operation, affected);
                            List<BranchChange> branchChanges = affected.stream().map(id -> {
                                Tag tag = tag(scope, id, true);
                                return new BranchChange(id, tag.rank(), tag.version(), store.hasChildren(scope, id, true));
                            }).toList();
                            return new Result<>(new Views(scope, true, true).node(changed, branchChanges), changed.version());
                        })));
    }

    private Bindings bindings(Target target, long version, boolean current, boolean paths) {
        var views = new Views(target.scope(), current, paths);
        return new Bindings(target, version, store.bindings(target, current).stream().map(views::node).toList());
    }

    private ResourceDescriptor descriptor(ResourceTagAdapter adapter, Target target, boolean current) {
        return adapter.describe(target.resource(), current).filter(value -> owns(value, target))
                .orElseThrow(() -> failure(NOT_FOUND));
    }

    private static boolean owns(ResourceDescriptor value, Target target) {
        return value.resource().equals(target.resource()) && value.ownership().tenantId().equals(target.scope().tenantId())
                && target.scope().workspaceId().equals(value.ownership().workspaceId());
    }

    private ResourceTagAdapter adapter(ResourceType type) {
        var result = adapters.get(type);
        if (result == null) throw failure(INVALID_ARGUMENT);
        return result;
    }

    private boolean checkedRead(TrustedActor actor, AccessRequest request) {
        var decision = authorization.check(actor, request);
        if (decision.reason() == AccessReasonEnum.AUTHORITY_UNAVAILABLE) throw failure(AUTHORITY_UNAVAILABLE);
        return decision.allowed();
    }

    private boolean checkedReadInCurrentTransaction(TrustedActor actor, AccessRequest request) {
        try {
            authorization.requireInCurrentTransaction(actor, request);
            return true;
        } catch (PlatformException denied) {
            return switch (denied.getCode()) {
                case ACCESS_DENIED, POLICY_DENIED -> false;
                default -> throw denied;
            };
        }
    }

    private <T> T read(Supplier<T> work) {
        return tx.readOnly(work);
    }

    private Tag tag(Scope scope, String tagId, boolean current) {
        return store.find(scope, tagId, current).orElseThrow(() -> failure(NOT_FOUND));
    }

    private void checkParent(Scope scope, String nodeId, String parentId) {
        Set<String> visited = new LinkedHashSet<>();
        if (nodeId != null) visited.add(nodeId);
        String id = parentId;
        while (id != null) {
            if (!visited.add(id)) throw failure(TAG_INVALID_PARENT);
            Tag parent = tag(scope, id, true);
            if (parent.state() != State.ACTIVE) throw failure(VERSION_CONFLICT);
            id = parent.parentId();
        }
    }

    private Tag requireVersion(Scope scope, String tagId, long version, State state) {
        Tag value = tag(scope, tagId, true);
        if (value.version() != version || value.state() != state) throw failure(VERSION_CONFLICT);
        return value;
    }

    private void uniqueName(Scope scope, String normalized, String ownId) {
        if (store.byName(scope, normalized).filter(tag -> !tag.id().equals(ownId)).isPresent()) {
            throw failure(TAG_NAME_CONFLICT);
        }
    }

    private long appendRank(Scope scope, String parentId) {
        List<Tag> children = store.currentChildren(scope, parentId);
        return children.isEmpty() ? 0 : Math.incrementExact(children.getLast().rank());
    }

    private static int indexOf(List<Tag> children, String id) {
        for (int i = 0; i < children.size(); i++) {
            if (children.get(i).id().equals(id)) return i;
        }
        return -1;
    }

    private static Tag reposition(Tag old, String parentId, long rank, State state, Instant archivedAt) {
        return new Tag(old.id(), parentId, rank, old.name(), old.normalizedName(), state,
                Math.incrementExact(old.version()), old.createdBy(), old.createdAt(), archivedAt);
    }

    private Tag update(TrustedActor actor, Scope scope, String action, String operation, Tag old, Tag next) {
        if (!store.update(scope, next, old.version())) throw failure(VERSION_CONFLICT);
        dictionaryChanged(actor, scope, action, operation, next);
        return next;
    }

    private void dictionaryChanged(TrustedActor actor, Scope scope, String action, String operation, Tag value) {
        var event = changed(actor, scope, "tag:tree:" + action, operation, value.version(), Map.of("tagId", value.id()));
        for (TagDictionaryListener listener : listeners) listener.changed(event);
    }

    private PublicEvent changed(TrustedActor actor, Scope scope, String action, String operation, long version,
                                Map<String, String> fields) {
        Instant at = now();
        var eventScope = commandScope(scope);
        audit.append(new AuditEntry(ids.nextId(), actor.principal().subjectId(), eventScope, action, operation,
                fields.getOrDefault("tagId", fields.getOrDefault("resourceId", "")), at));
        var event = new PublicEvent(ids.nextId(), eventScope, action, 1, version, at, fields);
        outbox.append(event);
        return event;
    }

    private Instant now() {
        return PlatformTimes.businessNow(clock);
    }

    private static AccessRequest workspace(Scope scope, Action action) {
        return access(new Target(scope, new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId())), action);
    }

    private static AccessRequest access(Target target, Action action) {
        return new AccessRequest(target.scope(), target.resource(), action, "resource-tags");
    }

    private static CommandScope commandScope(Scope scope) {
        return new CommandScope(scope.tenantId(), scope.workspaceId());
    }

    private static void validateVersion(String tagId, long version) {
        ResourceTags.tagId(tagId, "tagId");
        PlatformChecks.version(version, "expectedVersion");
    }

    public static String normalize(String name) {
        return PlatformChecks.name(Normalizer.normalize(PlatformChecks.name(name), Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT));
    }

    private static PlatformException failure(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-tags");
    }

    private final class Views {
        private final Scope scope;
        private final boolean current;
        private final boolean paths;
        private final Map<String, Tag> ancestors = new HashMap<>();

        private Views(Scope scope, boolean current, boolean paths) {
            this.scope = scope;
            this.current = current;
            this.paths = paths;
        }

        private Node node(Tag tag) {
            return node(tag, List.of());
        }

        private Node node(Tag tag, List<BranchChange> branchChanges) {
            List<PathItem> path = new ArrayList<>();
            if (paths) {
                Set<String> visited = new LinkedHashSet<>();
                visited.add(tag.id());
                String parentId = tag.parentId();
                while (parentId != null) {
                    if (!visited.add(parentId)) throw failure(AUTHORITY_UNAVAILABLE);
                    Tag parent = ancestors.computeIfAbsent(parentId, id -> DefaultResourceTagService.this.tag(scope, id, current));
                    path.add(new PathItem(parent.id(), parent.name(), parent.state()));
                    parentId = parent.parentId();
                }
            }
            return new Node(tag.id(), paths ? tag.parentId() : null, paths ? tag.rank() : 0, tag.name(), tag.state(), tag.version(),
                    tag.archivedAt(), paths && store.hasChildren(scope, tag.id(), current), path.reversed(), branchChanges);
        }
    }
}
