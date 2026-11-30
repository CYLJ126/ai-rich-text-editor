package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.infrastructure.ArticleOrganizationStore;
import com.arte.article.infrastructure.ArticleOrganizationStore.CollectionRow;
import com.arte.article.infrastructure.ArticleOrganizationStore.Relation;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.api.access.ResourceRegistrationService;
import com.arte.core.api.collection.ResourceCollectionService;
import com.arte.core.application.platform.DefaultCommandExecutor.Result;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.collection.CollectionMemberChange;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.*;
import com.arte.core.spi.platform.SynchronousTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.*;

import static com.arte.article.application.ArticleOrganizationCommands.expect;
import static com.arte.article.application.ArticleOrganizationCommands.request;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleOrganization.COLLECTION_RESULT;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 管理文章集合及成员关系。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 22:40 ✾
 */
public final class ArticleCollectionService implements ResourceCollectionService {

    public static final String COLLECTION_VIEW_RESULT = "article:collection-view:v1";
    private static final int BATCH = 100;
    private final ArticleOrganizationStore store;
    private final AuthorizationService authorization;
    private final ResourceRegistrationService registration;
    private final ArticleResourceAccess descriptors;
    private final ArticleOrganizationCommands commands;
    private final SynchronousTransactionRunner transactions;
    private final ArticleSharingService sharing;

    public ArticleCollectionService(ArticleOrganizationStore store, AuthorizationService authorization,
                                    ResourceRegistrationService registration, ArticleResourceAccess descriptors,
                                    ArticleOrganizationCommands commands, SynchronousTransactionRunner transactions,
                                    ArticleSharingService sharing) {
        this.store = store;
        this.authorization = authorization;
        this.registration = registration;
        this.descriptors = descriptors;
        this.commands = commands;
        this.transactions = transactions;
        this.sharing = sharing;
    }

    @Override
    public ResourceCollection get(TrustedActor actor, Scope scope, ResourceRef collection) {
        return getView(actor, scope, collection).collection();
    }

    public CollectionView getView(TrustedActor actor, Scope scope, ResourceRef ref) {
        checkType(ref);
        return transactions.readOnly(() -> {
            if (!commands.allows(actor, scope, ref, COLLECTION_READ)) {
                throw new ArticleFailure(NOT_FOUND);
            }
            return view(find(scope, ref, false));
        });
    }

    public PageResult<CollectionView> list(TrustedActor actor, Scope scope, PageQuery page) {
        return list(actor, scope, page, false);
    }

    public PageResult<CollectionView> list(TrustedActor actor, Scope scope, PageQuery page, boolean trashed) {
        return transactions.readOnly(() -> {
            List<CollectionView> visible = new ArrayList<>();
            long total = 0;
            long start = (page.current() - 1) * page.size();
            String after = "";
            for (; ; ) {
                List<CollectionRow> rows = store.collections(scope, after, BATCH, trashed);
                if (rows.isEmpty()) {
                    break;
                }
                List<AccessDecision> checks = authorization.batchCheck(actor, rows.stream()
                        .map(row -> request(scope, row.view().resource(), trashed ? COLLECTION_RESTORE : COLLECTION_READ)).toList());
                for (int index = 0; index < rows.size(); index++) {
                    if (checks.get(index).allowed() && total++ >= start && visible.size() < page.size()) {
                        visible.add(view(rows.get(index)));
                    }
                }
                after = rows.getLast().view().resource().resourceId();
            }
            return new PageResult<>(page.current(), page.size(), total, visible);
        });
    }

    @Override
    public MemberPage listMembers(TrustedActor actor, Scope scope, ResourceRef ref, PageQuery page) {
        return transactions.readOnly(() -> listMembersInReadSnapshot(actor, scope, ref, page));
    }

    MemberPage listMembersInReadSnapshot(TrustedActor actor, Scope scope, ResourceRef ref, PageQuery page) {
        checkType(ref);
        if (!commands.allows(actor, scope, ref, COLLECTION_READ)) {
            throw new ArticleFailure(NOT_FOUND);
        }
        CollectionRow collection = find(scope, ref, false);
        long start = (page.current() - 1) * page.size();
        long visible = 0;
        List<ResourceRef> selected = new ArrayList<>();
        for (long offset = 0; ; offset += BATCH) {
            List<Relation> rows = store.members(scope, ref.resourceId(), null, false, BATCH, offset);
            if (rows.isEmpty()) {
                break;
            }
            List<ResourceRef> refs = rows.stream().map(row -> article(scope, row.articleId())).toList();
            List<AccessDecision> checks = authorization.batchCheck(actor, refs.stream()
                    .map(article -> request(scope, article, ARTICLE_READ)).toList());
            for (int index = 0; index < rows.size(); index++) {
                if (checks.get(index).allowed() && visible++ >= start && selected.size() < page.size()) {
                    selected.add(refs.get(index));
                }
            }
        }
        return new MemberPage(collection.view().membershipVersion(), new PageResult<>(page.current(), page.size(), visible, selected));
    }

    public CommandReceipt<CollectionView> create(TrustedActor actor, Scope scope, CommandMeta meta,
                                                 String name, String description, String cover) {
        String title = PlatformChecks.name(name);
        String about = PlatformChecks.description(description);
        String safeCover = new Metadata("", cover).cover();
        ResourceRef workspace = new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
        return commands.execute(actor, scope, meta, "article:collection:create", COLLECTION_VIEW_RESULT,
                CollectionView.class, Arrays.asList(title, about, safeCover),
                List.of(request(scope, workspace, COLLECTION_CREATE)),
                result -> commands.requireCurrent(actor, scope, result.collection().resource(), COLLECTION_READ), operation -> {
                    CollectionView value = insert(actor, scope, meta, title, about, safeCover, operation);
                    ResourceRef ref = value.collection().resource();
                    commands.changed(actor, scope, "article:collection:created", operation, ref.resourceId(), 0);
                    return new Result<>(value, 0);
                });
    }

    public CommandReceipt<CollectionView> copy(TrustedActor actor, Container source, CommandMeta meta,
                                               long expected, long expectedMembers, String name, String description,
                                               String cover, List<String> selected) {
        checkType(source.resource());
        Scope scope = source.scope();
        PlatformChecks.version(expected, "version");
        PlatformChecks.version(expectedMembers, "membershipVersion");
        if (selected.size() > 98 || Set.copyOf(selected).size() != selected.size()) {
            throw new IllegalArgumentException("invalid copy selection");
        }
        String title = PlatformChecks.name(name);
        String about = PlatformChecks.description(description);
        String safeCover = new Metadata("", cover).cover();
        List<String> fields = new ArrayList<>(Arrays.asList(source.resource().resourceId(), Long.toString(expected),
                Long.toString(expectedMembers), title, about, safeCover));
        fields.addAll(selected);
        ResourceRef workspace = new ResourceRef(scope.tenantId(), WORKSPACE, scope.workspaceId());
        List<AccessRequest> checks = new ArrayList<>(List.of(request(scope, source.resource(), COLLECTION_READ),
                request(scope, workspace, COLLECTION_CREATE)));
        for (String id : selected) {
            com.arte.article.contract.ArticleContracts.resourceId(id);
            checks.add(request(scope, article(scope, id), ARTICLE_READ));
        }
        return commands.execute(actor, scope, meta, "article:collection:copy", COLLECTION_VIEW_RESULT, CollectionView.class,
                fields, checks, value -> commands.requireCurrent(actor, scope, value.collection().resource(), COLLECTION_READ),
                operation -> {
                    ResourceCollection original = find(scope, source.resource(), true).view();
                    expect(original.version() == expected && original.membershipVersion() == expectedMembers);
                    List<Relation> relations = store.members(scope, source.resource().resourceId(), selected, true, 98, 0);
                    expect(relations.size() == selected.size());
                    CollectionView value = insert(actor, scope, meta, title, about, safeCover, operation);
                    String id = value.collection().resource().resourceId();
                    long rank = 0;
                    for (Relation relation : relations) {
                        store.addMember(scope, id, relation.articleId(), ++rank, actor.principal().subjectId(), commands.now());
                    }
                    if (!relations.isEmpty()) {
                        expect(store.advanceMembers(scope, id, 0));
                    }
                    commands.changed(actor, scope, "article:collection:copied", operation, id, 0);
                    return new Result<>(view(find(scope, value.collection().resource(), true)), 0);
                });
    }

    private CollectionView insert(TrustedActor actor, Scope scope, CommandMeta meta, String title, String description,
                                  String cover, String operation) {
        ResourceRef ref = new ResourceRef(scope.tenantId(), COLLECTION, commands.id());
        ResourceCollection collection = new ResourceCollection(scope, ref, ARTICLE, title, description, 0, 0);
        store.insertCollection(collection, cover, actor.principal().subjectId(), commands.now());
        registration.registerCreated(actor, descriptors.findCurrent(ref).orElseThrow(), new CommandMeta(operation, meta.traceId()));
        return new CollectionView(collection, cover);
    }

    public CommandReceipt<CollectionView> update(TrustedActor actor, Container target, CommandMeta meta, long expected,
                                                 String name, String description, String cover, String operationKind) {
        checkType(target.resource());
        PlatformChecks.version(expected, "expectedVersion");
        Action permission = switch (operationKind) {
            case "update" -> COLLECTION_EDIT;
            case "trash" -> COLLECTION_DELETE;
            case "restore" -> COLLECTION_RESTORE;
            default -> throw new IllegalArgumentException("invalid collection operation");
        };
        String title = operationKind.equals("update") ? PlatformChecks.name(name) : null;
        String about = operationKind.equals("update") ? PlatformChecks.description(description) : null;
        String safeCover = new Metadata("", cover).cover();
        String type = "article:collection:" + operationKind;
        return commands.execute(actor, target.scope(), meta, type, COLLECTION_VIEW_RESULT, CollectionView.class,
                Arrays.asList(target.resource().resourceId(), Long.toString(expected), title, about, safeCover),
                List.of(request(target.scope(), target.resource(), permission)), ignored -> {
                }, operation -> {
                    CollectionRow old = find(target.scope(), target.resource(), true);
                    expect(old.view().version() == expected);
                    String nextName = title == null ? old.view().name() : title;
                    String nextDescription = title == null ? old.view().description() : about;
                    String nextCover = title == null ? old.cover() : safeCover;
                    String state = operationKind.equals("trash") ? "TRASHED" : "ACTIVE";
                    if (old.state().equals(state) && old.view().name().equals(nextName)
                            && old.view().description().equals(nextDescription) && Objects.equals(old.cover(), nextCover)) {
                        return new Result<>(view(old), expected);
                    }
                    PlatformChecks.version(expected + 1, "version");
                    if (operationKind.equals("trash")) {
                        sharing.retireAutomaticRules(actor, target, operation);
                    }
                    expect(store.changeCollection(target.scope(), target.resource().resourceId(), expected,
                            nextName, nextDescription, nextCover, state, commands.now()));
                    commands.changed(actor, target.scope(), type, operation, target.resource().resourceId(), expected + 1);
                    return new Result<>(view(find(target.scope(), target.resource(), true)), expected + 1);
                });
    }

    @Override
    public CommandReceipt<ResourceCollection> changeMembers(TrustedActor actor, CollectionMemberChange command) {
        return changeMembers(actor, command, null);
    }

    public CommandReceipt<ResourceCollection> changeMembers(TrustedActor actor, CollectionMemberChange command,
                                                            String sharingConfirmation) {
        Scope scope = command.scope();
        ResourceRef collection = command.collection();
        List<AccessRequest> gates = new ArrayList<>();
        gates.add(request(scope, collection, COLLECTION_EDIT));
        List<String> fields = new ArrayList<>(List.of(collection.resourceId(),
                Long.toString(command.expectedMembershipVersion()), command.operation().name()));
        for (ResourceRef member : command.members()) {
            if (!ARTICLE.equals(member.type())) {
                throw new IllegalArgumentException("collection members must be articles");
            }
            gates.add(request(scope, member, ARTICLE_READ));
            fields.add(member.resourceId());
        }
        fields.add(sharingConfirmation);
        return commands.execute(actor, scope, command.meta(), "article:collection:members", COLLECTION_RESULT,
                ResourceCollection.class, fields, gates, ignored -> {
                }, operation -> {
                    ResourceCollection current = find(scope, collection, true).view();
                    command.validateAgainst(current);
                    List<Relation> existing = store.members(scope, collection.resourceId(),
                            command.members().stream().map(ResourceRef::resourceId).toList(), true, 99, 0);
                    List<ResourceRef> actual = command.membersToChange(existing.stream()
                            .map(row -> article(scope, row.articleId())).toList());
                    if (actual.isEmpty()) {
                        return new Result<>(current, current.membershipVersion());
                    }
                    if (command.operation() == com.arte.core.enums.collection.CollectionMemberOperation.ADD) {
                        sharing.verifyJoin(actor, scope, COLLECTION, collection.resourceId(), sharingConfirmation);
                    }
                    long next = current.membershipVersion() + 1;
                    PlatformChecks.version(next, "membershipVersion");
                    expect(store.advanceMembers(scope, collection.resourceId(), current.membershipVersion()));
                    writeMembers(actor, command, existing, actual, operation);
                    commands.changed(actor, scope, "article:collection:members", operation, collection.resourceId(), next);
                    return new Result<>(find(scope, collection, true).view(), next);
                });
    }

    private void writeMembers(TrustedActor actor, CollectionMemberChange command, List<Relation> existing,
                              List<ResourceRef> actual, String operation) {
        Scope scope = command.scope();
        String collection = command.collection().resourceId();
        switch (command.operation()) {
            case ADD -> {
                long rank = store.lastRank(scope, collection);
                for (ResourceRef ref : actual) {
                    rank = Math.incrementExact(rank);
                    Relation relation = store.addMember(scope, collection, ref.resourceId(), rank,
                            actor.principal().subjectId(), commands.now());
                    sharing.onJoin(actor, new Container(scope, command.collection()), relation);
                }
            }
            case REMOVE -> {
                for (ResourceRef ref : actual) {
                    store.removeMember(scope, collection, ref.resourceId());
                }
                sharing.relationRemoved(actor, new Container(scope, command.collection()), operation);
            }
            case REORDER -> {
                for (int index = 0; index < actual.size(); index++) {
                    store.rankMember(scope, collection, actual.get(index).resourceId(), existing.get(index).rank());
                }
            }
        }
    }

    private CollectionRow find(Scope scope, ResourceRef ref, boolean current) {
        return store.collection(scope.tenantId(), ref.resourceId(), current)
                .filter(row -> row.view().scope().equals(scope)).orElseThrow(() -> new ArticleFailure(NOT_FOUND));
    }

    private static void checkType(ResourceRef resource) {
        if (!COLLECTION.equals(resource.type())) {
            throw new IllegalArgumentException("collection resource required");
        }
    }

    private static ResourceRef article(Scope scope, String id) {
        return new ResourceRef(scope.tenantId(), ARTICLE, id);
    }

    private static CollectionView view(CollectionRow row) {
        return new CollectionView(row.view(), row.cover());
    }
}
