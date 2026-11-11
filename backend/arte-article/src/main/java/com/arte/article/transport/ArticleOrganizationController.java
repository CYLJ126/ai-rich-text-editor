package com.arte.article.transport;

import com.arte.article.application.ArticleCollectionService;
import com.arte.article.application.ArticleOrganizationService;
import com.arte.article.application.ArticleSharingService;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.HomeQuery;
import com.arte.article.contract.ArticleOrganization.*;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.api.access.ResourceAccessService;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.collection.CollectionMemberOperation;
import com.arte.core.enums.workspace.WorkspaceRoleEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.collection.CollectionMemberChange;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

@RestController
@RequestMapping(HTTP_PREFIX)
@PreAuthorize("isAuthenticated()")
public class ArticleOrganizationController {

    private final ArticleOrganizationService organization;
    private final ArticleCollectionService collections;
    private final ArticleSharingService sharing;
    private final ArticleWritingService writing;
    private final ResourceAccessService acl;
    private final ArticleActorResolver actors;
    private final PublicTransactionRunner tx;

    public ArticleOrganizationController(ArticleOrganizationService organization, ArticleCollectionService collections,
                                         ArticleSharingService sharing, ArticleWritingService writing, ResourceAccessService acl,
                                         ArticleActorResolver actors, PublicTransactionRunner tx) {
        this.organization = organization;
        this.collections = collections;
        this.sharing = sharing;
        this.writing = writing;
        this.acl = acl;
        this.actors = actors;
        this.tx = tx;
    }

    @PostMapping("/articles/organized")
    public ResultContext<?> feed(@RequestBody FeedInput body) {
        return feed(body, body.view() == null ? FeedView.ALL : body.view());
    }

    @PostMapping("/articles/recent")
    public ResultContext<?> recent(@RequestBody FeedInput body) {
        return feed(body, FeedView.RECENT);
    }

    @PostMapping("/articles/favorites")
    public ResultContext<?> favorites(@RequestBody FeedInput body) {
        return feed(body, FeedView.FAVORITES);
    }

    private ResultContext<?> feed(FeedInput body, FeedView view) {
        HomeQuery query = new HomeQuery(list(body.workspaceFilters()), body.cursor(), body.limit() == null ? 20 : body.limit());
        String tag = body.tag() == null ? null : ArticleOrganizationService.normalizeTag(body.tag());
        return ResultContext.success(writing.list(actors.currentActor(), query, view, tag));
    }

    @PostMapping("/reading/get")
    public ResultContext<?> personal(@RequestBody Target target) {
        return ResultContext.success(organization.personal(actors.currentActor(), target));
    }

    @PostMapping("/reading/update")
    public ResultContext<?> reading(@RequestHeader("Idempotency-Key") String key, @RequestBody Target target) {
        return mutate(actor -> organization.personal(actor, target, meta(key), null));
    }

    @PostMapping("/favorites/set")
    public ResultContext<?> favorite(@RequestHeader("Idempotency-Key") String key, @RequestBody FavoriteInput body) {
        if (body.favorite() == null) {
            throw new IllegalArgumentException("favorite state required");
        }
        return mutate(actor -> organization.personal(actor, body.target(), meta(key), body.favorite()));
    }

    @PostMapping("/tags/get")
    public ResultContext<?> tags(@RequestBody Target target) {
        return ResultContext.success(organization.tags(actors.currentActor(), target));
    }

    @PostMapping("/tags/set")
    public ResultContext<?> tags(@RequestHeader("Idempotency-Key") String key, @RequestBody TagsInput body) {
        return mutate(actor -> organization.setTags(actor, body.target(), meta(key), required(body.expectedVersion()), list(body.names())));
    }

    @PostMapping("/folders/get")
    public ResultContext<?> folder(@RequestBody FolderInput body) {
        return ResultContext.success(organization.folder(actors.currentActor(), body.scope(), body.id()));
    }

    @PostMapping("/folders/list")
    public ResultContext<?> folders(@RequestBody FolderList body) {
        return ResultContext.success(organization.folderContents(actors.currentActor(), body.scope(), body.parentId(), page(body.page())));
    }

    @PostMapping("/folders/destinations")
    public ResultContext<?> destinations(@RequestBody FolderDestination body) {
        return ResultContext.success(writing.destinationFolders(actors.currentActor(), body.scope(), body.cursor(), false));
    }

    @PostMapping("/folders/create")
    public ResultContext<?> createFolder(@RequestHeader("Idempotency-Key") String key, @RequestBody FolderCreate body) {
        return mutate(actor -> organization.createFolder(actor, body.scope(), meta(key), body.name(), body.parentId(),
                body.rank() == null ? 0 : body.rank()));
    }

    @PostMapping("/folders/trashed")
    public ResultContext<?> trashedFolders(@RequestBody CollectionList body) {
        return ResultContext.success(organization.trashedFolders(actors.currentActor(), body.scope(), page(body.page())));
    }

    @PostMapping("/folders/copy")
    public ResultContext<?> copyFolder(@RequestHeader("Idempotency-Key") String key, @RequestBody FolderCopy body) {
        return mutate(actor -> organization.copyFolder(actor, body.scope(), meta(key), body.id(), required(body.expectedVersion()),
                body.parentId(), body.name(), list(body.articles())));
    }

    @PostMapping("/folders/{operation:rename|move|reorder|trash|restore}")
    public ResultContext<?> changeFolder(@RequestHeader("Idempotency-Key") String key, @PathVariable("operation") String operation,
                                         @RequestBody FolderChange body) {
        return mutate(actor -> organization.changeFolder(actor, body.scope(), meta(key), body.id(), required(body.expectedVersion()),
                operation, body.name(), body.parentId(), body.rank()));
    }

    @PostMapping("/articles/position")
    public ResultContext<?> position(@RequestBody Target target) {
        return ResultContext.success(organization.position(actors.currentActor(), target));
    }

    @PostMapping("/articles/{operation:move|reorder}")
    public ResultContext<?> move(@RequestHeader("Idempotency-Key") String key, @PathVariable("operation") String operation,
                                 @RequestBody MoveInput body) {
        return mutate(actor -> organization.move(actor, body.target(), meta(key), required(body.expectedArticleVersion()),
                required(body.expectedPositionVersion()), body.folderId(), required(body.rank()), operation.equals("reorder"),
                body.sharingConfirmation()));
    }

    @PostMapping("/articles/copy")
    public ResultContext<?> copy(@RequestHeader("Idempotency-Key") String key, @RequestBody CopyInput body) {
        return mutate(actor -> organization.copy(actor, body.source(), meta(key), required(body.revisionNo()),
                body.folderId(), body.title(), body.sharingConfirmation()));
    }

    @PostMapping("/articles/batchMove")
    public ResultContext<?> moveBatch(@RequestHeader("Idempotency-Key") String key, @RequestBody BatchMove body) {
        return mutate(actor -> organization.moveBatch(actor, body.scope(), meta(key), list(body.items()),
                body.folderId(), body.sharingConfirmation()));
    }

    @PostMapping("/collections/get")
    public ResultContext<?> collection(@RequestBody Container target) {
        return ResultContext.success(collections.getView(actors.currentActor(), target.scope(), target.resource()));
    }

    @PostMapping("/collections/list")
    public ResultContext<?> collections(@RequestBody CollectionList body) {
        return ResultContext.success(collections.list(actors.currentActor(), body.scope(), page(body.page())));
    }

    @PostMapping("/collections/create")
    public ResultContext<?> createCollection(@RequestHeader("Idempotency-Key") String key, @RequestBody CollectionCreate body) {
        return mutate(actor -> collections.create(actor, body.scope(), meta(key), body.name(), body.description(), body.cover()));
    }

    @PostMapping("/collections/trashed")
    public ResultContext<?> trashedCollections(@RequestBody CollectionList body) {
        return ResultContext.success(collections.list(actors.currentActor(), body.scope(), page(body.page()), true));
    }

    @PostMapping("/collections/copy")
    public ResultContext<?> copyCollection(@RequestHeader("Idempotency-Key") String key, @RequestBody CollectionCopy body) {
        return mutate(actor -> collections.copy(actor, body.target(), meta(key), required(body.expectedVersion()),
                required(body.expectedMembershipVersion()), body.name(), body.description(), body.cover(), list(body.articleIds())));
    }

    @PostMapping("/collections/{operation:update|trash|restore}")
    public ResultContext<?> updateCollection(@RequestHeader("Idempotency-Key") String key, @PathVariable("operation") String operation,
                                             @RequestBody CollectionChange body) {
        return mutate(actor -> collections.update(actor, body.target(), meta(key), required(body.expectedVersion()), body.name(),
                body.description(), body.cover(), operation));
    }

    @PostMapping("/collections/items")
    public ResultContext<?> collectionItems(@RequestBody CollectionItems body) {
        return ResultContext.success(collections.listMembers(actors.currentActor(), body.target().scope(),
                body.target().resource(), page(body.page())));
    }

    @PostMapping("/collections/memberTitles")
    public ResultContext<?> memberTitles(@RequestBody CollectionItems body) {
        TrustedActor actor = actors.currentActor();
        Scope scope = body.target().scope();
        List<ResourceRef> members = collections.listMembers(actor, scope, body.target().resource(), page(body.page())).members().records();
        return ResultContext.success(organization.titles(actor, scope, members));
    }

    @PostMapping("/collections/{operation:addItems|removeItems|reorder}")
    public ResultContext<?> changeItems(@RequestHeader("Idempotency-Key") String key, @PathVariable("operation") String operation,
                                        @RequestBody CollectionItemsChange body) {
        Scope scope = body.target().scope();
        CollectionMemberOperation action = switch (operation) {
            case "addItems" -> CollectionMemberOperation.ADD;
            case "removeItems" -> CollectionMemberOperation.REMOVE;
            case "reorder" -> CollectionMemberOperation.REORDER;
            default -> throw new IllegalArgumentException("invalid member operation");
        };
        List<ResourceRef> members = list(body.articleIds()).stream()
                .map(id -> {
                    ArticleContracts.resourceId(id);
                    return new ResourceRef(scope.tenantId(), ARTICLE, id);
                }).toList();
        return mutate(actor -> collections.changeMembers(actor, new CollectionMemberChange(meta(key), scope,
                body.target().resource(), required(body.expectedMembershipVersion()), action, members), body.sharingConfirmation()));
    }

    @PostMapping("/sharing/access")
    public ResultContext<?> access(@RequestBody Container target) {
        target = checked(target);
        return ResultContext.success(acl.getShareAccess(actors.currentActor(), target.scope(), target.resource()));
    }

    @PostMapping("/sharing/list")
    public ResultContext<?> grants(@RequestBody GrantList body) {
        Container target = checked(body.target());
        return ResultContext.success(acl.listGrants(actors.currentActor(), target.scope(), target.resource(), page(body.page())));
    }

    @PostMapping("/sharing/mine")
    public ResultContext<?> ownGrants(@RequestBody Container target) {
        target = checked(target);
        return ResultContext.success(acl.ownGrants(actors.currentActor(), target.scope(), target.resource()));
    }

    @PostMapping("/sharing/issued")
    public ResultContext<?> issued(@RequestBody GrantList body) {
        Container target = checked(body.target());
        return ResultContext.success(acl.listIssuedGrants(actors.currentActor(), target.scope(), target.resource(), page(body.page())));
    }

    @PostMapping("/sharing/grant")
    public ResultContext<?> grant(@RequestHeader("Idempotency-Key") String key, @RequestBody DirectGrant body) {
        Container target = checked(body.target());
        return mutate(actor -> acl.grant(actor, new ResourceAccessCommands.GrantResource(meta(key), target.scope(),
                target.resource(), required(body.expectedAclVersion()), recipient(target.scope(), body.recipient()), body.actions(),
                body.expiresAt())));
    }

    @PostMapping("/sharing/{operation:revoke|leave}")
    public ResultContext<?> revoke(@RequestHeader("Idempotency-Key") String key, @PathVariable("operation") String operation,
                                   @RequestBody DirectRevoke body) {
        Container target = checked(body.target());
        ResourceAccessCommands.RevokeGrant command = new ResourceAccessCommands.RevokeGrant(meta(key), target.scope(),
                target.resource(), body.grantId(), required(body.expectedAclVersion()), required(body.expectedGrantVersion()));
        return mutate(actor -> operation.equals("leave") ? acl.leave(actor, command) : acl.revoke(actor, command));
    }

    @PostMapping("/sharing/visibility")
    public ResultContext<?> visibility(@RequestHeader("Idempotency-Key") String key, @RequestBody VisibilityInput body) {
        Container target = checked(body.target());
        List<VisibilityGrant> shared = list(body.grants()).stream()
                .map(item -> new VisibilityGrant(recipient(target.scope(), item.recipient()),
                        item.actions(), item.expiresAt())).toList();
        return mutate(actor -> acl.changeVisibility(actor, new ResourceAccessCommands.ChangeVisibility(meta(key), target.scope(),
                target.resource(), required(body.expectedAclVersion()), ResourceVisibilityEnum.valueOf(body.visibility()), shared)));
    }

    @PostMapping("/sharing/restrictions/preview")
    public ResultContext<?> restriction(@RequestBody Target target) {
        return ResultContext.success(organization.restriction(actors.currentActor(), target));
    }

    @PostMapping("/sharing/restrictions/update")
    public ResultContext<?> restrict(@RequestHeader("Idempotency-Key") String key, @RequestBody RestrictionInput body) {
        return mutate(actor -> organization.restrict(actor, body.target(), meta(key), body.mode(), list(body.subjects()),
                required(body.expectedArticleVersion()), required(body.expectedAclVersion())));
    }

    @PostMapping({"/sharing/preview", "/sharing/rules/preview"})
    public ResultContext<?> preview(@RequestBody RulePreview body) {
        return ResultContext.success(sharing.preview(actors.currentActor(), body.container(), body.page() == null ? 1 : body.page(),
                body.recipient(), body.expiresAt()));
    }

    @PostMapping({"/sharing/batch", "/sharing/rules/create"})
    public ResultContext<?> share(@RequestHeader("Idempotency-Key") String key, @RequestBody RuleCreate body) {
        return mutate(actor -> sharing.create(actor, meta(key), body.container(), body.recipient(), body.mode(), body.expiresAt(),
                required(body.expectedContainerVersion()), list(body.selected()), list(body.exclusions())));
    }

    @PostMapping("/sharing/rules/list")
    public ResultContext<?> rules(@RequestBody Container container) {
        return ResultContext.success(sharing.rules(actors.currentActor(), container));
    }

    @PostMapping("/sharing/rules/joinPreview")
    public ResultContext<?> joinPreview(@RequestBody Container container) {
        return ResultContext.success(sharing.joinPreview(actors.currentActor(), container));
    }

    @PostMapping("/sharing/rules/status")
    public ResultContext<?> rule(@RequestBody RuleStatus body) {
        return ResultContext.success(sharing.status(actors.currentActor(), body.scope(), body.id()));
    }

    @PostMapping("/sharing/rules/update")
    public ResultContext<?> updateRule(@RequestHeader("Idempotency-Key") String key, @RequestBody RuleUpdate body) {
        return mutate(actor -> sharing.update(actor, meta(key), body.container(), body.id(), required(body.expectedVersion()),
                body.mode(), body.exclusions()));
    }

    @PostMapping("/sharing/rules/retry")
    public ResultContext<?> retryRule(@RequestHeader("Idempotency-Key") String key, @RequestBody RuleRetry body) {
        return mutate(actor -> sharing.retry(actor, meta(key), body.container(), body.id(), required(body.expectedVersion()),
                body.articleId()));
    }

    private ResultContext<?> mutate(Function<TrustedActor, ?> work) {
        return ResultContext.success(tx.required(() -> work.apply(actors.currentActorInTransaction())));
    }

    private static Container checked(Container target) {
        if (!Set.of(ARTICLE, ARTICLE_FOLDER, COLLECTION).contains(target.resource().type())) {
            throw new IllegalArgumentException("article resource required");
        }
        return target;
    }

    private static GrantRecipient recipient(Scope scope, Recipient value) {
        return switch (value.kind()) {
            case SUBJECT -> new GrantRecipient.Subject(value.value());
            case ROLE -> new GrantRecipient.SpaceRole(scope, WorkspaceRoleEnum.valueOf(value.value()));
            case SPACE -> new GrantRecipient.Space(scope);
        };
    }

    private static long required(Long value) {
        if (value == null) {
            throw new IllegalArgumentException("version or rank required");
        }
        return value;
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    private static PageQuery page(PageQuery value) {
        return value == null ? new PageQuery(1, 30) : value;
    }

    private static <T> List<T> list(List<T> value) {
        return value == null ? List.of() : List.copyOf(value);
    }

    public record FeedInput(List<Scope> workspaceFilters, String cursor, Integer limit, FeedView view, String tag) {
    }

    public record FavoriteInput(Target target, Boolean favorite) {
    }

    public record TagsInput(Target target, Long expectedVersion, List<String> names) {
    }

    public record FolderInput(Scope scope, String id) {
    }

    public record FolderDestination(Scope scope, String cursor) {
    }

    public record FolderList(Scope scope, String parentId, PageQuery page) {
    }

    public record FolderCreate(Scope scope, String parentId, String name, Long rank) {
    }

    public record FolderChange(Scope scope, String id, Long expectedVersion, String name, String parentId, Long rank) {
    }

    public record FolderCopy(Scope scope, String id, Long expectedVersion, String name, String parentId,
                             List<ArticleOrganizationService.CopyArticle> articles) {
    }

    public record MoveInput(Target target, Long expectedArticleVersion, Long expectedPositionVersion, String folderId,
                            Long rank,
                            String sharingConfirmation) {
    }

    public record CopyInput(Target source, Long revisionNo, String folderId, String title, String sharingConfirmation) {
    }

    public record BatchMove(Scope scope, List<ArticleOrganizationService.MoveItem> items,
                            String folderId, String sharingConfirmation) {
    }

    public record CollectionList(Scope scope, PageQuery page) {
    }

    public record CollectionCreate(Scope scope, String name, String description, String cover) {
    }

    public record CollectionChange(Container target, Long expectedVersion, String name, String description,
                                   String cover) {
    }

    public record CollectionCopy(Container target, Long expectedVersion, Long expectedMembershipVersion, String name,
                                 String description, String cover, List<String> articleIds) {
    }

    public record CollectionItems(Container target, PageQuery page) {
    }

    public record CollectionItemsChange(Container target, Long expectedMembershipVersion, List<String> articleIds,
                                        String sharingConfirmation) {
    }

    public record GrantList(Container target, PageQuery page) {
    }

    public record DirectGrant(Container target, Long expectedAclVersion, Recipient recipient, Set<Action> actions,
                              Instant expiresAt) {
    }

    public record DirectRevoke(Container target, Long expectedAclVersion, String grantId, Long expectedGrantVersion) {
    }

    public record VisibilityItem(Recipient recipient, Set<Action> actions, Instant expiresAt) {
    }

    public record VisibilityInput(Container target, Long expectedAclVersion, String visibility,
                                  List<VisibilityItem> grants) {
    }

    public record RestrictionInput(Target target, RestrictionMode mode, List<String> subjects,
                                   Long expectedArticleVersion, Long expectedAclVersion) {
    }

    public record RulePreview(Container container, Long page, Recipient recipient, Instant expiresAt) {
    }

    public record RuleCreate(Container container, Recipient recipient, ShareMode mode, Instant expiresAt,
                             Long expectedContainerVersion, List<ArticleSharingService.Selection> selected,
                             List<Exclusion> exclusions) {
    }

    public record RuleStatus(Scope scope, String id) {
    }

    public record RuleUpdate(Container container, String id, Long expectedVersion, ShareMode mode,
                             List<Exclusion> exclusions) {
    }

    public record RuleRetry(Container container, String id, Long expectedVersion, String articleId) {
    }
}
