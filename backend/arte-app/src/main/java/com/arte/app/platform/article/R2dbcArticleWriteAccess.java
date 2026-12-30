package com.arte.app.platform.article;

import com.arte.app.platform.article.R2dbcArticleOrganizationStore.FolderArticleCandidate;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleSharingService;
import com.arte.article.application.ArticleSharingService.Selection;
import com.arte.article.application.access.ArticleResourceStates;
import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.ShareItem;
import com.arte.article.contract.ArticleOrganization.ShareMode;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.workspace.WorkspaceAccessSupport.TenantSnapshot;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.zip.InflaterInputStream;

import static com.arte.app.platform.persistence.PlatformJson.resourceGrantSourceKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.*;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 在文章写入事务内锁定工作区、文章身份、ACL 及生效的容器共享来源。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:45 ✾
 */
final class R2dbcArticleWriteAccess {
    private static final int MAX_GRANTS = 10000;

    private final DatabaseClient database;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final PlatformJson json;
    private final Clock clock;
    private final boolean organizationEnabled;
    private final Object displayFactsKey = new Object();

    private record DisplayResource(Scope scope, ResourceRef resource) {}
    private record DisplayFacts(Head head, ResourceAccess acl, Mono<List<ResourceGrant>> grants) {}

    /**
     * MySQL 按文章聚合的授权列。原始载荷单独保留以复用授权完整性检查。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/10 ✾
     */
    private record FolderGrantRow(String id, String digest, String payload, Long version) {}

    /**
     * 目录候选及其已核对结构的文章事实。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/10 ✾
     */
    private record FolderCandidateAccess(FolderArticleCandidate candidate, Head head) {}

    R2dbcArticleWriteAccess(DatabaseClient database, R2dbcWorkspaceAccessStore workspaces, PlatformJson json,
                           Clock clock, boolean organizationEnabled) {
        this.database = database;
        this.workspaces = workspaces;
        this.json = json;
        this.clock = clock;
        this.organizationEnabled = organizationEnabled;
    }

    Mono<WorkspaceSnapshot> requireReadAndEdit(Principal principal, Target target) {
        return requireActions(principal, target, List.of(ARTICLE_READ, ARTICLE_EDIT));
    }

    Mono<WorkspaceSnapshot> requireActions(Principal principal, Target target, List<Action> actions) {
        return workspaces.currentSnapshot(principal, target.scope())
                .flatMap(snapshot -> requireActions(principal, target, snapshot, actions, true).thenReturn(snapshot))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<Void> requireReadAndEdit(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return requireActions(principal, target, snapshot, List.of(ARTICLE_READ, ARTICLE_EDIT), true);
    }

    Mono<Void> requireActionsInSnapshot(Principal principal, Target target, WorkspaceSnapshot snapshot, List<Action> actions) {
        return requireActions(principal, target, snapshot, actions, false);
    }

    Mono<Void> requireActions(Principal principal, Target target, WorkspaceSnapshot snapshot, List<Action> actions, boolean lock) {
        var resource = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return head(target, resource, lock).flatMap(head ->
                access(head.descriptor(), lock).flatMap(acl -> grants(resource, lock).flatMap(records ->
                        Flux.fromIterable(actions).concatMap(action ->
                                requireAction(principal, target, snapshot, head, acl, records, action, lock), 1).then())))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<WorkspaceSnapshot> requireCreate(Principal principal, Scope scope, String folderId) {
        return requireCreate(principal, scope, folderId, ARTICLE_CREATE);
    }

    Mono<WorkspaceSnapshot> requireFolderCreate(Principal principal, Scope scope, String parentId) {
        if (!organizationEnabled) return Mono.error(rejected(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        return requireCreate(principal, scope, parentId, ARTICLE_FOLDER_CREATE);
    }

    Mono<WorkspaceSnapshot> requireCollectionCreate(Principal principal, Scope scope) {
        if (!organizationEnabled) return Mono.error(rejected(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        return requireCreate(principal, scope, null, COLLECTION_CREATE);
    }

    Mono<Void> requireCollectionCreate(WorkspaceSnapshot snapshot) {
        var decision = DefaultRolePermissions.workspace(COLLECTION_CREATE, snapshot);
        return decision == AccessReasonEnum.ALLOWED ? Mono.empty() : Mono.error(permissionFailure(decision));
    }

    Mono<WorkspaceSnapshot> requireCollectionRead(Principal principal, Scope scope, ResourceRef collection) {
        return requireCollectionAction(principal, scope, collection, COLLECTION_READ);
    }

    Mono<Void> requireCollectionRead(Principal principal, WorkspaceSnapshot snapshot, ResourceRef collection) {
        var scope = snapshot.workspace().scope();
        return require(principal, snapshot, new AccessRequest(scope, collection, COLLECTION_READ, "article-collection"))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<WorkspaceSnapshot> requireCollectionAction(Principal principal, Scope scope, ResourceRef collection, Action action) {
        return workspaces.currentSnapshot(principal, scope).flatMap(snapshot ->
                require(principal, snapshot, new AccessRequest(scope, collection, action, "article-collection")).thenReturn(snapshot))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<Long> advanceResourceAcl(Scope scope, ResourceRef resource) {
        return advanceResourceAcl(scope, resource, null);
    }

    Mono<Long> advanceResourceAcl(Scope scope, ResourceRef resource, ResourceVisibilityEnum visibility) {
        return currentAcl(scope, resource)
                .flatMap(current -> {
                    var mode = visibility == null ? current.visibility() : visibility;
                    var next = new ResourceAccess(resource, current.ownership(), mode, Math.incrementExact(current.aclVersion()));
                    return database.sql("""
                                    UPDATE arte_platform_resource_access SET payload = :payload, acl_version = :next
                                    WHERE resource_key = :key AND acl_version = :expected
                                    """).bind("payload", json.write(next)).bind("next", next.aclVersion())
                            .bind("key", resourceKey(resource)).bind("expected", current.aclVersion()).fetch().rowsUpdated()
                            .filter(updated -> updated == 1).switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                            .thenReturn(next.aclVersion());
                });
    }

    Mono<ResourceAccess> currentResourceAccess(Scope scope, ResourceRef ref) {
        String table = switch (ref.type().value()) {
            case "article" -> "arte_article_document";
            case "article-folder" -> "arte_article_folder";
            case "article-attachment" -> "arte_article_attachment";
            case "collection" -> "arte_article_collection";
            default -> throw rejected(PlatformErrorCodeEnum.INVALID_ARGUMENT);
        };
        return scope(new Target(scope, ref.resourceId()), "SELECT id FROM " + table
                        + " WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE")
                .mapValue(String.class).one().switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.NOT_FOUND)))
                .then(currentAcl(scope, ref));
    }

    private Mono<ResourceAccess> currentAcl(Scope scope, ResourceRef resource) {
        var owner = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        return database.sql("""
                        SELECT resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version
                        FROM arte_platform_resource_access WHERE resource_key = :key FOR UPDATE
                        """).bind("key", resourceKey(resource)).map((row, metadata) -> readAccess(row, resource, owner)).one()
                .switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    Mono<WorkspaceSnapshot> folderOptionsWorkspace(Principal principal, Scope scope, boolean creating) {
        return requireWorkspaceAction(principal, scope, creating ? ARTICLE_CREATE : WORKSPACE_READ);
    }

    Mono<WorkspaceSnapshot> requireWorkspaceAction(Principal principal, Scope scope, Action action) {
        return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> requireWorkspaceAction(snapshot, action));
    }

    private Mono<WorkspaceSnapshot> requireWorkspaceAction(WorkspaceSnapshot snapshot, Action action) {
        AccessReasonEnum decision = DefaultRolePermissions.workspace(action, snapshot);
        return decision == AccessReasonEnum.ALLOWED ? Mono.just(snapshot) : Mono.error(permissionFailure(decision));
    }

    Mono<WorkspaceSnapshot> requireFolderListSnapshot(Principal principal, Scope scope, String parentId) {
        if (parentId != null && !organizationEnabled) {
            return Mono.error(rejected(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        }
        return workspaces.displaySnapshot(principal, scope)
                .switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.NOT_FOUND)))
                .onErrorMap(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.SPACE_CLOSING
                        ? rejected(PlatformErrorCodeEnum.SPACE_READ_ONLY) : failure)
                .flatMap(snapshot -> parentId == null ? requireWorkspaceAction(snapshot, WORKSPACE_READ)
                        : requireFolderReadInSnapshot(principal, new Target(scope, parentId), snapshot).thenReturn(snapshot))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<Set<String>> allowedFolderOptions(WorkspaceSnapshot snapshot, List<String> folderIds) {
        return allowedContainers(snapshot, ARTICLE_FOLDER, folderIds, Set.of(ARTICLE_FOLDER_READ, ARTICLE_FOLDER_EDIT));
    }

    Mono<List<FolderArticleCandidate>> readableFolderArticlesInSnapshot(
            Principal principal, WorkspaceSnapshot snapshot, Scope scope, List<FolderArticleCandidate> candidates) {
        if (candidates.isEmpty() || ResourceAclSupport.policy(ARTICLE_READ, snapshot, false) != AccessReasonEnum.ALLOWED) {
            return Mono.just(List.of());
        }
        return Mono.fromSupplier(() -> folderCandidateAccess(scope, candidates)).flatMap(articles ->
                folderArticleAccess(articles).flatMap(roots ->
                        folderArticleGrants(roots).flatMap(grants -> Flux.fromIterable(articles.entrySet())
                                .concatMap(entry -> {
                                    String key = entry.getKey();
                                    ResourceAccess acl = roots.get(key);
                                    List<ResourceGrant> records = grants.getOrDefault(key, List.of());
                                    if (acl == null || records.isEmpty()) {
                                        return Mono.empty();
                                    }
                                    FolderArticleCandidate candidate = entry.getValue().candidate();
                                    return requireAction(principal, new Target(scope, candidate.articleId()), snapshot, entry.getValue().head(),
                                            acl, records, ARTICLE_READ, false).thenReturn(candidate).onErrorResume(ignored -> Mono.empty());
                                }, 1).collectList())))
                // 批量 SQL 失败时沿用逐篇验权，避免一次失败遮蔽其他可读文章。
                .onErrorResume(ignored -> Flux.fromIterable(candidates)
                        .concatMap(candidate -> requireReadInSnapshot(principal, new Target(scope, candidate.articleId()), snapshot)
                                .thenReturn(candidate).onErrorResume(PlatformException.class, failure -> Mono.empty()), 1)
                        .collectList());
    }

    private static Map<String, FolderCandidateAccess> folderCandidateAccess(Scope scope, List<FolderArticleCandidate> candidates) {
        ResourceOwnership owner = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        Map<String, FolderCandidateAccess> articles = new LinkedHashMap<>();
        for (FolderArticleCandidate candidate : candidates) {
            ResourceRef ref = new ResourceRef(scope.tenantId(), ARTICLE, candidate.articleId());
            Head head = new Head(new ResourceDescriptor(ref, owner, candidate.state(), candidate.version(), candidate.creator()),
                    candidate.restriction());
            articles.put(resourceKey(ref), new FolderCandidateAccess(candidate, head));
        }
        return articles;
    }

    private Mono<Map<String, ResourceAccess>> folderArticleAccess(Map<String, FolderCandidateAccess> articles) {
        return database.sql("""
                        SELECT resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version
                        FROM arte_platform_resource_access WHERE resource_key IN (:keys)
                        """).bind("keys", List.copyOf(articles.keySet()))
                .map((row, metadata) -> {
                    ResourceDescriptor descriptor = articles.get(row.get("resource_key", String.class)).head().descriptor();
                    try {
                        return Optional.of(readAccess(row, descriptor.resource(), descriptor.ownership()));
                    } catch (RuntimeException rejected) {
                        return Optional.<ResourceAccess>empty();
                    }
                }).all().filter(Optional::isPresent).map(Optional::orElseThrow)
                .collectMap(acl -> resourceKey(acl.resource()));
    }

    private Mono<Map<String, List<ResourceGrant>>> folderArticleGrants(Map<String, ResourceAccess> roots) {
        if (roots.isEmpty()) {
            return Mono.just(Map.of());
        }
        // 每篇返回一个结果行，内层保留原授权上限并多读一条以识别超限。
        return database.sql("""
                        SELECT acl.resource_key, packed.grant_count, packed.records
                        FROM arte_platform_resource_access acl
                        JOIN LATERAL (
                            SELECT COUNT(*) AS grant_count,
                                   COMPRESS(JSON_ARRAYAGG(JSON_OBJECT('id', g.id, 'digest', g.source_identity_digest,
                                       'payload', g.payload, 'version', g.version))) AS records
                            FROM (
                                SELECT id, source_identity_digest, payload, version
                                FROM arte_platform_resource_grant
                                WHERE resource_key = acl.resource_key ORDER BY id LIMIT :limit
                            ) g
                        ) packed ON TRUE
                        WHERE acl.resource_key IN (:keys)
                        """).bind("keys", List.copyOf(roots.keySet())).bind("limit", MAX_GRANTS + 1)
                .map((row, metadata) -> {
                    String key = row.get("resource_key", String.class);
                    long count = row.get("grant_count", Long.class);
                    List<ResourceGrant> records = count == 0 || count > MAX_GRANTS ? List.of()
                            : readFolderGrants(row.get("records", byte[].class), roots.get(key).resource(), count);
                    return Map.entry(key, records);
                }).all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private List<ResourceGrant> readFolderGrants(byte[] records, ResourceRef ref, long expectedCount) {
        // MySQL COMPRESS 在 zlib 数据前写入 4 字节的原文长度。
        if (records == null || records.length <= Integer.BYTES) {
            throw rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        }
        String payload;
        try (InflaterInputStream input = new InflaterInputStream(
                new ByteArrayInputStream(records, Integer.BYTES, records.length - Integer.BYTES))) {
            payload = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException invalidCompression) {
            throw unavailable(invalidCompression);
        }
        FolderGrantRow[] rows = json.read(payload, FolderGrantRow[].class);
        if (rows.length != expectedCount) {
            throw rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        }
        try {
            // JSON 聚合无顺序保证。UTF-8 字节序对应授权 ID 列的 utf8mb4_bin 排序。
            Arrays.sort(rows, Comparator.comparing(row -> row.id().getBytes(StandardCharsets.UTF_8), Arrays::compareUnsigned));
            List<ResourceGrant> grants = new ArrayList<>(rows.length);
            for (FolderGrantRow row : rows) {
                grants.add(verifiedGrant(ref, row.id(), row.digest(), row.payload(), row.version()));
            }
            return grants;
        } catch (RuntimeException rejected) {
            // 任一授权记录损坏时，该文章不参与可见结果。
            return List.of();
        }
    }

    Mono<Set<String>> allowedContainers(WorkspaceSnapshot snapshot, ResourceType type, List<String> ids, Set<Action> actions) {
        return allowedContainers(snapshot, type, ids, actions, true);
    }

    Mono<Set<String>> allowedContainers(WorkspaceSnapshot snapshot, ResourceType type, List<String> ids, Set<Action> actions, boolean lock) {
        if (ids.isEmpty() || actions.stream().anyMatch(action -> ResourceAclSupport.policy(action, snapshot, false) != AccessReasonEnum.ALLOWED)) {
            return Mono.just(Set.of());
        }
        var scope = snapshot.workspace().scope();
        var owner = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        Map<String, ResourceRef> refs = ids.stream().map(id -> new ResourceRef(scope.tenantId(), type, id))
                .collect(Collectors.toMap(PlatformJson::resourceKey, ref -> ref));
        return database.sql("""
                        SELECT resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version
                        FROM arte_platform_resource_access WHERE resource_key IN (:keys)
                        """ + (lock ? " FOR SHARE" : "")).bind("keys", List.copyOf(refs.keySet())).map((row, metadata) -> {
                    try {
                        return Optional.of(readAccess(row, refs.get(row.get("resource_key", String.class)), owner));
                    } catch (RuntimeException rejected) {
                        return Optional.<ResourceAccess>empty();
                    }
                }).all().filter(Optional::isPresent).map(Optional::orElseThrow)
                .collectMap(acl -> resourceKey(acl.resource())).flatMap(roots -> containerGrants(snapshot, roots, actions));
    }

    private Mono<Set<String>> containerGrants(WorkspaceSnapshot snapshot, Map<String, ResourceAccess> roots, Set<Action> actions) {
        if (roots.isEmpty()) return Mono.just(Set.of());
        Instant now = clock.instant();
        return database.sql("""
                        SELECT id, resource_key, source_identity_digest, payload, version FROM (
                            SELECT id, resource_key, source_identity_digest, payload, version,
                                   ROW_NUMBER() OVER (PARTITION BY resource_key ORDER BY id) AS position_in_resource
                            FROM arte_platform_resource_grant WHERE resource_key IN (:keys)
                        ) container_grant WHERE position_in_resource <= :limit
                        """).bind("keys", List.copyOf(roots.keySet())).bind("limit", MAX_GRANTS + 1)
                .map((row, metadata) -> {
                    String key = row.get("resource_key", String.class);
                    var acl = roots.get(key);
                    try {
                        var grant = readGrant(row, acl.resource());
                        boolean matches = grant.source() != GrantSourceEnum.COLLECTION && ResourceAclSupport.matches(grant, acl, snapshot, now);
                        return new ContainerGrant(acl.resource().resourceId(), matches ? grant.action() : null, true);
                    } catch (RuntimeException rejected) {
                        return new ContainerGrant(acl.resource().resourceId(), null, false);
                    }
                }).all().collect(() -> new ContainerGrantAccumulator(actions), ContainerGrantAccumulator::accept).map(ContainerGrantAccumulator::allowed);
    }

    private Mono<WorkspaceSnapshot> requireCreate(Principal principal, Scope scope, String folderId, Action action) {
        return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> {
            var allowed = DefaultRolePermissions.workspace(action, snapshot);
            if (allowed != AccessReasonEnum.ALLOWED) return Mono.error(permissionFailure(allowed));
            if (folderId == null) return Mono.just(snapshot);
            return requireFolder(principal, new Target(scope, folderId), snapshot, List.of(ARTICLE_FOLDER_READ, ARTICLE_FOLDER_EDIT))
                    .thenReturn(snapshot);
        }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<WorkspaceSnapshot> requireFolderRead(Principal principal, Target folder) {
        return requireFolderAction(principal, folder, ARTICLE_FOLDER_READ);
    }

    Mono<WorkspaceSnapshot> requireFolderAction(Principal principal, Target folder, Action action) {
        if (!organizationEnabled) return Mono.error(rejected(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        return workspaces.currentSnapshot(principal, folder.scope()).flatMap(snapshot -> requireFolder(principal, folder, snapshot, List.of(action))
                .thenReturn(snapshot)).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<Void> requireFolderRead(Principal principal, Target folder, WorkspaceSnapshot snapshot) {
        return requireFolder(principal, folder, snapshot, List.of(ARTICLE_FOLDER_READ))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<Void> requireFolderReadInSnapshot(Principal principal, Target folder, WorkspaceSnapshot snapshot) {
        return requireFolder(principal, folder, snapshot, List.of(ARTICLE_FOLDER_READ), false)
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    Mono<Void> requireEditableFolder(Principal principal, Target folder, WorkspaceSnapshot snapshot) {
        return requireFolder(principal, folder, snapshot, List.of(ARTICLE_FOLDER_READ, ARTICLE_FOLDER_EDIT))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    private Mono<Void> requireFolder(Principal principal, Target folder, WorkspaceSnapshot snapshot, List<Action> actions) {
        return requireFolder(principal, folder, snapshot, actions, true);
    }

    private Mono<Void> requireFolder(Principal principal, Target folder, WorkspaceSnapshot snapshot, List<Action> actions, boolean lock) {
        return requireFolder(principal, folder, snapshot, actions, lock, false);
    }

    private Mono<Void> requireFolder(Principal principal, Target folder, WorkspaceSnapshot snapshot, List<Action> actions,
                                     boolean lock, boolean reducing) {
        var ref = new ResourceRef(folder.scope().tenantId(), ARTICLE_FOLDER, folder.articleId());
        return resourceHead(folder, ref, lock)
                .flatMap(head -> access(head.descriptor(), lock).flatMap(acl -> grants(ref, lock).flatMap(records -> Flux.fromIterable(actions)
                        .concatMap(action -> requireAction(principal, folder, snapshot, head, acl, records, action, lock, reducing)).then())));
    }

    Mono<Void> requireRead(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return requireRead(principal, target, snapshot, true);
    }

    Mono<Void> requireReadInSnapshot(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return requireRead(principal, target, snapshot, false);
    }

    Mono<Map<Scope, Mono<WorkspaceSnapshot>>> displayWorkspaces(Principal principal, Set<Scope> scopes) {
        return workspaces.displayWorkspaces(principal, scopes, false);
    }

    private Mono<Void> requireRead(Principal principal, Target target, WorkspaceSnapshot snapshot, boolean lock) {
        return requireActions(principal, target, snapshot, List.of(ARTICLE_READ), lock);
    }

    Mono<Void> requireRead(Principal principal, Target target) {
        return readSnapshot(principal, target).then();
    }

    Mono<WorkspaceSnapshot> readSnapshot(Principal principal, Target target) {
        return workspaces.currentSnapshot(principal, target.scope()).flatMap(snapshot -> requireRead(principal, target, snapshot).thenReturn(snapshot));
    }

    Mono<Boolean> recipientMayRead(Principal principal, Target target) {
        return workspaces.displaySnapshot(principal, target.scope()).flatMap(snapshot -> requireRead(principal, target, snapshot).thenReturn(true))
                .onErrorReturn(PlatformException.class, false).defaultIfEmpty(false);
    }

    Mono<Set<Action>> readableActions(Principal principal, Target target, List<Action> actions) {
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return workspaces.currentSnapshot(principal, target.scope()).flatMap(snapshot -> head(target, ref)
                .flatMap(head -> access(head.descriptor()).flatMap(acl -> grants(ref).flatMap(grants ->
                        requireAction(principal, target, snapshot, head, acl, grants, ARTICLE_READ)
                                .thenMany(Flux.fromIterable(actions).concatMap(action ->
                                        requireAction(principal, target, snapshot, head, acl, grants, action).thenReturn(action)
                                                .onErrorResume(PlatformException.class, ignored -> Mono.empty())))
                                .collect(Collectors.toUnmodifiableSet())))));
    }

    Mono<Void> requireInSnapshot(Principal principal, WorkspaceSnapshot snapshot, AccessRequest request) {
        return require(principal, snapshot, request, false);
    }

    Mono<Void> require(Principal principal, WorkspaceSnapshot snapshot, AccessRequest request) {
        return require(principal, snapshot, request, true);
    }

    Mono<WorkspaceSnapshot> requireShareReduction(Principal principal, Scope scope, ResourceRef resource) {
        if (!ARTICLE_FOLDER.equals(resource.type()) && !COLLECTION.equals(resource.type())) {
            return Mono.error(rejected(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return requireResourceShareAccess(principal, scope, resource);
    }

    Mono<WorkspaceSnapshot> requireResourceShareAccess(Principal principal, Scope scope, ResourceRef resource) {
        Action share = shareAction(resource.type());
        return workspaces.currentSnapshot(principal, scope).flatMap(snapshot ->
                requireReduction(principal, snapshot, resource, RESOURCE_ACCESS_MANAGE)
                        .onErrorResume(PlatformException.class, ignored -> requireReduction(principal, snapshot, resource, share)
                                .onErrorMap(PlatformException.class, denied -> rejected(PlatformErrorCodeEnum.ACCESS_DENIED)))
                        .thenReturn(snapshot));
    }

    Mono<WorkspaceSnapshot> requireGrantView(Principal principal, Scope scope, ResourceRef resource, boolean issued) {
        Action action = issued ? shareAction(resource.type()) : RESOURCE_ACCESS_MANAGE;
        return workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> {
            if (ARTICLE_ATTACHMENT.equals(resource.type())) {
                return requireResourceAction(principal, snapshot, resource, action).thenReturn(snapshot);
            }
            return requireReduction(principal, snapshot, resource, action)
                    .onErrorMap(PlatformException.class, ignored -> rejected(PlatformErrorCodeEnum.ACCESS_DENIED)).thenReturn(snapshot);
        });
    }

    Mono<Void> lockDeliveryCopyScopes(Principal principal, Scope source, Scope destination) {
        return workspaces.lockGovernanceScopes(principal, List.of(source, destination));
    }

    Mono<WorkspaceSnapshot> currentWorkspace(Principal principal, Scope scope) {
        return workspaces.currentSnapshot(principal, scope);
    }

    Mono<TenantSnapshot> requireTenantAction(Principal principal, String tenantId, Action action) {
        return workspaces.currentTenantSnapshot(principal, tenantId).flatMap(snapshot -> {
            var decision = DefaultRolePermissions.tenant(action, snapshot);
            return decision == AccessReasonEnum.ALLOWED ? Mono.just(snapshot) : Mono.error(permissionFailure(decision));
        });
    }

    static Action shareAction(ResourceType type) {
        if (ARTICLE.equals(type)) return ARTICLE_SHARE;
        if (ARTICLE_FOLDER.equals(type)) return ARTICLE_FOLDER_SHARE;
        if (COLLECTION.equals(type)) return COLLECTION_SHARE;
        throw rejected(PlatformErrorCodeEnum.INVALID_ARGUMENT);
    }

    Mono<Void> requireResourceAction(Principal principal, WorkspaceSnapshot snapshot, ResourceRef resource, Action action) {
        var scope = snapshot.workspace().scope();
        if (ARTICLE_FOLDER.equals(resource.type())) return requireFolder(principal, new Target(scope, resource.resourceId()), snapshot, List.of(action));
        return require(principal, snapshot, new AccessRequest(scope, resource, action, "resource-acl"));
    }

    Mono<Void> requireReduction(Principal principal, WorkspaceSnapshot snapshot, ResourceRef resource, Action action) {
        var scope = snapshot.workspace().scope();
        if (ARTICLE_FOLDER.equals(resource.type())) return requireFolder(principal, new Target(scope, resource.resourceId()),
                snapshot, List.of(action), true, true);
        return require(principal, snapshot, new AccessRequest(scope, resource, action, "article-collection"), true, true);
    }

    Mono<Void> requireContainerEditInSnapshot(Principal principal, WorkspaceSnapshot snapshot, ResourceRef resource) {
        var scope = snapshot.workspace().scope();
        if (ARTICLE_FOLDER.equals(resource.type())) {
            return requireFolder(principal, new Target(scope, resource.resourceId()), snapshot, List.of(ARTICLE_FOLDER_EDIT), false);
        }
        if (!COLLECTION.equals(resource.type())) return Mono.error(rejected(PlatformErrorCodeEnum.NOT_FOUND));
        return require(principal, snapshot, new AccessRequest(scope, resource, COLLECTION_EDIT, "article-collection"), false);
    }

    Mono<Void> requireDeliveryContainer(Principal principal, WorkspaceSnapshot snapshot, ResourceRef resource, boolean lock) {
        var scope = snapshot.workspace().scope();
        if (ARTICLE_FOLDER.equals(resource.type())) {
            return requireFolder(principal, new Target(scope, resource.resourceId()), snapshot,
                    List.of(ARTICLE_FOLDER_READ, ARTICLE_FOLDER_SHARE), lock);
        }
        if (!COLLECTION.equals(resource.type())) return Mono.error(rejected(PlatformErrorCodeEnum.NOT_FOUND));
        return require(principal, snapshot, new AccessRequest(scope, resource, COLLECTION_READ, "article-organization"), lock)
                .then(require(principal, snapshot, new AccessRequest(scope, resource, COLLECTION_SHARE, "article-organization"), lock));
    }

    Mono<Void> requireContainerShareInSnapshot(Principal principal, WorkspaceSnapshot snapshot, ResourceRef resource) {
        var scope = snapshot.workspace().scope();
        if (ARTICLE_FOLDER.equals(resource.type())) {
            return requireFolder(principal, new Target(scope, resource.resourceId()), snapshot, List.of(ARTICLE_FOLDER_SHARE), false);
        }
        return require(principal, snapshot, new AccessRequest(scope, resource, COLLECTION_SHARE, "article-sharing"), false);
    }

    Mono<ShareItem> previewShareItem(Principal principal, WorkspaceSnapshot snapshot, Target target, long generation) {
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return head(target, ref, false).flatMap(head -> access(head.descriptor(), false).flatMap(acl -> grants(ref, false)
                .flatMap(records -> requireAction(principal, target, snapshot, head, acl, records, ARTICLE_READ, false)
                        .thenMany(Flux.just(ARTICLE_SHARE, RESOURCE_ACCESS_MANAGE).concatMap(action ->
                                requireAction(principal, target, snapshot, head, acl, records, action, false).thenReturn(true)
                                        .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                                                ? Mono.just(false) : Mono.error(failure)), 1))
                        .any(Boolean::booleanValue)
                        .flatMap(shareable -> scope(target, """
                                        SELECT title FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                                        """).mapValue(String.class).one().map(title -> new ShareItem(ref.resourceId(), generation,
                                        head.descriptor().version(), acl.aclVersion(), shareable,
                                        shareable ? null : "NO_SHARE_PERMISSION", title, null))))));
    }

    Mono<Void> requireShareSelection(Principal principal, WorkspaceSnapshot snapshot, Target target, long articleVersion, long aclVersion) {
        return currentShareSelection(principal, snapshot, target, 0)
                .filter(selection -> selection.articleVersion() == articleVersion && selection.aclVersion() == aclVersion)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ArticleErrorCode.VERSION_CONFLICT))).then();
    }

    Mono<Selection> currentShareSelection(Principal principal, WorkspaceSnapshot snapshot, Target target, long generation) {
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return head(target, ref).flatMap(head -> access(head.descriptor()).flatMap(acl -> grants(ref).flatMap(records ->
                requireAction(principal, target, snapshot, head, acl, records, ARTICLE_READ)
                        .thenReturn(new Selection(target.articleId(), generation, head.descriptor().version(), acl.aclVersion())))));
    }

    Mono<Boolean> shareRestrictionBlocks(Target target, String subject) {
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return head(target, ref).flatMap(head -> {
            if ("UNRESTRICTED".equals(head.restriction())) return Mono.just(false);
            return subject == null ? Mono.just(true)
                    : restrictionAllows(subject, target, head.restriction(), true).map(allowed -> !allowed);
        });
    }

    private Mono<Void> require(Principal principal, WorkspaceSnapshot snapshot, AccessRequest request, boolean lock) {
        return require(principal, snapshot, request, lock, false);
    }

    private Mono<Void> require(Principal principal, WorkspaceSnapshot snapshot, AccessRequest request, boolean lock, boolean reducing) {
        var scope = request.scope().requireWorkspace();
        var ref = request.resource();
        var target = new Target(scope, ref.resourceId());
        if (!scope.equals(snapshot.workspace().scope())) return Mono.error(rejected(PlatformErrorCodeEnum.ACCESS_DENIED));
        return resourceHead(target, ref, lock).flatMap(head -> access(head.descriptor(), lock).flatMap(acl -> grants(ref, lock)
                .flatMap(records -> requireAction(principal, target, snapshot, head, acl, records, request.action(), lock, reducing))));
    }

    Mono<AccessDecision> checkInSnapshot(AccessRequest request, WorkspaceSnapshot snapshot) {
        var ref = request.resource();
        var target = new Target(request.scope().requireWorkspace(), ref.resourceId());
        return Mono.deferContextual(context -> {
            Mono<DisplayFacts> loaded = resourceHead(target, ref, false).flatMap(head -> access(head.descriptor(), false)
                    .map(acl -> new DisplayFacts(head, acl, grants(ref, false).cache())));
            var shared = context.<Map<DisplayResource, Mono<DisplayFacts>>>getOrDefault(displayFactsKey, null);
            if (shared == null) return loaded;
            return shared.computeIfAbsent(new DisplayResource(target.scope(), ref), ignored -> loaded.cache());
        }).flatMap(facts -> {
            var policy = ResourceAclSupport.policy(request.action(), snapshot, false);
            var reason = policy != AccessReasonEnum.ALLOWED ? Mono.just(policy) : facts.grants().flatMap(records ->
                    grantDecision(snapshot.member().subjectId(), target, snapshot, facts.head(), facts.acl(), records, request.action(), false));
            return reason.map(value -> R2dbcResourceAcl.decision(snapshot, facts.head().descriptor(), facts.acl(), value, clock.instant()));
        });
    }

    <T> Mono<T> shareDisplayFacts(Mono<T> batch) {
        return batch.contextWrite(context -> context.put(displayFactsKey, new ConcurrentHashMap<DisplayResource, Mono<DisplayFacts>>()));
    }

    private Mono<Head> resourceHead(Target target, ResourceRef ref, boolean lock) {
        if (ARTICLE.equals(ref.type())) return head(target, ref, lock);
        String table;
        String creator;
        if (ARTICLE_FOLDER.equals(ref.type())) {
            table = "arte_article_folder";
            creator = "created_by";
        } else if (ARTICLE_ATTACHMENT.equals(ref.type())) {
            table = "arte_article_attachment";
            creator = "owner_id";
        } else if (COLLECTION.equals(ref.type()) && organizationEnabled) {
            table = "arte_article_collection";
            creator = "created_by";
        } else {
            return Mono.error(rejected(PlatformErrorCodeEnum.NOT_FOUND));
        }
        var scope = target.scope();
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        return scope(target, "SELECT state, version, " + creator + " AS creator FROM " + table
                        + " WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article" + locking(lock))
                .map((row, metadata) -> new Head(new ResourceDescriptor(ref, ownership, row.get("state", String.class),
                        row.get("version", Long.class), row.get("creator", String.class)), "UNRESTRICTED")).one()
                .switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    Mono<Void> requireAttachment(Principal principal, Target target, WorkspaceSnapshot snapshot, ResourceDescriptor attachment) {
        return access(attachment).flatMap(acl -> grants(attachment.resource()).flatMap(records ->
                requireAction(principal, target, snapshot, new Head(attachment, "UNRESTRICTED"), acl, records, ARTICLE_ATTACHMENT_ATTACH)))
                .onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    /** 批量锁定附件 ACL 和授权，保留逐资源的完整性、策略及授权来源检查。 */
    Mono<Void> requireAttachments(Principal principal, Target target, WorkspaceSnapshot snapshot, List<ResourceDescriptor> attachments) {
        var resources = attachments.stream().collect(Collectors.toMap(item -> resourceKey(item.resource()), item -> item));
        var keys = resources.keySet().stream().sorted().toList();
        return database.sql("""
                SELECT resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version
                FROM arte_platform_resource_access WHERE resource_key IN (:keys) ORDER BY resource_key FOR UPDATE
                """).bind("keys", keys).map((row, metadata) -> {
                    var descriptor = resources.get(row.get("resource_key", String.class));
                    return readAccess(row, descriptor.resource(), descriptor.ownership());
                }).all().collectMap(ResourceAccess::resource).flatMap(acls -> {
                    if (acls.size() != keys.size()) return Mono.error(rejected(PlatformErrorCodeEnum.NOT_FOUND));
                    return database.sql("""
                            SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                            WHERE resource_key IN (:keys) ORDER BY resource_key, id LIMIT :limit FOR UPDATE
                            """).bind("keys", keys).bind("limit", MAX_GRANTS + 1)
                            .map((row, metadata) -> readGrant(row, resources.get(row.get("resource_key", String.class)).resource()))
                            .all().collectList().flatMap(rows -> {
                                // 总量超出单资源上限时回退逐个加载，不能截断授权或把批次总量当成单资源总量。
                                if (rows.size() > MAX_GRANTS) return Flux.fromIterable(attachments)
                                        .concatMap(item -> requireAttachment(principal, target, snapshot, item)).then();
                                var grants = rows.stream().collect(Collectors.groupingBy(ResourceGrant::resource));
                                return Flux.fromIterable(attachments).concatMap(item -> requireAction(principal, target, snapshot,
                                        new Head(item, "UNRESTRICTED"), acls.get(item.resource()),
                                        grants.getOrDefault(item.resource(), List.of()), ARTICLE_ATTACHMENT_ATTACH)).then();
                            });
                }).onErrorMap(failure -> !(failure instanceof PlatformException), R2dbcArticleWriteAccess::unavailable);
    }

    private Mono<Head> head(Target target, ResourceRef resource) {
        return head(target, resource, true);
    }

    private Mono<Head> head(Target target, ResourceRef resource, boolean lock) {
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, target.scope().tenantId(), target.scope().workspaceId());
        return scope(target, """
                SELECT state, version, created_by, access_restriction_mode FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """ + locking(lock)).map((row, metadata) -> readHead(row, resource, ownership))
                .one().switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private static Head readHead(Row row, ResourceRef resource, ResourceOwnership ownership) {
        return new Head(new ResourceDescriptor(resource, ownership, row.get("state", String.class),
                row.get("version", Long.class), row.get("created_by", String.class)), row.get("access_restriction_mode", String.class));
    }

    private Mono<ResourceAccess> access(ResourceDescriptor descriptor) {
        return access(descriptor, true);
    }

    private Mono<ResourceAccess> access(ResourceDescriptor descriptor, boolean lock) {
        var ref = descriptor.resource();
        return database.sql("""
                SELECT resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version
                FROM arte_platform_resource_access WHERE resource_key = :key
                """ + locking(lock)).bind("key", resourceKey(ref)).map((row, metadata) -> readAccess(row, ref, descriptor.ownership()))
                .one().switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private ResourceAccess readAccess(Row row, ResourceRef ref, ResourceOwnership ownership) {
        var acl = json.read(row.get("payload", String.class), ResourceAccess.class);
        if (!acl.resource().equals(ref) || !acl.ownership().equals(ownership)
                || !resourceKey(ref).equals(row.get("resource_key", String.class))
                || !ref.tenantId().equals(row.get("tenant_id", String.class))
                || !ref.type().value().equals(row.get("resource_type", String.class))
                || !ref.resourceId().equals(row.get("resource_id", String.class))
                || !Objects.equals(acl.ownership().workspaceId(), row.get("workspace_id", String.class))
                || acl.aclVersion() != row.get("acl_version", Long.class)) {
            throw rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        }
        return acl;
    }

    Mono<List<ResourceGrant>> grants(ResourceRef ref) {
        return grants(ref, true);
    }

    Mono<PageResult<ResourceGrant>> grantPage(ResourceRef resource, PageQuery page) {
        String key = resourceKey(resource);
        long offset = Math.multiplyExact(page.current() - 1, page.size());
        return database.sql("""
                        SELECT id FROM arte_platform_resource_grant WHERE resource_key = :key ORDER BY id LIMIT :limit FOR UPDATE
                        """).bind("key", key).bind("limit", MAX_GRANTS + 1).mapValue(String.class).all().count().flatMap(count -> {
                    if (count > MAX_GRANTS) return Mono.error(rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    return database.sql("""
                                    SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                                    WHERE resource_key = :key ORDER BY id LIMIT :limit OFFSET :offset FOR UPDATE
                                    """).bind("key", key).bind("limit", page.size()).bind("offset", offset)
                            .map((row, metadata) -> readGrant(row, resource)).all().collectList()
                            .map(rows -> new PageResult<>(page.current(), page.size(), count, rows));
                });
    }

    Mono<ResourceGrant> currentGrant(ResourceRef ref, String id) {
        return database.sql("""
                        SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                        WHERE resource_key = :key AND id = :id FOR UPDATE
                        """).bind("key", resourceKey(ref)).bind("id", id).map((row, metadata) -> readGrant(row, ref)).one()
                .switchIfEmpty(Mono.error(() -> rejected(PlatformErrorCodeEnum.NOT_FOUND)));
    }

    private Mono<List<ResourceGrant>> grants(ResourceRef ref, boolean lock) {
        String key = resourceKey(ref);
        return database.sql("""
                SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                WHERE resource_key = :key ORDER BY id LIMIT :limit
                """ + locking(lock)).bind("key", key).bind("limit", MAX_GRANTS + 1).map((row, metadata) -> readGrant(row, ref))
                .all().collectList().flatMap(records -> records.size() <= MAX_GRANTS ? Mono.just(records)
                : Mono.error(rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
    }

    private ResourceGrant readGrant(Row row, ResourceRef ref) {
        if (!resourceKey(ref).equals(row.get("resource_key", String.class))) {
            throw rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        }
        return verifiedGrant(ref, row.get("id", String.class), row.get("source_identity_digest", String.class),
                row.get("payload", String.class), row.get("version", Long.class));
    }

    private ResourceGrant verifiedGrant(ResourceRef ref, String id, String digest, String payload, Long version) {
        ResourceGrant grant = json.read(payload, ResourceGrant.class);
        if (!ref.equals(grant.resource()) || !grant.id().equals(id)
                || !resourceGrantSourceKey(grant).equals(digest) || grant.version() != version) {
            throw rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        }
        return grant;
    }

    /**
     * 目录和集合候选的一条授权及其数据完整性。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:00 ✾
     */
    private record ContainerGrant(String resourceId, Action action, boolean valid) { }

    /**
     * 按目录或集合统计授权数量与命中的所需动作。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:00 ✾
     */
    private static final class ContainerGrantAccumulator {
        private final Set<Action> required;
        private final Map<String, Integer> counts = new HashMap<>();
        private final Map<String, Set<Action>> matched = new HashMap<>();
        private final Set<String> invalid = new HashSet<>();

        private ContainerGrantAccumulator(Set<Action> required) {
            this.required = required;
        }

        void accept(ContainerGrant grant) {
            String id = grant.resourceId();
            if (!grant.valid() || counts.merge(id, 1, Integer::sum) > MAX_GRANTS) invalid.add(id);
            if (grant.action() != null && required.contains(grant.action())) {
                matched.computeIfAbsent(id, ignored -> new HashSet<>()).add(grant.action());
            }
        }

        Set<String> allowed() {
            return matched.entrySet().stream().filter(entry -> !invalid.contains(entry.getKey()) && entry.getValue().containsAll(required))
                    .map(Map.Entry::getKey).collect(Collectors.toUnmodifiableSet());
        }
    }

    private Mono<Void> requireAction(Principal principal, Target target, WorkspaceSnapshot snapshot, Head head,
                                     ResourceAccess acl, List<ResourceGrant> grants, Action action) {
        return requireAction(principal, target, snapshot, head, acl, grants, action, true);
    }

    private Mono<Void> requireAction(Principal principal, Target target, WorkspaceSnapshot snapshot, Head head,
                                     ResourceAccess acl, List<ResourceGrant> grants, Action action, boolean lock) {
        return requireAction(principal, target, snapshot, head, acl, grants, action, lock, false);
    }

    private Mono<Void> requireAction(Principal principal, Target target, WorkspaceSnapshot snapshot, Head head,
                                     ResourceAccess acl, List<ResourceGrant> grants, Action action, boolean lock, boolean reducing) {
        var policy = ResourceAclSupport.policy(action, snapshot, reducing);
        if (policy != AccessReasonEnum.ALLOWED) return Mono.error(permissionFailure(policy));
        return grantDecision(principal.subjectId(), target, snapshot, head, acl, grants, action, lock)
                .flatMap(reason -> reason == AccessReasonEnum.ALLOWED ? Mono.empty() : Mono.error(rejected(PlatformErrorCodeEnum.ACCESS_DENIED)));
    }

    private Mono<AccessReasonEnum> grantDecision(String subject, Target target, WorkspaceSnapshot snapshot, Head head,
            ResourceAccess acl, List<ResourceGrant> grants, Action action, boolean lock) {
        return Flux.fromIterable(grants)
                .filter(grant -> action.equals(grant.action()) && ResourceAclSupport.matches(grant, acl, snapshot, clock.instant()))
                .concatMap(grant -> sourceAllows(subject, target, snapshot, grant, lock)).any(Boolean::booleanValue).flatMap(allowed -> {
                    if (!allowed) return Mono.just(AccessReasonEnum.ACTION_NOT_GRANTED);
                    var domain = ArticleResourceStates.restrict(head.descriptor(), action);
                    if (domain != AccessReasonEnum.ALLOWED) return Mono.just(domain);
                    return restrictionAllows(subject, target, head.restriction(), lock)
                            .map(permitted -> permitted ? AccessReasonEnum.ALLOWED : AccessReasonEnum.DOMAIN_DENIED);
                });
    }

    private Mono<Boolean> restrictionAllows(Principal principal, Target target, String restriction, boolean lock) {
        return restrictionAllows(principal.subjectId(), target, restriction, lock);
    }

    private Mono<Boolean> restrictionAllows(String subject, Target target, String restriction, boolean lock) {
        if ("UNRESTRICTED".equals(restriction)) return Mono.just(true);
        if (!organizationEnabled || !List.of("ALLOW_LIST", "DENY_LIST").contains(restriction)) return Mono.just(false);
        return scope(target, """
                SELECT subject_id FROM arte_article_access_restriction_subject
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND subject_id = :subject
                """ + locking(lock)).bind("subject", subject).mapValue(String.class).one().hasElement()
                .map(listed -> listed == "ALLOW_LIST".equals(restriction));
    }

    private Mono<Boolean> sourceAllows(String subject, Target target, WorkspaceSnapshot snapshot, ResourceGrant grant, boolean lock) {
        if (grant.source() != GrantSourceEnum.COLLECTION) return Mono.just(true);
        var kind = grant.target().kind();
        if (!organizationEnabled || !ARTICLE.equals(grant.resource().type()) || !snapshot.policy().rules().shareTargetKinds().contains(kind)
                || !snapshot.tenant().policy().rules().shareTargetKinds().contains(kind)) return Mono.just(false);
        return scope(target, """
                SELECT rule.mode, rule.expires_at, rule.container_kind, rule.container_id, source.relation_generation
                FROM arte_article_share_rule rule
                JOIN arte_article_share_rule_grant source
                  ON source.tenant_id = rule.tenant_id AND source.workspace_id = rule.workspace_id AND source.rule_id = rule.id
                WHERE rule.tenant_id = :tenant AND rule.workspace_id = :space AND rule.id = :rule
                  AND source.grant_id = :grant AND source.article_id = :article AND source.enabled = TRUE
                """ + locking(lock)).bind("rule", grant.sourceOperationId()).bind("grant", grant.id()).map((row, metadata) ->
                new Share(ShareMode.valueOf(row.get("mode", String.class)), row.get("expires_at", Instant.class),
                        row.get("container_kind", String.class), row.get("container_id", String.class),
                        row.get("relation_generation", Long.class))).one()
                .filter(rule -> rule.mode() != ShareMode.REVOKED && (rule.expiresAt() == null || clock.instant().isBefore(rule.expiresAt())))
                .flatMap(rule -> database.sql("""
                        SELECT rule_id FROM arte_article_share_rule_exclusion
                        WHERE rule_id = :rule AND article_id IN ('', :article) AND subject_id IN ('', :subject)
                        LIMIT 1
                        """ + locking(lock)).bind("rule", grant.sourceOperationId()).bind("article", target.articleId()).bind("subject", subject)
                        .mapValue(String.class).one().hasElement().flatMap(excluded -> excluded ? Mono.just(false)
                                : rule.mode() == ShareMode.FIXED ? Mono.just(true) : currentRelation(target, rule, lock)))
                .defaultIfEmpty(false);
    }

    private Mono<Boolean> currentRelation(Target target, Share share, boolean lock) {
        if (ARTICLE_FOLDER.value().equals(share.kind())) {
            return scope(target, """
                    SELECT location.membership_generation AS generation
                    FROM arte_article_folder folder
                    JOIN arte_article_location location ON location.tenant_id = folder.tenant_id AND location.workspace_id = folder.workspace_id
                      AND location.folder_id = folder.id
                    WHERE folder.tenant_id = :tenant AND folder.workspace_id = :space AND folder.id = :container
                      AND folder.state = 'ACTIVE' AND location.article_id = :article
                    """ + locking(lock)).bind("container", share.container())
                    .map((row, metadata) -> row.get("generation", Long.class) == share.generation()).one().defaultIfEmpty(false);
        }
        if (!COLLECTION.value().equals(share.kind())) return Mono.error(rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        return scope(target, """
                SELECT relation.relation_generation
                FROM arte_article_collection collection
                JOIN arte_article_collection_item relation ON relation.tenant_id = collection.tenant_id
                  AND relation.workspace_id = collection.workspace_id AND relation.collection_id = collection.id
                WHERE collection.tenant_id = :tenant AND collection.workspace_id = :space AND collection.id = :container
                  AND collection.state = 'ACTIVE' AND relation.article_id = :article AND relation.active_slot = 1
                """ + locking(lock)).bind("container", share.container())
                .map((row, metadata) -> row.get("relation_generation", Long.class) == share.generation()).one().defaultIfEmpty(false);
    }

    private static String locking(boolean lock) {
        return lock ? " FOR UPDATE" : "";
    }

    private DatabaseClient.GenericExecuteSpec scope(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    private static PlatformException unavailable(Throwable failure) {
        var error = rejected(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        error.initCause(failure);
        return error;
    }

    private static PlatformException rejected(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "article-writing");
    }

    private static PlatformException permissionFailure(AccessReasonEnum reason) {
        return rejected(switch (reason) {
            case LIFECYCLE_DENIED -> PlatformErrorCodeEnum.SPACE_READ_ONLY;
            case POLICY_DENIED -> PlatformErrorCodeEnum.POLICY_DENIED;
            default -> PlatformErrorCodeEnum.ACCESS_DENIED;
        });
    }

    /**
     * 锁定的文章及访问名单模式。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:45 ✾
     */
    private record Head(ResourceDescriptor descriptor, String restriction) {
    }

    /**
     * 当前容器共享规则及授权绑定的成员代次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:45 ✾
     */
    private record Share(ShareMode mode, Instant expiresAt, String kind, String container, long generation) {
    }
}
