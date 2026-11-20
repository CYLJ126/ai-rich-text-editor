package com.arte.article.spi;

import com.arte.article.application.ArticleSharingService.Selection;
import com.arte.article.application.ArticleAttachmentService.ClipboardAttachments;
import com.arte.article.contract.ArticleOrganization.Exclusion;
import com.arte.article.contract.ArticleOrganization.Recipient;
import com.arte.article.contract.ArticleOrganization.RuleResult;
import com.arte.article.contract.ArticleOrganization.ShareMode;
import com.arte.article.application.ArticleOrganizationService.MoveItem;
import com.arte.article.application.ArticleOrganizationService.CopyArticle;
import com.arte.article.application.ArticleCollaborationService.TrashItem;
import com.arte.article.contract.ArticleContracts.Create;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.Save;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleContracts.SyncDraft;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleCollaboration.Anchor;
import com.arte.article.contract.ArticleCollaboration.Comment;
import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleCollaboration.Export;
import com.arte.article.contract.ArticleCollaboration.ExportFormat;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleCollaboration.DeliveryMode;
import com.arte.article.contract.ArticleCollaboration.ItemSelection;
import com.arte.article.application.ArticleFileExchangeService.ImportPreview;
import com.arte.article.application.ArticleFileExchangeService.BatchImportPreview;
import com.arte.article.contract.ArticleCollaboration.ImportBatch;
import com.arte.article.application.ArticleDeliveryService.Issued;
import com.arte.article.contract.ArticleCollaboration.Lifecycle;
import com.arte.article.contract.ArticleCollaboration.LifecycleBatch;
import com.arte.article.contract.ArticleCollaboration.ThreadView;
import com.arte.article.contract.ArticleSearch.Rebuild;
import com.arte.article.contract.ArticleOrganization.Personal;
import com.arte.article.contract.ArticleOrganization.Position;
import com.arte.article.contract.ArticleOrganization.Positions;
import com.arte.article.contract.ArticleOrganization.Tags;
import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.article.contract.ArticleOrganization.Restriction;
import com.arte.article.contract.ArticleOrganization.RestrictionMode;
import com.arte.article.contract.ArticleOrganization.DropPlacement;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleRemoteImages.Image;
import com.arte.article.spi.ArticleDeliveryPolicy.LinkRules;
import com.arte.article.spi.ArticleDeliveryPolicy.Rule;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.access.ResourceAccessCommands.GrantResource;
import com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility;
import com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.collection.CollectionMemberChange;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 在响应式事务中写入正式文章修订和私有草稿。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:46 ✾
 */
public interface ArticleRevisionCommands {
    Mono<ArticleEditPlan.Preview> previewEditPlan(Authentication authentication, ArticleEditPlan plan);

    Mono<CommandReceipt<ArticleEditPlan.Applied>> applyEditPlan(Authentication authentication, CommandMeta meta,
                                                               ArticleEditPlan plan, String confirmationDigest);

    Mono<BatchImportPreview> previewMarkdownArchive(Authentication authentication, Scope scope, byte[] bytes);

    Mono<CommandReceipt<ImportBatch>> importMarkdownArchive(Authentication authentication, CommandMeta meta, Scope scope,
                                                             byte[] bytes, String digest);

    Mono<ImportPreview> previewImport(Authentication authentication, Scope scope, ExportFormat format, byte[] bytes);

    Mono<CommandReceipt<SaveReceipt>> importArticle(Authentication authentication, CommandMeta meta, Scope scope, ExportFormat format,
                                                     byte[] bytes, String digest, String title, String folder, String sharingConfirmation);

    Mono<CommandReceipt<SaveReceipt>> copyPublication(Authentication authentication, CommandMeta meta, Scope destination,
                                                       String publicationId, long generation, String articleId);

    Mono<Issued> createDelivery(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind, DeliveryMode mode,
                                Instant expiresAt, String label, List<ItemSelection> selection, boolean allowCopy);

    Mono<Issued> updateDelivery(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind, String id,
                                long expected, DeliveryMode mode, List<ItemSelection> selection, String itemId);

    Mono<Issued> changeDeliverySettings(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind, String id,
                                        long expected, String operation, DeliveryMode mode, List<ItemSelection> selection,
                                        String itemId, Boolean allowCopy);

    Mono<Issued> revokeDelivery(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind, String id,
                                long expected, boolean singleItem, DeliveryMode mode, List<ItemSelection> selection, String itemId);

    Mono<CommandReceipt<Export>> createExport(Authentication authentication, CommandMeta meta, Target target,
                                               long revision, ExportFormat format);

    Mono<CommandReceipt<Rule>> changeDeliveryPolicy(Authentication authentication, CommandMeta meta, Scope scope, boolean tenant,
                                                   long expectedVersion, boolean publication, boolean follow, LinkRules links, Set<String> hosts);

    Mono<Set<String>> remoteImageHosts(Authentication authentication, Scope scope);

    Mono<CommandReceipt<Attachment>> importRemoteImage(Authentication authentication, CommandMeta meta, Scope scope, String url, Image image);

    Mono<ClipboardAttachments> copyAttachmentsForPaste(Authentication authentication, CommandMeta meta, Scope source,
                                                      Target target, List<String> attachmentIds);

    Mono<CommandReceipt<Attachment>> createAttachmentTicket(Authentication authentication, CommandMeta meta, Scope scope,
                                                           String name, String mediaType, long size, String digest);

    Mono<CommandReceipt<Attachment>> completeAttachment(Authentication authentication, CommandMeta meta, Scope scope, String id,
                                                       InputStream body, long declaredSize);

    Mono<CommandReceipt<Attachment>> retireAttachment(Authentication authentication, CommandMeta meta, Scope scope, String id, long expectedVersion);

    Mono<CommandReceipt<SaveReceipt>> create(Authentication authentication, Create command);

    Mono<CommandReceipt<SaveReceipt>> copyArticle(Authentication authentication, CommandMeta meta, Target source, long revision,
                                                   String folderId, String title, String sharingConfirmation);

    Mono<CommandReceipt<Restriction>> restrict(Authentication authentication, CommandMeta meta, Target target, RestrictionMode mode,
                                                List<String> subjects, long expected, long expectedAcl);

    Mono<CommandReceipt<GrantResult>> grantShare(Authentication authentication, GrantResource command);

    Mono<CommandReceipt<Void>> revokeShare(Authentication authentication, RevokeGrant command, boolean own);

    Mono<CommandReceipt<AccessView>> changeShareVisibility(Authentication authentication, ChangeVisibility command);

    Mono<CommandReceipt<RuleResult>> createSharingRule(Authentication authentication, CommandMeta meta, Container container, Recipient recipient,
                                                       ShareMode mode, Instant expiresAt, long expectedContainer, List<Selection> selection,
                                                       List<Exclusion> exclusions);

    Mono<CommandReceipt<RuleResult>> updateSharingRule(Authentication authentication, CommandMeta meta, Container container, String id,
                                                       long expectedVersion, ShareMode mode, List<Exclusion> exclusions);

    Mono<CommandReceipt<RuleResult>> retrySharingRule(Authentication authentication, CommandMeta meta, Container container, String id,
                                                      long expectedVersion, String articleId);

    Mono<CommandReceipt<Folder>> createFolder(Authentication authentication, CommandMeta meta, Scope scope, String name, String parentId, long rank);

    Mono<CommandReceipt<Folder>> copyFolder(Authentication authentication, CommandMeta meta, Scope scope, String folderId,
                                           long expected, String parentId, String name, List<CopyArticle> selected);

    Mono<CommandReceipt<Folder>> changeFolder(Authentication authentication, CommandMeta meta, Scope scope, String folderId, long expected,
                                               String operation, String name, String parentId, Long rank, DropPlacement placement);

    Mono<CommandReceipt<Position>> changePosition(Authentication authentication, CommandMeta meta, Target target, long articleVersion,
                                                  long positionVersion, String folder, long rank, boolean reorder, String confirmation, DropPlacement placement);

    Mono<CommandReceipt<Positions>> moveArticles(Authentication authentication, CommandMeta meta, Scope scope,
                                                List<MoveItem> items, String folder, String confirmation);

    Mono<CommandReceipt<Tags>> setTags(Authentication authentication, CommandMeta meta, Target target, long expected, List<String> names);

    Mono<CommandReceipt<CollectionView>> createCollection(Authentication authentication, CommandMeta meta, Scope scope,
                                                           String name, String description, String cover);

    Mono<CommandReceipt<CollectionView>> copyCollection(Authentication authentication, CommandMeta meta, Container source, long version,
                                                         long membershipVersion, String name, String description, String cover, List<String> selection);

    Mono<CommandReceipt<CollectionView>> updateCollection(Authentication authentication, CommandMeta meta, Container target,
                                                           long expected, String name, String description, String cover, String operation);

    Mono<CommandReceipt<ResourceCollection>> changeCollectionMembers(Authentication authentication, CollectionMemberChange change,
                                                                      String sharingConfirmation);

    Mono<CommandReceipt<Checkpoint>> checkpoint(Authentication authentication, CommandMeta meta, Target target, long revisionNo, String name);

    Mono<CommandReceipt<SaveReceipt>> save(Authentication authentication, Save command);

    Mono<CommandReceipt<SaveReceipt>> updateMetadata(Authentication authentication, CommandMeta meta, Target target, long expected, String title, Metadata metadata);

    Mono<CommandReceipt<SaveReceipt>> restore(Authentication authentication, CommandMeta meta, Target target, long expected, long sourceRevision);

    Mono<CommandReceipt<Personal>> updatePersonal(Authentication authentication, CommandMeta meta, Target target, Boolean favorite);

    Mono<CommandReceipt<ThreadView>> createThread(Authentication authentication, CommandMeta meta, Target target, Anchor anchor, String body);

    Mono<CommandReceipt<Comment>> replyToThread(Authentication authentication, CommandMeta meta, Target target, String threadId,
                                                long expected, String body);

    Mono<CommandReceipt<Comment>> editComment(Authentication authentication, CommandMeta meta, Target target, String threadId,
                                              String commentId, long expected, String body, boolean delete);

    Mono<CommandReceipt<ThreadView>> changeThread(Authentication authentication, CommandMeta meta, Target target, String threadId,
                                                 long expected, String operation, Anchor anchor);

    Mono<CommandReceipt<LifecycleBatch>> trashArticles(Authentication authentication, CommandMeta meta, Scope scope, List<TrashItem> items);

    Mono<CommandReceipt<Lifecycle>> restoreArticle(Authentication authentication, CommandMeta meta, Target target, long expected, String folderId);

    Mono<CommandReceipt<Rebuild>> manageProjection(Authentication authentication, CommandMeta meta, Scope scope, String action,
                                                  long expected, boolean indexAvailable);

    Mono<CommandReceipt<DraftReceipt>> createDraft(Authentication authentication, CommandMeta meta, Target target, String editorInstance,
                                                  long baseVersion, long baseRevision, DocumentInput document);

    Mono<CommandReceipt<DraftReceipt>> syncDraft(Authentication authentication, SyncDraft command);

    Mono<CommandReceipt<DraftReceipt>> discardDraft(Authentication authentication, CommandMeta meta, Target target, String draftId, long expected);

    Mono<CommandReceipt<SaveReceipt>> commitDraft(Authentication authentication, CommandMeta meta, Target target, String draftId,
                                                 long expectedDraftRevision, long expectedArticleVersion);

    Mono<Void> validateCanvasSource(Authentication authentication, Target target, ArticleCanvas.Branch branch, ArticleCanvas.Source source);

    Mono<Void> putCanvasPreview(Authentication authentication, ArticleCanvas.Location location, String canvasId, String versionId,
                                int page, String size, byte[] supplied);

    Mono<CommandReceipt<ArticleCanvas.DraftReceipt>> saveCanvasDraft(Authentication authentication, CommandMeta meta, ArticleCanvas.SaveDraft input);

    Mono<CommandReceipt<ArticleCanvas.CommitReceipt>> commitCanvas(Authentication authentication, CommandMeta meta, ArticleCanvas.Commit input);

    Mono<CommandReceipt<ArticleCanvas.CommitReceipt>> copyCanvas(Authentication authentication, CommandMeta meta, ArticleCanvas.Copy input);
}
