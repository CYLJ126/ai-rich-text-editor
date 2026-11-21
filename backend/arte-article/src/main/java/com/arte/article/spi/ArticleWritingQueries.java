package com.arte.article.spi;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.spi.adapter.ResourceRetrievalProvider;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.application.ArticleDeliveryService.DeliveryOption;
import com.arte.article.application.ArticleKnowledgeService.SearchResults;
import com.arte.article.application.ArticleDeliveryService.PolicyView;
import com.arte.article.application.ArticleDeliveryService.Preview;
import com.arte.article.application.ArticleSharingService.JoinPreview;
import com.arte.article.application.ArticleFileExchangeService.ExportSelection;
import com.arte.article.application.ArticleSharingService.RuleStatus;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleCollaboration.Comment;
import com.arte.article.contract.ArticleCollaboration.Discussion;
import com.arte.article.contract.ArticleCollaboration.Delivery;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleCollaboration.DeliveryMode;
import com.arte.article.contract.ArticleCollaboration.ItemSelection;
import com.arte.article.contract.ArticleCollaboration.Export;
import com.arte.article.contract.ArticleContracts.HomeQuery;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleOrganization.DetachedCatalogPage;
import com.arte.article.contract.ArticleOrganization.Personal;
import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.article.contract.ArticleOrganization.FolderContents;
import com.arte.article.contract.ArticleOrganization.Position;
import com.arte.article.contract.ArticleOrganization.Restriction;
import com.arte.article.contract.ArticleOrganization.ShareRule;
import com.arte.article.contract.ArticleOrganization.SharePreview;
import com.arte.article.contract.ArticleOrganization.Recipient;
import com.arte.article.contract.ArticleOrganization.Tags;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.Detail;
import com.arte.article.contract.ArticleWriting.Feed;
import com.arte.article.contract.ArticleWriting.DraftSummary;
import com.arte.article.contract.ArticleWriting.FolderOptions;
import com.arte.article.contract.ArticleWriting.Revision;
import com.arte.article.contract.ArticleWriting.RevisionSummary;
import com.arte.article.contract.ArticleWriting.Summary;
import com.arte.article.contract.ArticleSearch.AuthorOptions;
import com.arte.article.contract.ArticleSearch.AuthorsQuery;
import com.arte.article.contract.ArticleSearch.Notices;
import com.arte.article.contract.ArticleSearch.Query;
import com.arte.article.contract.ArticleSearch.Results;
import com.arte.article.contract.ArticleSearch.Status;
import com.arte.article.contract.ArticleSearch.TagSelection;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.api.collection.ResourceCollectionService.MemberPage;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 文章修订、私有草稿及操作回执的响应式读取。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 08:04 ✾
 */
public interface ArticleWritingQueries {
    Mono<Feed> feed(Authentication authentication, HomeQuery query, FeedView view, String tag, TagSelection selection);

    Mono<AuthorOptions> searchAuthors(Authentication authentication, AuthorsQuery query);

    Mono<Results> searchSql(Authentication authentication, Query query);

    Mono<Results> searchIndexed(Authentication authentication, Query query);

    Mono<SearchResults> knowledgeSearch(Authentication authentication, Scope scope, String keyword, String cursor, int limit);

    Mono<ResourceRetrievalProvider.Candidates> retrieveAiSources(ResourceRetrievalProvider.Query query, ExecutionContext context);

    Mono<DetachedCatalogPage> detachedCatalog(Authentication authentication, String cursor, int limit);

    Mono<Restriction> restriction(Authentication authentication, Target target);

    Mono<JoinPreview> joinPreview(Authentication authentication, Container container);

    Mono<List<ShareRule>> sharingRules(Authentication authentication, Container container);

    Mono<SharePreview> sharingPreview(Authentication authentication, Container container, long page, Recipient recipient, Instant expiresAt);

    Mono<RuleStatus> sharingRuleStatus(Authentication authentication, Scope scope, String id);

    Mono<AccessView> shareAccess(Authentication authentication, Container container);

    Mono<AccessView> managedResourceAccess(Authentication authentication, Container container);

    Mono<PageResult<GrantView>> shareGrants(Authentication authentication, Container container, PageQuery page, boolean issued);

    Mono<GrantResult> ownShareGrants(Authentication authentication, Container container);

    Mono<List<Summary>> trashed(Authentication authentication, Scope scope, PageQuery page);

    Mono<Notices> notices(Authentication authentication, Target target, Long after);

    Mono<Status> projectionStatus(Authentication authentication, Scope scope, boolean indexAvailable);

    Mono<Viewer> session(Authentication authentication);
    Mono<Detail> get(Authentication authentication, Target target);
    Mono<Detail> locate(Authentication authentication, String articleId);
    Mono<Folder> folder(Authentication authentication, Scope scope, String folderId);
    Mono<FolderContents> folders(Authentication authentication, Scope scope, String parentId, PageQuery page, boolean trashed);
    Mono<Position> position(Authentication authentication, Target target);
    Mono<Tags> tags(Authentication authentication, Target target);
    Mono<FolderOptions> folderOptions(Authentication authentication, Scope scope, String cursor, boolean creating);
    Mono<CollectionView> collection(Authentication authentication, Container target);
    Mono<PageResult<CollectionView>> collections(Authentication authentication, Scope scope, PageQuery page, boolean trashed);
    Mono<MemberPage> collectionMembers(Authentication authentication, Container target, PageQuery page);
    Mono<Map<String, String>> collectionMemberTitles(Authentication authentication, Container target, PageQuery page);
    Mono<List<Discussion>> threads(Authentication authentication, Target target, PageQuery page, String selectedThreadId);
    Mono<List<Comment>> replies(Authentication authentication, Target target, PageQuery page, String threadId);
    Mono<List<HistoryEntry>> history(Authentication authentication, Target target, Long before);
    Mono<Revision> revision(Authentication authentication, Target target, long number);
    Mono<Draft> draft(Authentication authentication, Target target, String id);
    Mono<List<DraftSummary>> drafts(Authentication authentication, Target target);
    Mono<CommandReceipt<?>> receipt(Authentication authentication, Scope scope, String type, String operationKey);
    Mono<Personal> personal(Authentication authentication, Target target);
    Mono<AttachmentDownload> attachmentDownload(Authentication authentication, Scope scope, String id, String articleId,
                                                Long revision, String draftId);
    Mono<Binary> exportMarkdownBatch(Authentication authentication, Scope scope, List<ExportSelection> items);
    Mono<Export> exportStatus(Authentication authentication, Scope scope, String id);
    Mono<Binary> exportDownload(Authentication authentication, Scope scope, String id);
    Mono<Preview> deliveryPreview(Authentication authentication, Container source, DeliveryKind kind, DeliveryMode mode,
                                  Instant expiresAt, List<ItemSelection> selection);
    Mono<List<DeliveryOption>> deliveryOptions(Authentication authentication, Container source, DeliveryKind kind);
    Mono<List<Delivery>> deliveries(Authentication authentication, Container source, DeliveryKind kind);
    Mono<PolicyView> deliveryPolicy(Authentication authentication, Scope scope);
    Mono<ArticleCanvas.Detail> canvasDetail(Authentication authentication, ArticleCanvas.Location location);
    Mono<ArticleCanvas.Preview> canvasPreview(Authentication authentication, ArticleCanvas.Location location, String canvasId,
                                               String versionId, int page, String size);
    Mono<Binary> canvasSource(Authentication authentication, ArticleCanvas.Location location, String canvasId, String versionId, boolean nativeFormat);
    Mono<Binary> canvasAsset(Authentication authentication, ArticleCanvas.Location location, String canvasId, String versionId, String fileId);
    Mono<CommandReceipt<?>> canvasReceipt(Authentication authentication, Scope scope, String type, String operationKey);

    /**
     * 授权后的附件元数据和按起始字节、长度读取的数据流。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 16:24 ✾
     */
    record AttachmentDownload(String name, String mediaType, long size, BiFunction<Long, Long, Flux<byte[]>> bytes) {}

    /**
     * 修订元数据和当前可展示的作者名称。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 08:04 ✾
     */
    record HistoryEntry(RevisionSummary revision, String authorName) {}

    /**
     * 当前写作会话的稳定主体与登录名。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 08:17 ✾
     */
    record Viewer(String subjectId, String loginName) {}
}
