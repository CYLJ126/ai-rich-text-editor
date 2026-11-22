package com.arte.article.transport;

import com.arte.article.application.ArticleOrganizationService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.application.ArticleSharingService.Selection;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.HomeQuery;
import com.arte.article.contract.ArticleOrganization.*;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.collection.CollectionMemberOperation;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.access.*;
import com.arte.core.pojo.collection.CollectionMemberChange;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;
import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.core.constant.platform.PlatformResourceTypes.*;

/**
 * 提供文章目录、集合、收藏和共享接口。
 */
@RestController
@RequestMapping(HTTP_PREFIX)
public class ArticleOrganizationController {

    private final ArticleWritingQueries queries;
    private final ArticleRevisionCommands revisions;
    private final boolean publicTags;

    public ArticleOrganizationController(ArticleWritingQueries queries, ArticleRevisionCommands revisions, boolean publicTags) {
        this.queries = queries;
        this.revisions = revisions;
        this.publicTags = publicTags;
    }

    boolean publicTagsEnabled() {
        return publicTags;
    }

    /**
     * 分页读取文章首页列表。
     */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/articles/organized")
    public Mono<ResultContext<?>> feed(Authentication authentication, @RequestBody FeedInput body) {
        return feed(authentication, body, body.view() == null ? FeedView.ALL : body.view());
    }

    /** 分页读取最近阅读的文章。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/articles/recent")
    public Mono<ResultContext<?>> recent(Authentication authentication, @RequestBody FeedInput body) {
        return feed(authentication, body, FeedView.RECENT);
    }

    /** 分页读取已收藏的文章。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/articles/favorites")
    public Mono<ResultContext<?>> favorites(Authentication authentication, @RequestBody FeedInput body) {
        return feed(authentication, body, FeedView.FAVORITES);
    }

    private Mono<ResultContext<?>> feed(Authentication authentication, FeedInput body, FeedView view) {
        HomeQuery query = new HomeQuery(list(body.workspaceFilters()), body.cursor(), body.limit() == null ? 20 : body.limit());
        String tag = body.tag() == null ? null : ArticleOrganizationService.normalizeTag(body.tag());
        return queries.feed(authentication, query, view, tag, body.tagSelection()).map(ResultContext::success);
    }

    /** 读取文章的个人阅读和收藏状态。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/reading/get")
    public Mono<ResultContext<?>> personal(Authentication authentication, @RequestBody Target target) {
        return queries.personal(authentication, target).map(ResultContext::success);
    }

    /** 记录当前用户阅读了文章。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/reading/update")
    public Mono<ResultContext<?>> reading(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody Target target) {
        return revisions.updatePersonal(authentication, meta(key), target, null).map(ResultContext::success);
    }

    /** 更新文章的收藏状态。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/favorites/set")
    public Mono<ResultContext<?>> favorite(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody FavoriteInput body) {
        if (body.favorite() == null) {
            throw new IllegalArgumentException("favorite state required");
        }
        return revisions.updatePersonal(authentication, meta(key), body.target(), body.favorite()).map(ResultContext::success);
    }

    /** 读取文章标签。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/tags/get")
    public Mono<ResultContext<?>> tags(Authentication authentication, @RequestBody Target target) {
        requireLegacyTags();
        return queries.tags(authentication, target).map(ResultContext::success);
    }

    /** 替换文章标签。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/tags/set")
    public Mono<ResultContext<?>> tags(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody TagsInput body) {
        requireLegacyTags();
        return revisions.setTags(authentication, meta(key), body.target(), required(body.expectedVersion()), list(body.names())).map(ResultContext::success);
    }

    private void requireLegacyTags() {
        if (publicTags) throw new ArticleFailure(CAPABILITY_NOT_READY);
    }

    /** 读取指定目录及其可见内容。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/get")
    public Mono<ResultContext<?>> folder(Authentication authentication, @RequestBody FolderInput body) {
        return queries.folder(authentication, body.scope(), body.id()).map(ResultContext::success);
    }

    /** 分页列出空间根目录的内容。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/list")
    public Mono<ResultContext<?>> folders(Authentication authentication, @RequestBody FolderList body) {
        return queries.folders(authentication, body.scope(), body.parentId(), page(body.page()), false).map(ResultContext::success);
    }

    /**
     * 列出空间目录树之外、当前用户可以直接打开的目录和文章。
     */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/detached")
    public Mono<ResultContext<?>> detachedFolders(Authentication authentication, @RequestBody DetachedCatalogInput body) {
        return queries.detachedCatalog(authentication, body.cursor(), body.limit() == null ? 30 : body.limit())
                .map(ResultContext::success);
    }

    /** 列出可作为目标的目录。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/destinations")
    public Mono<ResultContext<?>> destinations(Authentication authentication, @RequestBody FolderDestination body) {
        return queries.folderOptions(authentication, body.scope(), body.cursor(), false).map(ResultContext::success);
    }

    /** 在指定空间或上级目录下创建目录。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/create")
    public Mono<ResultContext<?>> createFolder(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                               @RequestBody FolderCreate body) {
        return revisions.createFolder(authentication, meta(key), body.scope(), body.name(), body.parentId(),
                body.rank() == null ? 0 : body.rank()).map(ResultContext::success);
    }

    /** 列出回收站中的目录。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/trashed")
    public Mono<ResultContext<?>> trashedFolders(Authentication authentication, @RequestBody CollectionList body) {
        return queries.folders(authentication, body.scope(), null, page(body.page()), true).map(ResultContext::success);
    }

    /** 复制目录及明确选中的文章。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/copy")
    public Mono<ResultContext<?>> copyFolder(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                              @RequestBody FolderCopy body) {
        return revisions.copyFolder(authentication, meta(key), body.scope(), body.id(), required(body.expectedVersion()),
                body.parentId(), body.name(), list(body.articles())).map(ResultContext::success);
    }

    /** 重命名、移动、回收或恢复目录。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/folders/{operation:rename|move|reorder|trash|restore}")
    public Mono<ResultContext<?>> changeFolder(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                               @PathVariable("operation") String operation, @RequestBody FolderChange body) {
        return revisions.changeFolder(authentication, meta(key), body.scope(), body.id(), required(body.expectedVersion()),
                operation, body.name(), body.parentId(), body.rank(), body.placement()).map(ResultContext::success);
    }

    /** 读取文章的当前目录位置。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/articles/position")
    public Mono<ResultContext<?>> position(Authentication authentication, @RequestBody Target target) {
        return queries.position(authentication, target).map(ResultContext::success);
    }

    /** 移动文章或变更目录排序。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/articles/{operation:move|reorder}")
    public Mono<ResultContext<?>> move(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                       @PathVariable("operation") String operation, @RequestBody MoveInput body) {
        return revisions.changePosition(authentication, meta(key), body.target(), required(body.expectedArticleVersion()),
                required(body.expectedPositionVersion()), body.folderId(), body.placement() == null ? required(body.rank()) : 0,
                operation.equals("reorder"), body.sharingConfirmation(), body.placement()).map(ResultContext::success);
    }

    /** 复制指定文章修订。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/articles/copy")
    public Mono<ResultContext<?>> copy(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                        @RequestBody CopyInput body) {
        return revisions.copyArticle(authentication, meta(key), body.source(), required(body.revisionNo()),
                body.folderId(), body.title(), body.sharingConfirmation()).map(ResultContext::success);
    }

    /** 批量调整文章的目录位置。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/articles/batchMove")
    public Mono<ResultContext<?>> moveBatch(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody BatchMove body) {
        return revisions.moveArticles(authentication, meta(key), body.scope(), list(body.items()), body.folderId(), body.sharingConfirmation())
                .map(ResultContext::success);
    }

    /** 读取指定集合。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/get")
    public Mono<ResultContext<?>> collection(Authentication authentication, @RequestBody Container target) {
        return queries.collection(authentication, target).map(ResultContext::success);
    }

    /** 分页列出空间中的集合。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/list")
    public Mono<ResultContext<?>> collections(Authentication authentication, @RequestBody CollectionList body) {
        return queries.collections(authentication, body.scope(), page(body.page()), false).map(ResultContext::success);
    }

    /** 创建空的文章集合。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/create")
    public Mono<ResultContext<?>> createCollection(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                                   @RequestBody CollectionCreate body) {
        return revisions.createCollection(authentication, meta(key), body.scope(), body.name(), body.description(), body.cover())
                .map(ResultContext::success);
    }

    /** 列出回收站中的集合。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/trashed")
    public Mono<ResultContext<?>> trashedCollections(Authentication authentication, @RequestBody CollectionList body) {
        return queries.collections(authentication, body.scope(), page(body.page()), true).map(ResultContext::success);
    }

    /** 复制文章集合。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/copy")
    public Mono<ResultContext<?>> copyCollection(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                                 @RequestBody CollectionCopy body) {
        return revisions.copyCollection(authentication, meta(key), body.target(), required(body.expectedVersion()),
                required(body.expectedMembershipVersion()), body.name(), body.description(), body.cover(), list(body.articleIds()))
                .map(ResultContext::success);
    }

    /** 重命名、回收或恢复集合。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/{operation:update|trash|restore}")
    public Mono<ResultContext<?>> updateCollection(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                                   @PathVariable("operation") String operation, @RequestBody CollectionChange body) {
        return revisions.updateCollection(authentication, meta(key), body.target(), required(body.expectedVersion()), body.name(),
                body.description(), body.cover(), operation).map(ResultContext::success);
    }

    /** 分页读取集合中的可见成员。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/items")
    public Mono<ResultContext<?>> collectionItems(Authentication authentication, @RequestBody CollectionItems body) {
        return queries.collectionMembers(authentication, body.target(), page(body.page())).map(ResultContext::success);
    }

    /** 读取指定集合成员的文章标题。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/memberTitles")
    public Mono<ResultContext<?>> memberTitles(Authentication authentication, @RequestBody CollectionItems body) {
        return queries.collectionMemberTitles(authentication, body.target(), page(body.page())).map(ResultContext::success);
    }

    /** 添加、删除或重排集合成员。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/collections/{operation:addItems|removeItems|reorder}")
    public Mono<ResultContext<?>> changeItems(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                               @PathVariable("operation") String operation, @RequestBody CollectionItemsChange body) {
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
        var change = new CollectionMemberChange(meta(key), scope, body.target().resource(), required(body.expectedMembershipVersion()), action, members);
        return revisions.changeCollectionMembers(authentication, change, body.sharingConfirmation()).map(ResultContext::success);
    }

    /** 读取文章当前的访问范围。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/access")
    public Mono<ResultContext<?>> access(Authentication authentication, @RequestBody Container target) {
        return queries.shareAccess(authentication, checked(target)).map(ResultContext::success);
    }

    /** 分页读取可管理的文章授权。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/list")
    public Mono<ResultContext<?>> grants(Authentication authentication, @RequestBody GrantList body) {
        return queries.shareGrants(authentication, checked(body.target()), page(body.page()), false).map(ResultContext::success);
    }

    /** 查看当前用户自己的文章授权。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/mine")
    public Mono<ResultContext<?>> ownGrants(Authentication authentication, @RequestBody Container target) {
        return queries.ownShareGrants(authentication, checked(target)).map(ResultContext::success);
    }

    /** 列出当前用户签发的授权。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/issued")
    public Mono<ResultContext<?>> issued(Authentication authentication, @RequestBody GrantList body) {
        return queries.shareGrants(authentication, checked(body.target()), page(body.page()), true).map(ResultContext::success);
    }

    /** 给选定接收对象授予文章权限。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/grant")
    public Mono<ResultContext<?>> grant(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                         @RequestBody DirectGrant body) {
        Container target = checked(body.target());
        var command = new ResourceAccessCommands.GrantResource(meta(key), target.scope(), target.resource(),
                required(body.expectedAclVersion()), body.recipient().grantRecipient(target.scope()), body.actions(), body.expiresAt());
        return revisions.grantShare(authentication, command).map(ResultContext::success);
    }

    /** 撤销指定文章授权。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/{operation:revoke|leave}")
    public Mono<ResultContext<?>> revoke(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                          @PathVariable("operation") String operation, @RequestBody DirectRevoke body) {
        Container target = checked(body.target());
        ResourceAccessCommands.RevokeGrant command = new ResourceAccessCommands.RevokeGrant(meta(key), target.scope(),
                target.resource(), body.grantId(), required(body.expectedAclVersion()), required(body.expectedGrantVersion()));
        return revisions.revokeShare(authentication, command, operation.equals("leave")).map(ResultContext::success);
    }

    /** 批量调整文章可见范围。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/visibility")
    public Mono<ResultContext<?>> visibility(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                              @RequestBody VisibilityInput body) {
        Container target = checked(body.target());
        List<VisibilityGrant> shared = list(body.grants()).stream()
                .map(item -> new VisibilityGrant(item.recipient().grantRecipient(target.scope()),
                        item.actions(), item.expiresAt())).toList();
        var command = new ResourceAccessCommands.ChangeVisibility(meta(key), target.scope(), target.resource(), required(body.expectedAclVersion()),
                ResourceVisibilityEnum.valueOf(body.visibility()), shared);
        return revisions.changeShareVisibility(authentication, command).map(ResultContext::success);
    }

    /** 读取文章当前的访问限制。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/restrictions/preview")
    public Mono<ResultContext<?>> restriction(Authentication authentication, @RequestBody Target target) {
        return queries.restriction(authentication, target).map(ResultContext::success);
    }

    /** 设置或取消文章访问限制。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/restrictions/update")
    public Mono<ResultContext<?>> restrict(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                            @RequestBody RestrictionInput body) {
        return revisions.restrict(authentication, meta(key), body.target(), body.mode(), list(body.subjects()),
                required(body.expectedArticleVersion()), required(body.expectedAclVersion())).map(ResultContext::success);
    }

    /** 预览共享规则会影响的文章和接收对象。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping({"/sharing/preview", "/sharing/rules/preview"})
    public Mono<ResultContext<?>> preview(Authentication authentication, @RequestBody RulePreview body) {
        long page = body.page() == null ? 1 : body.page();
        return queries.sharingPreview(authentication, body.container(), page, body.recipient(), body.expiresAt())
                .map(ResultContext::success);
    }

    /** 为目录或集合建立共享规则。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping({"/sharing/batch", "/sharing/rules/create"})
    public Mono<ResultContext<?>> share(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody RuleCreate body) {
        return revisions.createSharingRule(authentication, meta(key), body.container(), body.recipient(), body.mode(), body.expiresAt(),
                required(body.expectedContainerVersion()), list(body.selected()), list(body.exclusions())).map(ResultContext::success);
    }

    /** 列出目录或集合上的共享规则。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/rules/list")
    public Mono<ResultContext<?>> rules(Authentication authentication, @RequestBody Container container) {
        return queries.sharingRules(authentication, container).map(ResultContext::success);
    }

    /** 预览加入共享容器后新增的阅读权限。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/rules/joinPreview")
    public Mono<ResultContext<?>> joinPreview(Authentication authentication, @RequestBody Container container) {
        return queries.joinPreview(authentication, container).map(ResultContext::success);
    }

    /** 查询共享规则及后台处理状态。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/rules/status")
    public Mono<ResultContext<?>> rule(Authentication authentication, @RequestBody RuleStatus body) {
        return queries.sharingRuleStatus(authentication, body.scope(), body.id()).map(ResultContext::success);
    }

    /** 更新或撤回共享规则。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/rules/update")
    public Mono<ResultContext<?>> updateRule(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody RuleUpdate body) {
        return revisions.updateSharingRule(authentication, meta(key), body.container(), body.id(), required(body.expectedVersion()),
                body.mode(), body.exclusions()).map(ResultContext::success);
    }

    /** 重新提交失败的共享规则任务。 */
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/sharing/rules/retry")
    public Mono<ResultContext<?>> retryRule(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody RuleRetry body) {
        return revisions.retrySharingRule(authentication, meta(key), body.container(), body.id(), required(body.expectedVersion()),
                body.articleId()).map(ResultContext::success);
    }

    private static Container checked(Container target) {
        if (!Set.of(ARTICLE, ARTICLE_FOLDER, COLLECTION).contains(target.resource().type())) {
            throw new IllegalArgumentException("article resource required");
        }
        return target;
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

    /**
     * 文章首页列表的分页和筛选条件。
     *
     * @param workspaceFilters 选定的工作空间范围
     * @param cursor 继续读取下一页使用的游标
     * @param limit 本次最多返回的条数
     * @param view 当前记录对调用方可见的业务信息
     * @param tag 用于筛选的文章标签
     */
    public record FeedInput(List<Scope> workspaceFilters, String cursor, Integer limit, FeedView view, String tag,
                            com.arte.article.contract.ArticleSearch.TagSelection tagSelection) {
    }

    /**
     * 更新文章收藏状态的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param favorite 当前是否已收藏
     */
    public record FavoriteInput(Target target, Boolean favorite) {
    }

    /**
     * 替换文章标签的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedVersion 调用方预期的资源版本
     * @param names 名称列表
     */
    public record TagsInput(Target target, Long expectedVersion, List<String> names) {
    }

    /**
     * 定位一个目录的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     */
    public record FolderInput(Scope scope, String id) {
    }

    /**
     * 列出可用目标目录的请求。
     *
     * @param scope 所属租户和工作空间
     * @param cursor 继续读取下一页使用的游标
     */
    public record FolderDestination(Scope scope, String cursor) {
    }

    /**
     * 查询目录内容的分页条件。
     *
     * @param scope 所属租户和工作空间
     * @param parentId 上一级目录标识
     * @param page 页码、页大小等分页条件
     */
    public record FolderList(Scope scope, String parentId, PageQuery page) {
    }

    public record DetachedCatalogInput(String cursor, Integer limit) {
    }

    /**
     * 创建文章目录的请求。
     *
     * @param scope 所属租户和工作空间
     * @param parentId 上一级目录标识
     * @param name 用于显示的名称
     * @param rank 条目在所属列表中的排序值
     */
    public record FolderCreate(Scope scope, String parentId, String name, Long rank) {
    }

    /**
     * 修改、移动、回收或恢复目录的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     * @param expectedVersion 调用方预期的资源版本
     * @param name 用于显示的名称
     * @param parentId 上一级目录标识
     * @param rank 条目在所属列表中的排序值
     */
    public record FolderChange(Scope scope, String id, Long expectedVersion, String name, String parentId, Long rank,
                               DropPlacement placement) {
    }

    /**
     * 复制目录及其选中内容的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     * @param expectedVersion 调用方预期的资源版本
     * @param name 用于显示的名称
     * @param parentId 上一级目录标识
     * @param articles 当前可见或选中的文章列表
     */
    public record FolderCopy(Scope scope, String id, Long expectedVersion, String name, String parentId,
                             List<ArticleOrganizationService.CopyArticle> articles) {
    }

    /**
     * 移动文章或调整排序的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedArticleVersion 调用方预期的正式文章版本
     * @param expectedPositionVersion 调用方预期的目录位置版本
     * @param folderId 目录标识
     * @param rank 条目在所属列表中的排序值
     * @param sharingConfirmation 对目标位置共享影响的确认凭据
     */
    public record MoveInput(Target target, Long expectedArticleVersion, Long expectedPositionVersion, String folderId,
                            Long rank, String sharingConfirmation, DropPlacement placement) {
    }

    /**
     * 将固定修订复制为新文章的请求。
     *
     * @param source 原始文章、引用资料或交付资源
     * @param revisionNo 文章正文修订号
     * @param folderId 目录标识
     * @param title 文章标题或目标副本标题
     * @param sharingConfirmation 对目标位置共享影响的确认凭据
     */
    public record CopyInput(Target source, Long revisionNo, String folderId, String title, String sharingConfirmation) {
    }

    /**
     * 批量移动文章的请求。
     *
     * @param scope 所属租户和工作空间
     * @param items 本页或本次操作包含的条目
     * @param folderId 目录标识
     * @param sharingConfirmation 对目标位置共享影响的确认凭据
     */
    public record BatchMove(Scope scope, List<ArticleOrganizationService.MoveItem> items,
                            String folderId, String sharingConfirmation) {
    }

    /**
     * 列出当前空间集合的分页条件。
     *
     * @param scope 所属租户和工作空间
     * @param page 页码、页大小等分页条件
     */
    public record CollectionList(Scope scope, PageQuery page) {
    }

    /**
     * 创建文章集合的请求。
     *
     * @param scope 所属租户和工作空间
     * @param name 用于显示的名称
     * @param description 用于展示的简短说明
     * @param cover 文章封面
     */
    public record CollectionCreate(Scope scope, String name, String description, String cover) {
    }

    /**
     * 修改或变更集合状态的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedVersion 调用方预期的资源版本
     * @param name 用于显示的名称
     * @param description 用于展示的简短说明
     * @param cover 文章封面
     */
    public record CollectionChange(Container target, Long expectedVersion, String name, String description,
                                   String cover) {
    }

    /**
     * 复制文章集合的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedVersion 调用方预期的资源版本
     * @param expectedMembershipVersion 调用方预期的集合成员版本
     * @param name 用于显示的名称
     * @param description 用于展示的简短说明
     * @param cover 文章封面
     * @param articleIds 参与本次操作的文章标识
     */
    public record CollectionCopy(Container target, Long expectedVersion, Long expectedMembershipVersion, String name,
                                 String description, String cover, List<String> articleIds) {
    }

    /**
     * 读取集合成员的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param page 页码、页大小等分页条件
     */
    public record CollectionItems(Container target, PageQuery page) {
    }

    /**
     * 变更集合成员和排序的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedMembershipVersion 调用方预期的集合成员版本
     * @param articleIds 参与本次操作的文章标识
     * @param sharingConfirmation 对目标位置共享影响的确认凭据
     */
    public record CollectionItemsChange(Container target, Long expectedMembershipVersion, List<String> articleIds,
                                        String sharingConfirmation) {
    }

    /**
     * 分页列出文章授权的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param page 页码、页大小等分页条件
     */
    public record GrantList(Container target, PageQuery page) {
    }

    /**
     * 向指定接收对象授予文章权限的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedAclVersion 调用方预期的授权版本
     * @param recipient 接收共享或通知的主体
     * @param actions 可用或申请授予的权限动作
     * @param expiresAt 到期时间
     */
    public record DirectGrant(Container target, Long expectedAclVersion, Recipient recipient, Set<Action> actions,
                              Instant expiresAt) {
    }

    /**
     * 撤销一条文章授权的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedAclVersion 调用方预期的授权版本
     * @param grantId 授权记录标识
     * @param expectedGrantVersion 调用方预期的授权记录版本
     */
    public record DirectRevoke(Container target, Long expectedAclVersion, String grantId, Long expectedGrantVersion) {
    }

    /**
     * 批量变更可见性的一篇文章。
     *
     * @param recipient 接收共享或通知的主体
     * @param actions 可用或申请授予的权限动作
     * @param expiresAt 到期时间
     */
    public record VisibilityItem(Recipient recipient, Set<Action> actions, Instant expiresAt) {
    }

    /**
     * 批量调整文章可见范围的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedAclVersion 调用方预期的授权版本
     * @param visibility 文章或授权的可见范围
     * @param grants 本次读取或操作涉及的授权
     */
    public record VisibilityInput(Container target, Long expectedAclVersion, String visibility,
                                  List<VisibilityItem> grants) {
    }

    /**
     * 更新文章访问限制的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param mode 本次操作采用的处理方式
     * @param subjects 当前处理的主体列表
     * @param expectedArticleVersion 调用方预期的正式文章版本
     * @param expectedAclVersion 调用方预期的授权版本
     */
    public record RestrictionInput(Target target, RestrictionMode mode, List<String> subjects,
                                   Long expectedArticleVersion, Long expectedAclVersion) {
    }

    /**
     * 预览共享规则影响的请求。
     *
     * @param container 共享或交付对应的资源容器
     * @param page 页码、页大小等分页条件
     * @param recipient 接收共享或通知的主体
     * @param expiresAt 到期时间
     */
    public record RulePreview(Container container, Long page, Recipient recipient, Instant expiresAt) {
    }

    /**
     * 为目录或集合创建共享规则的请求。
     *
     * @param container 共享或交付对应的资源容器
     * @param recipient 接收共享或通知的主体
     * @param mode 本次操作采用的处理方式
     * @param expiresAt 到期时间
     * @param expectedContainerVersion 调用方预期的目录或集合版本
     * @param selected 是否选择该条目或已选中的条目
     * @param exclusions 不包含在本次规则中的文章或主体
     */
    public record RuleCreate(Container container, Recipient recipient, ShareMode mode, Instant expiresAt,
                             Long expectedContainerVersion, List<Selection> selected,
                             List<Exclusion> exclusions) {
    }

    /**
     * 查询共享规则执行状态的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     */
    public record RuleStatus(Scope scope, String id) {
    }

    /**
     * 更新或撤回共享规则的请求。
     *
     * @param container 共享或交付对应的资源容器
     * @param id 当前记录的标识
     * @param expectedVersion 调用方预期的资源版本
     * @param mode 本次操作采用的处理方式
     * @param exclusions 不包含在本次规则中的文章或主体
     */
    public record RuleUpdate(Container container, String id, Long expectedVersion, ShareMode mode,
                             List<Exclusion> exclusions) {
    }

    /**
     * 重试共享规则任务的请求。
     *
     * @param container 共享或交付对应的资源容器
     * @param id 当前记录的标识
     * @param expectedVersion 调用方预期的资源版本
     * @param articleId 文章标识
     */
    public record RuleRetry(Container container, String id, Long expectedVersion, String articleId) {
    }
}
