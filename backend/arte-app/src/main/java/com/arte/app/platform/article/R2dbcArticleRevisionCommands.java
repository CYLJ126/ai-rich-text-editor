package com.arte.app.platform.article;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.article.application.ArticleAnchors;
import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.application.ArticleAttachmentService.ClipboardAttachment;
import com.arte.article.application.ArticleAttachmentService.ClipboardAttachments;
import com.arte.article.application.ArticleDeliveryService;
import com.arte.article.application.ArticleDeliveryService.DeliveryOption;
import com.arte.article.application.ArticleDeliveryService.Issued;
import com.arte.article.application.ArticleDeliveryService.PolicyView;
import com.arte.article.application.ArticleDeliveryService.Preview;
import com.arte.article.application.ArticleFileExchangeService;
import com.arte.article.application.ArticleFileExchangeService.BatchImportPreview;
import com.arte.article.application.ArticleMarkdownArchive;
import com.arte.article.application.ArticleUploadFile;
import com.arte.article.application.ArticleCanvasDocument;
import com.arte.article.application.ArticleCollaborationService;
import com.arte.article.application.ArticleCollaborationService.TrashItem;
import com.arte.article.application.ArticleCanvasService;
import com.arte.article.application.ArticleCatalogOrder;
import com.arte.article.application.ArticleWhiteboardSource;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.application.ArticleOrganizationService;
import com.arte.article.application.ArticleOrganizationService.CopyArticle;
import com.arte.article.application.ArticleSharingService.JoinPreview;
import com.arte.article.application.ArticleSharingService.RuleStatus;
import com.arte.article.application.ArticleSharingService.Selection;
import com.arte.article.application.ArticleSharingService;
import com.arte.article.application.ArticleOrganizationService.MoveItem;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleCanvas;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleCollaboration.Anchor;
import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleCollaboration.Comment;
import com.arte.article.contract.ArticleCollaboration.DeliveredArticle;
import com.arte.article.contract.ArticleCollaboration.DeliveredItemStatus;
import com.arte.article.contract.ArticleCollaboration.Delivery;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleCollaboration.DeliveryMode;
import com.arte.article.contract.ArticleCollaboration.Export;
import com.arte.article.contract.ArticleCollaboration.ExportFormat;
import com.arte.article.contract.ArticleCollaboration.ItemSelection;
import com.arte.article.contract.ArticleCollaboration.ImportBatch;
import com.arte.article.contract.ArticleCollaboration.ImportedArticle;
import com.arte.article.application.ArticleFileExchangeService.ImportPreview;
import com.arte.article.contract.ArticleCollaboration.Lifecycle;
import com.arte.article.contract.ArticleCollaboration.LifecycleBatch;
import com.arte.article.contract.ArticleCollaboration.ThreadView;
import com.arte.article.contract.ArticleContracts.Create;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.Save;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleContracts.SyncDraft;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Rebuild;
import com.arte.article.contract.ArticleGovernance.NoticeKind;
import com.arte.article.contract.ArticleGovernance.Profile;
import com.arte.article.contract.ArticleGovernance.WorkspaceTerms;
import com.arte.article.contract.ArticleOrganization.Personal;
import com.arte.article.contract.ArticleOrganization.Position;
import com.arte.article.contract.ArticleOrganization.Positions;
import com.arte.article.contract.ArticleOrganization.Restriction;
import com.arte.article.contract.ArticleOrganization.RestrictionMode;
import com.arte.article.contract.ArticleOrganization.ShareRule;
import com.arte.article.contract.ArticleOrganization.SharePreview;
import com.arte.article.contract.ArticleOrganization.ShareItem;
import com.arte.article.contract.ArticleOrganization.Recipient;
import com.arte.article.contract.ArticleOrganization.RecipientKind;
import com.arte.article.contract.ArticleOrganization.Exclusion;
import com.arte.article.contract.ArticleOrganization.RuleResult;
import com.arte.article.contract.ArticleOrganization.ShareMode;
import com.arte.article.contract.ArticleOrganization.Tags;
import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.article.contract.ArticleOrganization.DropPlacement;
import com.arte.article.contract.ArticleOrganization.CollectionView;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.infrastructure.ArticleCanvasStore;
import com.arte.article.contract.ArticleRevisionCommitted;
import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleDeliveryStore.Candidate;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleAttachmentStore.Content;
import com.arte.article.infrastructure.ArticleRemoteImages.Image;
import com.arte.article.infrastructure.ArticleJdbcStore.MetadataSnapshot;
import com.arte.article.infrastructure.ArticleOrganizationStore.CatalogRank;
import com.arte.article.infrastructure.ArticleSharingStore;
import com.arte.article.infrastructure.ArticleSharingStore.Job;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleDeliveryPolicy.EffectiveRules;
import com.arte.article.spi.ArticleDeliveryPolicy.LinkRules;
import com.arte.article.spi.ArticleDeliveryPolicy.Rule;
import com.arte.article.spi.ArticleWritingQueries.AttachmentDownload;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.access.DefaultResourceAccessService;
import com.arte.core.application.access.DefaultActionRegistry;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.collection.CollectionMemberOperation;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantStateEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.enums.workspace.MembershipStateEnum;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.WorkspaceStateEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.AccessRequest;
import com.arte.core.pojo.access.AccessDecision;
import com.arte.core.pojo.access.GrantTarget;
import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.ResourceAccessCommands.GrantResource;
import com.arte.core.pojo.access.ResourceAccessCommands.ChangeVisibility;
import com.arte.core.pojo.access.ResourceAccessCommands.RevokeGrant;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceAccessViews.AccessView;
import com.arte.core.pojo.access.ResourceAccessViews.GrantResult;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.collection.CollectionMemberChange;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import com.arte.core.utils.platform.PlatformChecks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.arte.article.contract.ArticleErrorCode.ACCESS_DENIED;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.CAPABILITY_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.DELIVERY_POLICY_EXCEEDS_TENANT;
import static com.arte.article.contract.ArticleErrorCode.TENANT_DELIVERY_POLICY_REQUIRED;
import static com.arte.article.contract.ArticleErrorCode.REMOTE_IMAGE_ATTACHMENT_DENIED;
import static com.arte.article.contract.ArticleErrorCode.REMOTE_IMAGE_EGRESS_DENIED;
import static com.arte.article.contract.ArticleErrorCode.REMOTE_IMAGE_HOST_DENIED;
import static com.arte.article.contract.ArticleErrorCode.ATTACHMENT_UPLOAD_MISMATCH;
import static com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT;
import static com.arte.article.contract.ArticleErrorCode.DRAFT_CONFLICT;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;
import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.REVIEW_REQUIRED;
import static com.arte.article.contract.ArticleErrorCode.PROPAGATION_DENIED;
import static com.arte.article.contract.ArticleOrganization.RESTRICTION_RESULT;
import static com.arte.article.contract.ArticleCollaboration.ATTACHMENT_RESULT;
import static com.arte.article.contract.ArticleCollaboration.EXPORT_RESULT;
import static com.arte.article.contract.ArticleCollaboration.IMPORT_BATCH_RESULT;
import static com.arte.article.contract.ArticleCollaboration.DELIVERY_RESULT;
import static com.arte.article.contract.ArticleCollaboration.POLICY_RESULT;
import static com.arte.article.contract.ArticleOrganization.RULE_RESULT;
import static com.arte.article.contract.ArticleErrorCode.STALE_ANCHOR;
import static com.arte.article.contract.ArticleErrorCode.SOURCE_CHANGED;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.contract.ArticleCollaboration.COMMENT_RESULT;
import static com.arte.article.contract.ArticleCollaboration.THREAD_RESULT;
import static com.arte.article.contract.ArticleCollaboration.TRASH_BATCH_RESULT;
import static com.arte.article.contract.ArticleCollaboration.TRASH_RESULT;
import static com.arte.article.contract.ArticleSearch.REBUILD_RESULT;
import static com.arte.article.contract.ArticleOrganization.PERSONAL_RESULT;
import static com.arte.article.contract.ArticleOrganization.POSITION_RESULT;
import static com.arte.article.contract.ArticleOrganization.POSITIONS_RESULT;
import static com.arte.article.contract.ArticleOrganization.TAGS_RESULT;
import static com.arte.article.contract.ArticleOrganization.FOLDER_RESULT;
import static com.arte.article.contract.ArticleOrganization.MAX_FOLDER_DEPTH;
import static com.arte.article.contract.ArticleOrganization.COLLECTION_RESULT;
import static com.arte.article.application.ArticleCollectionService.COLLECTION_VIEW_RESULT;
import static com.arte.article.contract.ArticleWriting.CHECKPOINT_RESULT_SCHEMA;
import static com.arte.article.contract.ArticleWriting.DRAFT_RESULT_SCHEMA;
import static com.arte.article.contract.ArticleWriting.SAVE_RESULT_SCHEMA;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_COMMENT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_DELETE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EGRESS;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_EXPORT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_CREATE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_READ;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_PUBLISH;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_WITHDRAW;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_LINK_CREATE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_LINK_REVOKE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_CREATE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_ATTACH;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_DELETE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_ATTACHMENT_READ;
import static com.arte.core.constant.platform.PlatformActions.TENANT_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_SHARE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_RESTORE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_DELETE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_EDIT;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_CREATE;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_READ;
import static com.arte.core.constant.platform.PlatformActions.ARTICLE_FOLDER_RESTORE;
import static com.arte.core.constant.platform.PlatformActions.COLLECTION_DELETE;
import static com.arte.core.constant.platform.PlatformActions.COLLECTION_EDIT;
import static com.arte.core.constant.platform.PlatformActions.COLLECTION_READ;
import static com.arte.core.constant.platform.PlatformActions.COLLECTION_RESTORE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_RESOURCE_GOVERN;
import static com.arte.core.constant.platform.PlatformActions.RESOURCE_ACCESS_MANAGE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_ATTACHMENT;
import static com.arte.core.constant.platform.PlatformResourceTypes.ARTICLE_FOLDER;
import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 在同一 R2DBC 事务中校验文章读写权限并写入修订检查点、审计和幂等回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:46 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
public final class R2dbcArticleRevisionCommands implements ArticleRevisionCommands {
    private static final Logger LOG = LoggerFactory.getLogger(R2dbcArticleRevisionCommands.class);
    private static final DefaultActionRegistry ACTIONS = DefaultActionRegistry.standard();
    private static final String TRASH_ARTICLES = "article:trash";
    private static final String RESTORE_ARTICLE = "article:restore";
    private static final String CHECKPOINT = "article:revision:checkpoint";
    private static final String DELIVERY_POLICY = "article:delivery:policy";
    private static final String REMOTE_IMAGE = "article:attachment:remote";
    private static final int FOLDER_CHILD_BATCH = 100;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcArticleWriteAccess access;
    private final R2dbcResourceAcl resourceAcl;
    private final R2dbcArticleRevisionBindings bindings;
    private final R2dbcArticleRevisionProjections projections;
    private final R2dbcArticleContainerSharing sharing;
    private final ArticleDocumentCodec codec;
    private final PublicOutboxStore outbox;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;
    private final boolean canvasEnabled;
    private final boolean handwritingEnabled;
    private final boolean attachmentsEnabled;
    private final boolean organizationEnabled;
    private final ObjectProvider<ArticlePrivateObjectStore> attachmentObjects;
    private final R2dbcArticleAttachmentDownload attachmentDownload;
    private final R2dbcArticleDeliveryPolicies deliveryPolicies;
    private final boolean governanceEnabled;
    private final R2dbcArticleCanvasWriteStore canvasStore;
    private final R2dbcWhiteboardAssets whiteboardAssets;

    public R2dbcArticleRevisionCommands(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, PlatformJson json, PlatformIdGenerator ids, PublicOutboxStore outbox,
                                       ArticleDocumentCodec codec, @Qualifier("platformWorkspaceClock") Clock clock,
                                       @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled,
                                       @Value("${arte.article.collaboration.enabled:false}") boolean collaborationEnabled,
                                       @Value("${arte.article.search.enabled:false}") boolean searchEnabled,
                                       @Value("${arte.article.search.elasticsearch.enabled:false}") boolean elasticsearchEnabled,
                                       @Value("${arte.article.canvas.enabled:false}") boolean canvasEnabled,
                                       @Value("${arte.article.canvas.handwriting.enabled:false}") boolean handwritingEnabled,
                                       @Value("${arte.article.governance.enabled:false}") boolean governanceEnabled,
                                       ObjectProvider<ArticlePrivateObjectStore> objects) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.access = new R2dbcArticleWriteAccess(database, new R2dbcWorkspaceAccessStore(database, transactions, json, clock), json, clock,
                organizationEnabled);
        this.resourceAcl = new R2dbcResourceAcl(database, json, clock);
        this.bindings = new R2dbcArticleRevisionBindings(database, access, collaborationEnabled);
        this.projections = new R2dbcArticleRevisionProjections(database, searchEnabled, searchEnabled && elasticsearchEnabled, collaborationEnabled);
        this.sharing = new R2dbcArticleContainerSharing(database, ids, clock, organizationEnabled);
        this.outbox = outbox;
        this.codec = codec;
        this.json = json;
        this.ids = ids;
        this.clock = clock;
        this.canvasEnabled = canvasEnabled;
        this.handwritingEnabled = canvasEnabled && handwritingEnabled && collaborationEnabled;
        this.attachmentsEnabled = collaborationEnabled;
        this.organizationEnabled = organizationEnabled;
        this.attachmentObjects = objects;
        this.attachmentDownload = new R2dbcArticleAttachmentDownload(database, transactions, objects);
        this.deliveryPolicies = new R2dbcArticleDeliveryPolicies(database);
        this.governanceEnabled = governanceEnabled;
        this.canvasStore = new R2dbcArticleCanvasWriteStore(database, json);
        this.whiteboardAssets = new R2dbcWhiteboardAssets(database, access, objects);
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> create(Authentication authentication, Create input) {
        var content = codec.validate(input.document());
        var actor = identities.requireCurrentActor(authentication);
        var scope = input.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        var meta = input.meta();
        String digest = DefaultCommandExecutor.digest(input.sharingConfirmation() == null
                ? Arrays.asList(input.folderId(), input.title(), content.digest())
                : Arrays.asList(input.folderId(), input.title(), content.digest(), input.sharingConfirmation()));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, "article:create", meta.operationKey());
            return access.requireCreate(principal, scope, input.folderId()).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(saved -> {
                        var receipt = savedSave(saved, digest, meta);
                        return access.requireRead(principal, new Target(scope, receipt.articleId()), snapshot).then(replayed(saved, receipt));
                    })
                    .switchIfEmpty(Mono.defer(() -> sharing.confirm(scope, ARTICLE_FOLDER, input.folderId(), principal.subjectId(), input.sharingConfirmation())
                            .flatMap(rules -> applyCreate(input, content, identity, digest, principal, snapshot, rules)))));
        }));
    }

    private Mono<CommandReceipt<SaveReceipt>> applyCreate(Create input, Document content, CommandIdentity identity, String digest,
                                                          Principal principal, WorkspaceSnapshot snapshot, List<R2dbcArticleContainerSharing.Rule> rules) {
        var meta = input.meta();
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var target = new Target(input.scope(), ids.nextId());
        String subject = principal.subjectId();
        Instant now = PlatformTimes.businessNow(clock);
        var metadata = new Metadata("", null);
        var first = new RevisionChange(input.title(), metadata, content, "CREATE", null);
        return insertArticle(target, input.title(), input.folderId(), subject, now, meta)
                .then(insertRevision(target, first, 1, subject, now, meta))
                .then(projections.search(target, 1, now))
                .then(Mono.defer(() -> registerCreated(target, ARTICLE, 1, principal, snapshot, new CommandMeta(operation, meta.traceId()))))
                .then(sharing.addedToFolder(target, input.folderId(), subject, rules))
                .then(bindings.bind(principal, snapshot, target, content, metadata, 1, 0, null))
                .then(emitRevision(target, subject, "article:create", operation, 1, 1, now, meta))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, SAVE_RESULT_SCHEMA,
                        new SaveReceipt(target.articleId(), 1, 1, content.digest(), false), 1)));
    }

    private Mono<Void> insertArticle(Target target, String title, String folderId, String subject, Instant now, CommandMeta meta) {
        var insert = scoped(target, """
                INSERT INTO arte_article_document (id, tenant_id, workspace_id, state, title, author_display, current_revision, version,
                    created_by, updated_by, created_at, updated_at)
                VALUES (:article, :tenant, :space, 'ACTIVE', :title, :subject, 1, 1, :subject, :subject, :now, :now)
                """).bind("title", title).bind("subject", subject).bind("now", now);
        var createLocation = scoped(target, """
                INSERT INTO arte_article_location (tenant_id, workspace_id, article_id, folder_id, sort_rank, version, updated_at)
                VALUES (:tenant, :space, :article, :folder, 0, 0, :now)
                """).bind("now", now);
        createLocation = folderId == null ? createLocation.bindNull("folder", String.class) : createLocation.bind("folder", folderId);
        return written(insert, meta).then(written(createLocation, meta));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> copyArticle(Authentication authentication, CommandMeta meta, Target source, long sourceRevision,
                                                        String folderId, String title, String confirmation) {
        ArticleContracts.version(sourceRevision);
        if (title != null && title.length() > 500) return Mono.error(new IllegalArgumentException("title too long"));
        var scope = source.scope();
        String digest = DefaultCommandExecutor.digest(Arrays.asList(source.articleId(), Long.toString(sourceRevision), folderId, title, confirmation));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:copy", meta.operationKey());
            var actions = governanceEnabled ? List.of(ARTICLE_READ, ARTICLE_EXPORT) : List.of(ARTICLE_READ);
            return access.requireActions(principal, source, actions).then(access.requireCreate(principal, scope, folderId))
                    .flatMap(snapshot -> receipts.findCurrent(identity).flatMap(saved -> {
                        var receipt = savedSave(saved, digest, meta);
                        return access.requireRead(principal, new Target(scope, receipt.articleId()), snapshot).then(replayed(saved, receipt));
                    }).switchIfEmpty(Mono.defer(() -> sharing.confirm(scope, ARTICLE_FOLDER, folderId, principal.subjectId(), confirmation)
                            .flatMap(rules -> revision(source, sourceRevision).flatMap(original -> requirePropagation(source)
                                    .then(Mono.defer(() -> copyArticle(source, sourceRevision, folderId, title, original, principal,
                                            snapshot, rules, identity, digest, meta))))))));
        }));
    }

    private Mono<Void> requirePropagation(Target source) {
        if (!governanceEnabled) return Mono.empty();
        return scoped(source, """
                        SELECT access_restriction_mode FROM arte_article_document
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                        """).mapValue(String.class).one().filter("UNRESTRICTED"::equals)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(PROPAGATION_DENIED))).then();
    }

    private Mono<CommandReceipt<SaveReceipt>> copyArticle(Target source, long sourceRevision, String folderId, String title,
                                                         Revision original, Principal principal, WorkspaceSnapshot snapshot,
                                                         List<R2dbcArticleContainerSharing.Rule> rules, CommandIdentity identity,
                                                         String digest, CommandMeta meta) {
        var content = codec.copy(new DocumentInput(original.content().schemaVersion(), original.content().json()));
        String chosenTitle = title == null ? original.snapshot().title() : title;
        var metadata = original.snapshot().metadata();
        var first = new RevisionChange(chosenTitle, metadata, content, "COPY", sourceRevision, source.articleId());
        var target = new Target(source.scope(), ids.nextId());
        String subject = principal.subjectId();
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        boolean attachmentExport = !governanceEnabled && attachmentsEnabled
                && (metadata.coverAttachmentId() != null || !ArticleAttachmentService.locatedReferences(content.json()).isEmpty());
        var export = attachmentExport ? access.requireActions(principal, source, List.of(ARTICLE_EXPORT)).then() : Mono.<Void>empty();
        return export.then(insertArticle(target, chosenTitle, folderId, subject, accepted, meta))
                .then(insertRevision(target, first, 1, subject, accepted, meta))
                .then(projections.search(target, 1, accepted))
                .then(Mono.defer(() -> registerCreated(target, ARTICLE, 1, principal, snapshot, new CommandMeta(operation, meta.traceId()))))
                .then(bindings.bindCopy(principal, snapshot, target, content, metadata, source, sourceRevision))
                .then(sharing.addedToFolder(target, folderId, subject, rules))
                .then(Mono.defer(() -> governanceEnabled
                        ? recordCopyDecision(target, null, source, sourceRevision, original.content().digest(), subject) : Mono.empty()))
                .then(Mono.defer(() -> outbox.append(new ArticleRevisionCommitted(target.scope(), target.articleId(), 1, 1)
                        .toPublicEvent(ids.nextId(), accepted))))
                .then(Mono.defer(() -> audit(target, subject, "article:copied", operation, target.articleId(), accepted, meta)))
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), "article:copied", 1, 1, accepted,
                        Map.of("resourceId", target.articleId())))))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, SAVE_RESULT_SCHEMA,
                        new SaveReceipt(target.articleId(), 1, 1, content.digest(), false), 1)));
    }

    Mono<Void> recordCopyDecision(Target target, String template, Target source, long revision, String digest, String subject) {
        var insert = database.sql("""
                        INSERT INTO arte_article_copy_decision (article_id, template_id, source_id, revision_no, source_digest,
                            decision, audience, approved_by, approved_at)
                        VALUES (:article, :template, :source, :revision, :digest, 'COPY_APPROVED', 'TARGET_ACL', :actor, :approved)
                        """).bind("article", target.articleId()).bind("source", source.articleId()).bind("revision", revision)
                .bind("digest", digest).bind("actor", subject).bind("approved", PlatformTimes.businessNow(clock));
        return (template == null ? insert.bindNull("template", String.class) : insert.bind("template", template)).then();
    }

    private Mono<Void> registerCreated(Target target, ResourceType type, long resourceVersion, Principal actor,
                                       WorkspaceSnapshot snapshot, CommandMeta meta) {
        return registerCreated(target, type, resourceVersion, "ACTIVE", actor, snapshot, meta);
    }

    private Mono<Void> registerCreated(Target target, ResourceType type, long resourceVersion, String state, Principal actor,
                                       WorkspaceSnapshot snapshot, CommandMeta meta) {
        var scope = target.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        var resource = new ResourceRef(scope.tenantId(), type, target.articleId());
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, scope.tenantId(), scope.workspaceId());
        var acl = new ResourceAccess(resource, ownership, ResourceVisibilityEnum.EXPLICIT, 0);
        var identity = new CommandIdentity(actor.subjectId(), range, "resource:register", meta.operationKey());
        String digest = DefaultCommandExecutor.digest(List.of(scope.tenantId(), scope.workspaceId(), type.value(), target.articleId(),
                Long.toString(resourceVersion), actor.subjectId(), state));
        String operation = ids.nextId();
        Instant accepted = PlatformTimes.businessNow(clock);
        String key = PlatformJson.resourceKey(resource);
        var insert = scoped(target, """
                INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                VALUES (:key, :tenant, :space, :kind, :article, :payload, 0)
                """).bind("key", key).bind("kind", type.value()).bind("payload", json.write(acl));
        var recipient = new GrantTarget.Subject(actor.subjectId(), range, snapshot.member().generation());
        return written(insert, meta)
                .thenMany(Flux.fromIterable(DefaultResourceAccessService.initialActions(type)).concatMap(action -> {
                    var grant = new ResourceGrant(ids.nextId(), resource, recipient, action, GrantStateEnum.ACTIVE,
                            null, GrantSourceEnum.CREATION, operation, actor.subjectId(), PlatformTimes.businessNow(clock), 0);
                    return written(database.sql("""
                            INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                            VALUES (:id, :key, :source, :payload, 0)
                            """).bind("id", grant.id()).bind("key", key).bind("source", PlatformJson.resourceGrantSourceKey(grant))
                            .bind("payload", json.write(grant)), meta);
                })).then(Mono.defer(() -> bumpWorkspaceAccess(snapshot, meta))).then(Mono.defer(() -> {
                    Instant now = PlatformTimes.businessNow(clock);
                    var event = new PublicEvent(ids.nextId(), range, "resource:registered", 1, 0, now,
                            Map.of("resourceType", type.value(), "resourceId", target.articleId(), "operationId", operation));
                    return outbox.append(event).then(audit(target, actor.subjectId(), "resource:registered", operation, now, meta))
                            .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, "resource:access:v1",
                                    new AccessView(resource, ownership, acl.visibility(), 0), 0))).then();
                }));
    }

    Mono<PolicyView> deliveryPolicy(Principal principal, Scope scope) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        return access.requireWorkspaceAction(principal, scope, WORKSPACE_POLICY_WRITE)
                .onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND))
                .then(Mono.defer(() -> deliveryPolicies.read(scope, false)));
    }

    @Override
    public Mono<CommandReceipt<Rule>> changeDeliveryPolicy(Authentication authentication, CommandMeta meta, Scope scope,
                                                           boolean tenant, long expected, boolean publication, boolean follow,
                                                           LinkRules links, Set<String> hosts) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        ArticleContracts.version(expected);
        ArticleContracts.version(expected + 1);
        if (links != null && links.maxLifetime().compareTo(Duration.ofDays(365)) > 0 || hosts.size() > 50) {
            return Mono.error(new IllegalArgumentException("delivery policy exceeds bounds"));
        }
        var rule = new Rule(expected + 1, publication, follow, links, hosts);
        var fields = new ArrayList<>(List.of(Boolean.toString(tenant), Long.toString(expected),
                Boolean.toString(publication), Boolean.toString(follow), Objects.toString(links, "")));
        fields.addAll(rule.remoteImageHosts().stream().sorted().toList());
        String digest = DefaultCommandExecutor.digest(fields);
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    DELIVERY_POLICY, meta.operationKey());
            var allowed = tenant ? access.requireTenantAction(principal, scope.tenantId(), TENANT_POLICY_WRITE)
                    : access.requireWorkspaceAction(principal, scope, WORKSPACE_POLICY_WRITE);
            return allowed.then(receipts.findCurrent(identity)).flatMap(stored -> replayDeliveryPolicy(stored, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> deliveryPolicies.read(scope, true).flatMap(current ->
                            saveDeliveryPolicy(scope, tenant, expected, rule, current, identity, digest, meta))));
        }));
    }

    private Mono<CommandReceipt<Rule>> saveDeliveryPolicy(Scope scope, boolean tenant, long expected, Rule rule,
                                                         PolicyView current, CommandIdentity identity, String digest, CommandMeta meta) {
        var previous = tenant ? current.tenant() : current.workspace();
        if ((previous == null ? 0L : previous.version()) != expected) {
            return Mono.error(new ArticleFailure(VERSION_CONFLICT));
        }
        if (!tenant) {
            var effective = EffectiveRules.intersect(current.tenant(), rule);
            if (rule.publicPublication() != effective.publicPublication() || rule.publicFollowLatest() != effective.publicFollowLatest()
                    || !Objects.equals(rule.shareLinks(), effective.shareLinks()) || !rule.remoteImageHosts().equals(effective.remoteImageHosts())) {
                return Mono.error(new ArticleFailure(current.tenant() == null ? TENANT_DELIVERY_POLICY_REQUIRED : DELIVERY_POLICY_EXCEEDS_TENANT));
            }
        }
        String operation = ids.nextId();
        Instant accepted = PlatformTimes.businessNow(clock);
        String resourceId = tenant ? scope.tenantId() : scope.workspaceId();
        return deliveryPolicies.write(scope, tenant, previous, rule)
                .then(audit(scope, identity.actorSubjectId(), DELIVERY_POLICY, operation, resourceId, accepted, meta))
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), DELIVERY_POLICY, 1, rule.version(),
                        accepted, Map.of("resourceId", resourceId)))))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, POLICY_RESULT, rule, rule.version())));
    }

    private static Mono<CommandReceipt<Rule>> replayDeliveryPolicy(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        if (!POLICY_RESULT.equals(stored.resultSchema()) || stored.receipt().status() != CommandStatusEnum.APPLIED
                || !(stored.receipt().value() instanceof Rule rule) || rule.version() != stored.receipt().resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, rule);
    }

    @Override
    public Mono<Set<String>> remoteImageHosts(Authentication authentication, Scope scope) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor ->
                access.requireWorkspaceAction(actor.actor().principal(), scope, ARTICLE_ATTACHMENT_CREATE)
                        .onErrorMap(PlatformException.class, ignored -> new ArticleFailure(REMOTE_IMAGE_ATTACHMENT_DENIED))
                        .flatMap(snapshot -> remoteImageHosts(snapshot, scope, false))));
    }

    private Mono<Set<String>> remoteImageHosts(WorkspaceSnapshot snapshot, Scope scope, boolean current) {
        if (!snapshot.tenant().policy().rules().egressTypes().contains(ARTICLE) || !snapshot.policy().rules().egressTypes().contains(ARTICLE)) {
            return Mono.error(new ArticleFailure(REMOTE_IMAGE_EGRESS_DENIED));
        }
        return deliveryPolicies.read(scope, current).map(policy -> policy.effective().remoteImageHosts());
    }

    @Override
    public Mono<CommandReceipt<Attachment>> importRemoteImage(Authentication authentication, CommandMeta meta, Scope scope, String url, Image image) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        String media = image.mediaType();
        if (!media.startsWith("image/") || image.payload().length == 0 || image.payload().length > ArticleAttachmentService.INLINE_BYTES) {
            return Mono.error(new ArticleFailure(INVALID_DOCUMENT));
        }
        var hosts = Set.copyOf(image.hosts());
        if (hosts.isEmpty()) return Mono.error(new ArticleFailure(REMOTE_IMAGE_HOST_DENIED));
        var bytes = image.payload().clone();
        String fileName = "remote-image." + media.substring("image/".length());
        String digest = DefaultCommandExecutor.digest(List.of(ContentDigests.sha256(url)));
        return Mono.fromCallable(() -> {
            ArticleAttachmentService.inspect(media, bytes);
            return ContentDigests.sha256(bytes);
        }).subscribeOn(Schedulers.boundedElastic()).flatMap(fileDigest -> transactions.required(() ->
                identities.requireCurrentActor(authentication).flatMap(actor -> {
                    var principal = actor.actor().principal();
                    var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                            REMOTE_IMAGE, meta.operationKey());
                    return access.requireWorkspaceAction(principal, scope, ARTICLE_ATTACHMENT_CREATE).flatMap(snapshot ->
                            remoteImageHosts(snapshot, scope, true).filter(allowed -> allowed.containsAll(hosts))
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(REMOTE_IMAGE_HOST_DENIED)))
                                    .then(receipts.findCurrent(identity)).flatMap(stored ->
                                            replayAttachment(stored, digest, meta, scope, principal).flatMap(result ->
                                                    access.requireResourceAction(principal, snapshot,
                                                            new ResourceRef(scope.tenantId(), ARTICLE_ATTACHMENT, result.value().id()),
                                                            ARTICLE_ATTACHMENT_READ).thenReturn(result)))
                                    .switchIfEmpty(Mono.defer(() -> saveRemoteImage(authentication, scope, meta, identity,
                                            fileName, media, bytes, fileDigest, digest))));
                })));
    }

    private Mono<CommandReceipt<Attachment>> saveRemoteImage(Authentication authentication, Scope scope, CommandMeta meta,
                                                            CommandIdentity identity, String fileName, String media, byte[] bytes,
                                                            String fileDigest, String digest) {
        String operation = ids.nextId();
        Instant accepted = PlatformTimes.businessNow(clock);
        var nested = new CommandMeta(operation, meta.traceId());
        return createAttachmentTicket(authentication, nested, scope, fileName, media, bytes.length, fileDigest)
                .flatMap(ticket -> completeAttachmentReady(authentication, nested, new Target(scope, ticket.value().id()),
                        ticket.value(), bytes, Mono.empty()))
                .flatMap(ready -> saveAttachmentCommand(new Target(scope, ready.value().id()), identity, digest,
                        meta, operation, accepted, ready.value(), REMOTE_IMAGE));
    }

    @Override
    public Mono<ClipboardAttachments> copyAttachmentsForPaste(Authentication authentication, CommandMeta meta, Scope source,
                                                             Target target, List<String> attachmentIds) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        Objects.requireNonNull(source);
        if (attachmentIds == null || attachmentIds.isEmpty() || attachmentIds.size() > 32) {
            return Mono.error(new IllegalArgumentException("invalid clipboard attachments"));
        }
        attachmentIds.forEach(ArticleContracts::resourceId);
        var input = attachmentIds.stream().distinct().sorted().toList();
        var destination = target.scope();
        var scopes = java.util.stream.Stream.of(source, destination).distinct()
                .sorted(Comparator.comparing(Scope::tenantId).thenComparing(Scope::workspaceId)).toList();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            return Flux.fromIterable(scopes).concatMap(scope -> access.currentWorkspace(principal, scope)
                            .map(snapshot -> Map.entry(scope, snapshot)), 1).collectMap(Map.Entry::getKey, Map.Entry::getValue)
                    .flatMap(snapshots -> {
                        var sourceSnapshot = snapshots.get(source);
                        var destinationSnapshot = snapshots.get(destination);
                        var creation = source.equals(destination) ? Mono.empty()
                                : access.requireWorkspaceAction(principal, destination, ARTICLE_ATTACHMENT_CREATE).then();
                        return access.requireResourceAction(principal, destinationSnapshot,
                                        new ResourceRef(destination.tenantId(), ARTICLE, target.articleId()), ARTICLE_EDIT)
                                .then(creation).thenMany(Flux.fromIterable(input).concatMap(id -> pasteAttachment(authentication, principal,
                                        meta, new Target(source, id), target, sourceSnapshot, destinationSnapshot)
                                        .map(copy -> Map.entry(id, copy)), 1))
                                .collectMap(Map.Entry::getKey, Map.Entry::getValue, LinkedHashMap::new).map(ClipboardAttachments::new);
                    });
        }));
    }

    private Mono<ClipboardAttachment> pasteAttachment(Authentication authentication, Principal principal, CommandMeta meta, Target source,
                                                      Target target, WorkspaceSnapshot sourceSnapshot, WorkspaceSnapshot destinationSnapshot) {
        var targetScope = target.scope();
        var sourceRef = new ResourceRef(source.scope().tenantId(), ARTICLE_ATTACHMENT, source.articleId());
        var read = access.requireResourceAction(principal, sourceSnapshot, sourceRef, ARTICLE_ATTACHMENT_READ);
        if (source.scope().equals(targetScope)) {
            return read.then(access.requireResourceAction(principal, destinationSnapshot, sourceRef, ARTICLE_ATTACHMENT_ATTACH))
                    .then(Mono.defer(() -> attachmentDownload.contents(source)))
                    .map(file -> new ClipboardAttachment(source.articleId(), file.mediaType()));
        }
        String key = DefaultCommandExecutor.digest(List.of("article:attachment:paste", meta.operationKey(), source.scope().tenantId(),
                source.scope().workspaceId(), target.articleId(), source.articleId()));
        var nested = new CommandMeta(key, meta.traceId());
        return read.then(Mono.defer(() -> attachmentDownload.contents(source)))
                .flatMap(file -> copyAttachmentBytes(authentication, nested, source, targetScope, file))
                .flatMap(copy -> {
                    var ref = new ResourceRef(targetScope.tenantId(), ARTICLE_ATTACHMENT, copy.id());
                    return access.requireResourceAction(principal, destinationSnapshot, ref, ARTICLE_ATTACHMENT_ATTACH)
                            .then(Mono.defer(() -> attachmentDownload.contents(new Target(targetScope, copy.id()))))
                            .thenReturn(new ClipboardAttachment(copy.id(), copy.mediaType()));
                });
    }

    private Mono<Attachment> copyAttachmentBytes(Authentication authentication, CommandMeta meta, Target source, Scope destination, Content file) {
        if (file.size() > ArticleAttachmentService.MAX_BYTES) return Mono.error(new ArticleFailure(LIMIT_EXCEEDED));
        var bytes = attachmentDownload.range(source, file, 0, file.size());
        if (file.size() <= ArticleAttachmentService.INLINE_BYTES) {
            if (file.size() > ArticleAttachmentService.packagedLimit(file.mediaType())) return Mono.error(new ArticleFailure(LIMIT_EXCEEDED));
            var inline = file.storage().endsWith("_PARTS")
                    ? bytes.publishOn(Schedulers.boundedElastic(), 1)
                            .collect(() -> new ByteArrayOutputStream(Math.toIntExact(file.size())), ByteArrayOutputStream::writeBytes)
                            .map(ByteArrayOutputStream::toByteArray)
                    : bytes.single();
            return inline.publishOn(Schedulers.boundedElastic()).flatMap(payload -> {
                ArticleAttachmentService.inspect(file.mediaType(), payload);
                return createAttachmentTicket(authentication, meta, destination, file.name(), file.mediaType(), payload.length,
                        ContentDigests.sha256(payload)).flatMap(ticket -> completeAttachmentReady(authentication, meta,
                        new Target(destination, ticket.value().id()), ticket.value(), payload, Mono.empty()));
            }).map(CommandReceipt::value);
        }
        return Mono.usingWhen(Mono.fromCallable(ArticleUploadFile::create).subscribeOn(Schedulers.boundedElastic())
                        .doOnDiscard(ArticleUploadFile.class, ArticleUploadFile::close),
                staged -> bytes.concatMap(chunk -> Mono.fromCallable(() ->
                                Files.write(staged.path(), chunk, StandardOpenOption.APPEND)).subscribeOn(Schedulers.boundedElastic()), 1)
                        .then(Mono.defer(() -> createAttachmentTicket(authentication, meta, destination, file.name(), file.mediaType(),
                                file.size(), file.digest())))
                        .flatMap(ticket -> Mono.fromCallable(() -> {
                            ArticleAttachmentService.validateStagedUpload(ticket.value(), staged);
                            return ticket.value();
                        }).subscribeOn(Schedulers.boundedElastic())).flatMap(ticket -> {
                            var target = new Target(destination, ticket.id());
                            return completeAttachmentReady(authentication, meta, target, ticket, null,
                                    writeAttachmentParts(target, ticket, staged, meta));
                        }),
                staged -> Mono.fromRunnable(staged::close).subscribeOn(Schedulers.boundedElastic()).then())
                .onErrorMap(IOException.class, failure -> new ArticleFailure(AUTHORITY_UNAVAILABLE)).map(CommandReceipt::value);
    }

    @Override
    public Mono<CommandReceipt<Attachment>> createAttachmentTicket(Authentication authentication, CommandMeta meta, Scope scope,
                                                                 String name, String media, long size, String digest) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        String label = ArticleAttachmentService.validateManifest(name, media, size, digest);
        String request = DefaultCommandExecutor.digest(List.of(label, media, Long.toString(size), digest));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:attachment:ticket", meta.operationKey());
            return access.requireWorkspaceAction(principal, scope, ARTICLE_ATTACHMENT_CREATE).flatMap(snapshot ->
                    receipts.findCurrent(identity).flatMap(stored -> replayAttachment(stored, request, meta, scope, principal))
                            .switchIfEmpty(Mono.defer(() -> insertAttachmentTicket(principal, snapshot, scope, identity, meta,
                                    request, label, media, size, digest))));
        }));
    }

    private Mono<CommandReceipt<Attachment>> insertAttachmentTicket(Principal principal, WorkspaceSnapshot snapshot, Scope scope,
                                                                  CommandIdentity identity, CommandMeta meta, String request, String label,
                                                                  String media, long size, String digest) {
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var target = new Target(scope, ids.nextId());
        var expiresAt = accepted.plus(size > ArticleAttachmentService.INLINE_BYTES ? 60 : 15, ChronoUnit.MINUTES);
        var ticket = new Attachment(scope, target.articleId(), label, media, size, digest, "UPLOADING", 0, expiresAt);
        return written(scoped(target, """
                        INSERT INTO arte_article_attachment (id, tenant_id, workspace_id, owner_id, file_name, media_type, byte_size,
                            digest, state, version, expires_at, created_at)
                        VALUES (:article, :tenant, :space, :owner, :name, :media, :size, :digest, 'UPLOADING', 0, :expires, :accepted)
                        """).bind("owner", principal.subjectId()).bind("name", label).bind("media", media).bind("size", size)
                        .bind("digest", digest).bind("expires", expiresAt).bind("accepted", accepted), meta)
                .then(Mono.defer(() -> registerCreated(target, ARTICLE_ATTACHMENT, 0, ticket.state(), principal, snapshot,
                        new CommandMeta(operation, meta.traceId()))))
                .then(Mono.defer(() -> saveAttachmentCommand(target, identity, request, meta, operation, accepted, ticket, identity.commandType())));
    }

    @Override
    public Mono<CommandReceipt<Attachment>> completeAttachment(Authentication authentication, CommandMeta meta, Scope scope, String id,
                                                             InputStream body, long declaredSize) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        if (declaredSize > ArticleAttachmentService.MAX_BYTES) return Mono.error(new ArticleFailure(LIMIT_EXCEEDED));
        var target = new Target(scope, id);
        var snapshot = transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            return access.requireWorkspaceAction(principal, scope, ARTICLE_ATTACHMENT_CREATE)
                    .onErrorMap(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                            ? new ArticleFailure(ACCESS_DENIED) : failure)
                    .then(ownedAttachment(principal, target));
        }));
        return Mono.usingWhen(Mono.just(body), input -> snapshot.flatMap(attachment -> {
            if (declaredSize >= 0 && attachment.size() != declaredSize) {
                return Mono.error(new ArticleFailure(ATTACHMENT_UPLOAD_MISMATCH));
            }
            if (attachment.size() <= ArticleAttachmentService.INLINE_BYTES) {
                return Mono.fromCallable(() -> {
                    byte[] bytes = input.readNBytes(Math.toIntExact(attachment.size()) + 1);
                    ArticleAttachmentService.validateInlineUpload(attachment, bytes);
                    return bytes;
                }).subscribeOn(Schedulers.boundedElastic()).onErrorMap(IOException.class, failure -> new ArticleFailure(INVALID_DOCUMENT))
                        .flatMap(bytes -> completeAttachmentReady(authentication, meta, target, attachment, bytes, Mono.empty()));
            }
            return completeStagedAttachment(authentication, meta, target, attachment, input);
        }), R2dbcArticleRevisionCommands::closeUploadStream);
    }

    private Mono<CommandReceipt<Attachment>> completeStagedAttachment(Authentication authentication, CommandMeta meta, Target target,
                                                                   Attachment attachment, InputStream input) {
        return Mono.usingWhen(Mono.fromCallable(ArticleUploadFile::create).subscribeOn(Schedulers.boundedElastic())
                        .doOnDiscard(ArticleUploadFile.class, ArticleUploadFile::close),
                staged -> Mono.fromCallable(() -> {
                    staged.receive(input, attachment.size(), ArticleAttachmentService.MAX_BYTES);
                    ArticleAttachmentService.validateStagedUpload(attachment, staged);
                    return staged;
                }).subscribeOn(Schedulers.boundedElastic()).onErrorMap(IOException.class, failure -> new ArticleFailure(INVALID_DOCUMENT))
                        .flatMap(file -> completeAttachmentReady(authentication, meta, target, attachment, null,
                                writeAttachmentParts(target, attachment, file, meta))),
                staged -> Mono.fromRunnable(staged::close).subscribeOn(Schedulers.boundedElastic()).then());
    }

    private Mono<Void> writeAttachmentParts(Target target, Attachment attachment, ArticleUploadFile staged, CommandMeta meta) {
        var open = Mono.fromCallable(() -> Files.newInputStream(staged.path())).subscribeOn(Schedulers.boundedElastic())
                .doOnDiscard(InputStream.class, R2dbcArticleRevisionCommands::closeInput);
        return Mono.usingWhen(open, input -> Flux.range(0, ArticleAttachmentService.partCount(attachment.size())).concatMap(part ->
                        Mono.fromCallable(() -> {
                            int size = ArticleAttachmentService.partSize(attachment.size(), part);
                            byte[] bytes = input.readNBytes(size);
                            if (bytes.length != size) throw new ArticleFailure(com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE);
                            return bytes;
                        }).subscribeOn(Schedulers.boundedElastic()).flatMap(bytes -> written(database.sql("""
                                        INSERT INTO arte_article_attachment_part (attachment_id, part_no, digest, payload)
                                        VALUES (:id, :part, :digest, :payload)
                                        """).bind("id", target.articleId()).bind("part", part).bind("digest", ContentDigests.sha256(bytes))
                                .bind("payload", ByteBuffer.wrap(bytes)), meta)), 1).then(), R2dbcArticleRevisionCommands::closeUploadStream)
                .onErrorMap(IOException.class, failure -> new ArticleFailure(com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE));
    }

    private static Mono<Void> closeUploadStream(InputStream input) {
        return Mono.fromRunnable(() -> closeInput(input)).subscribeOn(Schedulers.boundedElastic()).then();
    }

    private static void closeInput(InputStream input) {
        try {
            input.close();
        } catch (IOException failure) {
            LOG.warn("Unable to close article upload stream", failure);
        }
    }

    private Mono<CommandReceipt<Attachment>> completeAttachmentReady(Authentication authentication, CommandMeta meta, Target target,
                                                                   Attachment prepared, byte[] payload, Mono<Void> parts) {
        var scope = target.scope();
        String request = DefaultCommandExecutor.digest(List.of(target.articleId(), prepared.digest()));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:attachment:complete", meta.operationKey());
            return access.requireWorkspaceAction(principal, scope, ARTICLE_ATTACHMENT_CREATE)
                    .then(receipts.findCurrent(identity)).flatMap(stored -> replayAttachment(stored, request, meta, scope, principal))
                    .switchIfEmpty(Mono.defer(() -> ownedAttachment(principal, target).flatMap(current -> {
                        var accepted = PlatformTimes.businessNow(clock);
                        if (!"UPLOADING".equals(current.state()) || !current.expiresAt().isAfter(accepted)
                                || !current.equals(prepared)) {
                            return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                        }
                        String operation = ids.nextId();
                        return parts.then(Mono.defer(() -> markAttachmentReady(target, payload, accepted)))
                                .then(ownedAttachment(principal, target)).flatMap(ready ->
                                        saveAttachmentCommand(target, identity, request, meta, operation, accepted, ready, "article:attachment:ready"));
                    })));
        }));
    }

    private Mono<Void> markAttachmentReady(Target target, byte[] payload, Instant now) {
        boolean external = attachmentObjects.getIfAvailable() != null;
        String storage = external ? "PENDING" : "LOCAL";
        var update = scoped(target, """
                        UPDATE arte_article_attachment SET state = 'READY', version = version + 1, payload = :payload,
                            expires_at = :expires, storage_state = :storage
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'UPLOADING' AND version = 0
                        """).bind("expires", now.plus(1, ChronoUnit.DAYS)).bind("storage", payload == null ? storage + "_PARTS" : storage);
        update = payload == null ? update.bindNull("payload", ByteBuffer.class) : update.bind("payload", ByteBuffer.wrap(payload));
        return update.fetch().rowsUpdated().filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    Mono<AttachmentDownload> readAttachment(Principal principal, Scope scope, String id, String articleId,
                                             Long revision, String draftId) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        var target = new Target(scope, id);
        if (articleId == null && revision == null && draftId == null) {
            var resource = new ResourceRef(scope.tenantId(), ARTICLE_ATTACHMENT, id);
            return access.currentWorkspace(principal, scope)
                    .flatMap(snapshot -> access.requireResourceAction(principal, snapshot, resource, ARTICLE_ATTACHMENT_READ))
                    .onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND))
                    .then(Mono.defer(() -> attachmentDownload.read(target)));
        }
        if (articleId == null || revision == null) {
            return Mono.error(new IllegalArgumentException("attachment reference required"));
        }
        ArticleContracts.version(revision);
        var article = new Target(scope, articleId);
        return requireRead(principal, article).then(Mono.defer(() -> requireAttachmentReference(article, principal.subjectId(), id, revision, draftId)))
                .then(Mono.defer(() -> attachmentDownload.read(target)));
    }

    private Mono<Void> requireAttachmentReference(Target article, String subject, String attachment, long revision, String draftId) {
        Mono<Void> draft = Mono.empty();
        if (draftId != null) {
            ArticleContracts.resourceId(draftId);
            draft = scoped(article, """
                            SELECT id FROM arte_article_draft
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                              AND id = :draft AND subject_id = :subject AND state = 'EDITING' AND draft_revision = :revision
                            """).bind("draft", draftId).bind("subject", subject).bind("revision", revision)
                    .mapValue(String.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then();
        }
        String kinds = draftId == null ? "('COVER', 'REVISION')" : "('DRAFT')";
        return draft.then(scoped(article, """
                        SELECT attachment_id FROM arte_article_attachment_link
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND reference_id = :reference AND reference_version = :revision
                          AND attachment_id = :attachment AND reference_kind IN
                        """ + kinds + " LIMIT 1")
                .bind("reference", draftId == null ? article.articleId() : draftId).bind("revision", revision)
                .bind("attachment", attachment).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then());
    }

    @Override
    public Mono<CommandReceipt<Attachment>> retireAttachment(Authentication authentication, CommandMeta meta, Scope scope, String id, long expectedVersion) {
        if (!attachmentsEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        ArticleContracts.version(expectedVersion);
        var target = new Target(scope, id);
        var ref = new ResourceRef(scope.tenantId(), ARTICLE_ATTACHMENT, id);
        String request = DefaultCommandExecutor.digest(List.of(id, Long.toString(expectedVersion)));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:attachment:retire", meta.operationKey());
            return access.requireWorkspaceAction(principal, scope, WORKSPACE_READ).flatMap(snapshot ->
                    receipts.findCurrent(identity).flatMap(stored -> replayAttachment(stored, request, meta, scope, principal))
                            .switchIfEmpty(Mono.defer(() -> access.requireResourceAction(principal, snapshot, ref, ARTICLE_ATTACHMENT_DELETE)
                                    .then(ownedAttachment(principal, target)).filter(value -> value.version() == expectedVersion)
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                                    .flatMap(value -> applyAttachmentRetirement(principal, target, value, identity, request, meta)))));
        }));
    }

    private Mono<CommandReceipt<Attachment>> applyAttachmentRetirement(Principal principal, Target target, Attachment attachment,
                                                                       CommandIdentity identity, String request, CommandMeta meta) {
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return attachmentReferenced(target).flatMap(referenced -> {
            if (referenced) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            return retireAttachmentStorage(target, principal.subjectId(), attachment.version(), accepted);
        }).then(ownedAttachment(principal, target)).flatMap(retired ->
                saveAttachmentCommand(target, identity, request, meta, operation, accepted, retired, "article:attachment:retired"));
    }

    @Scheduled(fixedDelay = 60000)
    public Mono<Void> cleanTemporaryAttachments() {
        if (!attachmentsEnabled) return Mono.empty();
        return Mono.defer(() -> database.sql("""
                        SELECT a.tenant_id, a.workspace_id, a.id FROM arte_article_attachment a
                        WHERE a.state IN ('UPLOADING', 'READY') AND a.expires_at <= :now
                          AND NOT EXISTS (SELECT 1 FROM arte_article_attachment_link l WHERE l.attachment_id = a.id)
                        ORDER BY a.expires_at, a.id LIMIT 30
                        """).bind("now", PlatformTimes.businessNow(clock)).map((row, metadata) ->
                        new Target(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)), row.get("id", String.class)))
                .all().collectList().flatMapMany(Flux::fromIterable).concatMap(target -> transactions.required(() -> {
                    var now = PlatformTimes.businessNow(clock);
                    return scoped(target, """
                                    SELECT version FROM arte_article_attachment
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                                      AND state IN ('UPLOADING', 'READY') AND expires_at <= :now FOR UPDATE
                                    """).bind("now", now).mapValue(Long.class).one().flatMap(version ->
                            attachmentReferenced(target).flatMap(referenced -> referenced ? Mono.empty()
                                    : retireAttachmentStorage(target, "article-attachment-cleanup", version, now)));
                }), 1).then());
    }

    private Mono<Boolean> attachmentReferenced(Target target) {
        return database.sql("SELECT attachment_id FROM arte_article_attachment_link WHERE attachment_id = :id LIMIT 1 FOR UPDATE")
                .bind("id", target.articleId()).mapValue(String.class).one().hasElement();
    }

    private Mono<Void> retireAttachmentStorage(Target target, String subject, long expectedVersion, Instant now) {
        return scoped(target, """
                        SELECT storage_state FROM arte_article_attachment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'READY' FOR UPDATE
                        """).mapValue(String.class).one().map(state -> state.endsWith("_PARTS")).defaultIfEmpty(false)
                .flatMap(parts -> retireAttachmentRow(target, subject, expectedVersion, now)
                        .then(Mono.defer(() -> parts ? database.sql("""
                                        DELETE FROM arte_article_attachment_part WHERE attachment_id = :id
                                        """).bind("id", target.articleId()).then() : Mono.empty())));
    }

    private Mono<Void> retireAttachmentRow(Target target, String subject, long expectedVersion, Instant now) {
        return scoped(target, """
                        UPDATE arte_article_attachment SET state = 'RETIRED', version = version + 1, payload = NULL,
                            retired_at = :now, retired_by = :actor,
                            storage_retry_at = CASE WHEN storage_state IN ('PENDING', 'EXTERNAL', 'PENDING_PARTS', 'EXTERNAL_PARTS')
                                THEN :retryAt ELSE NULL END,
                            storage_state = CASE WHEN storage_state IN ('PENDING', 'EXTERNAL') THEN 'DELETE_PENDING'
                                WHEN storage_state IN ('PENDING_PARTS', 'EXTERNAL_PARTS') THEN 'DELETE_PARTS' ELSE 'LOCAL' END
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :version
                          AND state IN ('READY', 'UPLOADING')
                        """).bind("now", now).bind("actor", subject).bind("retryAt", now.plusSeconds(120))
                .bind("version", expectedVersion).fetch().rowsUpdated().filter(updated -> updated == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    private Mono<CommandReceipt<Attachment>> saveAttachmentCommand(Target target, CommandIdentity identity, String request, CommandMeta meta,
                                                                   String operation, Instant accepted, Attachment attachment, String event) {
        return audit(target, identity.actorSubjectId(), event, operation, attachment.id(), accepted, meta)
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), event, 1, attachment.version(), accepted,
                        Map.of("resourceId", attachment.id())))))
                .then(Mono.defer(() -> save(identity, request, meta, operation, accepted, ATTACHMENT_RESULT, attachment, attachment.version())));
    }

    private Mono<CommandReceipt<Attachment>> replayAttachment(StoredCommandReceipt stored, String request, CommandMeta meta, Scope scope,
                                                               Principal principal) {
        if (!stored.requestDigest().equals(request)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!ATTACHMENT_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Attachment attachment) || !scope.equals(attachment.scope())
                || receipt.resultVersion() != attachment.version()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return ownedAttachment(principal, new Target(scope, attachment.id())).then(replayed(stored, attachment));
    }

    private Mono<Attachment> ownedAttachment(Principal principal, Target target) {
        return scoped(target, """
                        SELECT id, file_name, media_type, byte_size, digest, state, version, expires_at FROM arte_article_attachment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND owner_id = :owner FOR UPDATE
                        """).bind("owner", principal.subjectId()).map((row, metadata) -> new Attachment(target.scope(), row.get("id", String.class),
                        row.get("file_name", String.class), row.get("media_type", String.class), row.get("byte_size", Long.class),
                        row.get("digest", String.class), row.get("state", String.class), row.get("version", Long.class),
                        row.get("expires_at", Instant.class))).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> bumpWorkspaceAccess(WorkspaceSnapshot snapshot, CommandMeta meta) {
        var workspace = snapshot.workspace();
        var scope = workspace.scope();
        return written(database.sql("""
                UPDATE arte_platform_workspace SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :now
                WHERE tenant_id = :tenant AND id = :space AND version = :previous
                """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("previous", workspace.version())
                .bind("now", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, workspace.updatedAt()))), meta);
    }

    @Override
    public Mono<CommandReceipt<Folder>> createFolder(Authentication authentication, CommandMeta meta, Scope scope, String name, String parentId, long rank) {
        String label = PlatformChecks.name(name);
        ArticleContracts.version(rank);
        String digest = DefaultCommandExecutor.digest(Arrays.asList(label, parentId, Long.toString(rank)));
        var actor = identities.requireCurrentActor(authentication);
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, "article:folder:create", meta.operationKey());
            return access.requireFolderCreate(principal, scope, parentId).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(stored -> replayFolder(principal, snapshot, stored, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> checkFolderAncestors(scope, parentId, null, 1, new HashSet<>())
                            .then(Mono.defer(() -> insertFolder(identity, meta, scope, label, parentId, rank, digest, principal, snapshot))))));
        }));
    }

    @Override
    public Mono<CommandReceipt<Folder>> copyFolder(Authentication authentication, CommandMeta meta, Scope scope, String folderId,
                                                   long expected, String parentId, String name, List<CopyArticle> selected) {
        ArticleContracts.version(expected);
        if (selected.size() > 96 || selected.stream().map(CopyArticle::articleId).distinct().count() != selected.size()) {
            return Mono.error(new IllegalArgumentException("invalid folder copy selection"));
        }
        var source = new Target(scope, folderId);
        String label = PlatformChecks.name(name);
        var fields = new ArrayList<>(Arrays.asList(folderId, Long.toString(expected), parentId, label));
        selected.forEach(item -> fields.addAll(List.of(item.articleId(), Long.toString(item.revisionNo()))));
        String digest = DefaultCommandExecutor.digest(fields);
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:folder:copy", meta.operationKey());
            return access.requireFolderCreate(principal, scope, parentId).flatMap(snapshot -> access.requireFolderRead(principal, source, snapshot)
                    .thenMany(Flux.fromIterable(selected).concatMap(item ->
                            access.requireRead(principal, new Target(scope, item.articleId()), snapshot), 1))
                    .then(receipts.findCurrent(identity)).flatMap(stored -> replayFolder(principal, snapshot, stored, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> copyFolder(authentication, meta, source, expected, parentId, label, selected,
                            principal, snapshot, identity, digest))));
        }));
    }

    private Mono<CommandReceipt<Folder>> copyFolder(Authentication auth, CommandMeta meta, Target source, long expected, String parentId,
                                                    String name, List<CopyArticle> selected, Principal principal, WorkspaceSnapshot snapshot,
                                                    CommandIdentity identity, String digest) {
        var scope = source.scope();
        return lockedFolder(source).filter(current -> current.folder().version() == expected)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).flatMap(current ->
                        checkFolderAncestors(scope, parentId, null, 1, new HashSet<>()).then(Mono.defer(() -> {
                            var destination = new Target(scope, ids.nextId());
                            var folder = new Folder(scope, destination.articleId(), parentId, name, current.folder().rank(), 0);
                            var now = PlatformTimes.businessNow(clock);
                            String operation = ids.nextId();
                            return insertFolder(destination, folder, meta, principal, snapshot, operation, now)
                                    .thenMany(Flux.fromIterable(selected).concatMap(item -> {
                                        var article = new Target(scope, item.articleId());
                                        var entry = new CommandMeta(DefaultCommandExecutor.digest(List.of(operation, item.articleId())), meta.traceId());
                                        return requireFolderPlacement(article, source.articleId())
                                                .then(Mono.defer(() -> copyArticle(auth, entry, article, item.revisionNo(),
                                                        destination.articleId(), null, null)));
                                    }, 1))
                                    .then(lockedFolder(destination)).flatMap(result ->
                                            emitContainer(destination, identity, meta, "article:folder:copied", operation, result.folder().version(),
                                                    PlatformTimes.notBefore(clock, now))
                                                    .then(Mono.defer(() -> save(identity, digest, meta, operation, now, FOLDER_RESULT,
                                                            result.folder(), result.folder().version()))));
                        })));
    }

    private Mono<Void> requireFolderPlacement(Target article, String folder) {
        return scoped(article, """
                        SELECT folder_id FROM arte_article_location
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article FOR UPDATE
                        """).map((row, metadata) -> folder.equals(row.get("folder_id", String.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    private Mono<CommandReceipt<Folder>> replayFolder(Principal principal, WorkspaceSnapshot snapshot, StoredCommandReceipt stored,
                                                     String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!FOLDER_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Folder folder) || !snapshot.workspace().scope().equals(folder.scope())
                || receipt.resultVersion() != folder.version()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        var readable = access.requireFolderRead(principal, new Target(folder.scope(), folder.id()), snapshot);
        if (folder.parentId() != null) {
            readable = readable.then(access.requireFolderRead(principal, new Target(folder.scope(), folder.parentId()), snapshot));
        }
        return readable.then(replayed(stored, folder));
    }

    private Mono<Void> checkFolderAncestors(Scope scope, String parentId, String movedFolder, int height, Set<String> visited) {
        if (parentId == null) return Mono.empty();
        if (!visited.add(parentId) || parentId.equals(movedFolder) || visited.size() + height > MAX_FOLDER_DEPTH) {
            return Mono.error(new IllegalArgumentException("invalid folder hierarchy"));
        }
        return scoped(new Target(scope, parentId), """
                SELECT parent_id FROM arte_article_folder
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'ACTIVE' FOR UPDATE
                """).map((row, metadata) -> Optional.ofNullable(row.get("parent_id", String.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(parent -> checkFolderAncestors(scope, parent.orElse(null), movedFolder, height, visited));
    }

    Mono<Folder> folder(Principal principal, Target target) {
        return requireFolderRead(principal, target)
                .flatMap(snapshot -> scoped(target, """
                        SELECT parent_id, name, sort_rank, version FROM arte_article_folder
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR SHARE
                        """).map((row, metadata) -> new Folder(target.scope(), target.articleId(), row.get("parent_id", String.class),
                        row.get("name", String.class), row.get("sort_rank", Long.class), row.get("version", Long.class))).one()
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                        .flatMap(folder -> redactFolderParent(principal, folder, snapshot)));
    }

    Mono<WorkspaceSnapshot> requireFolderRead(Principal principal, Target folder) {
        return access.requireFolderRead(principal, folder).onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND));
    }

    Mono<Folder> redactFolderParent(Principal principal, Folder folder, WorkspaceSnapshot snapshot) {
        if (folder.parentId() == null) return Mono.just(folder);
        return folderReadable(principal, new Target(folder.scope(), folder.parentId()), snapshot)
                .map(readable -> readable ? folder : new Folder(folder.scope(), folder.id(), null, folder.name(), folder.rank(), folder.version()));
    }

    Mono<Boolean> folderReadable(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return access.requireFolderRead(principal, target, snapshot).thenReturn(true)
                .onErrorResume(PlatformException.class, ignored -> Mono.just(false));
    }

    Mono<WorkspaceSnapshot> articleReadSnapshot(Principal principal, Target target) {
        return access.readSnapshot(principal, target).onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND));
    }

    Mono<Restriction> restriction(Principal principal, Target target) {
        return access.requireActions(principal, target, List.of(RESOURCE_ACCESS_MANAGE)).then(lockedRestriction(target));
    }

    private Mono<Restriction> lockedRestriction(Target target) {
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return scoped(target, """
                        SELECT d.access_restriction_mode, d.version, a.acl_version
                        FROM arte_article_document d JOIN arte_platform_resource_access a ON a.resource_key = :key
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article FOR UPDATE
                        """).bind("key", PlatformJson.resourceKey(ref)).map((row, metadata) -> new Restriction(target.articleId(),
                        RestrictionMode.valueOf(row.get("access_restriction_mode", String.class)), List.of(), row.get("version", Long.class),
                        row.get("acl_version", Long.class))).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(current -> scoped(target, """
                                SELECT subject_id FROM arte_article_access_restriction_subject
                                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article ORDER BY subject_id FOR UPDATE
                                """).mapValue(String.class).all().collectList().map(subjects -> new Restriction(current.articleId(),
                                current.mode(), List.copyOf(subjects), current.articleVersion(), current.aclVersion())));
    }

    @Override
    public Mono<CommandReceipt<Restriction>> restrict(Authentication authentication, CommandMeta meta, Target target, RestrictionMode mode,
                                                       List<String> subjects, long expected, long expectedAcl) {
        Objects.requireNonNull(mode);
        ArticleContracts.version(expected);
        ArticleContracts.version(expectedAcl);
        if (subjects.size() > 100 || mode == RestrictionMode.UNRESTRICTED && !subjects.isEmpty()) {
            return Mono.error(new IllegalArgumentException("invalid restriction list"));
        }
        var selected = subjects.stream().distinct().sorted().toList();
        selected.forEach(subject -> PlatformChecks.id(subject, "subject"));
        var fields = new ArrayList<>(List.of(target.articleId(), mode.name(), Long.toString(expected), Long.toString(expectedAcl)));
        fields.addAll(selected);
        String digest = DefaultCommandExecutor.digest(fields);
        var scope = target.scope();
        return transactions.required(() -> identities.requireCurrentActorAndLockSubjects(authentication, selected).flatMap(actors -> {
            var principal = actors.actor().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:restriction:update", meta.operationKey());
            return access.requireActions(principal, target, List.of(RESOURCE_ACCESS_MANAGE, ARTICLE_READ)).flatMap(snapshot ->
                    receipts.findCurrent(identity).flatMap(stored -> replayRestriction(stored, target, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> lockedRestriction(target)
                                    .filter(current -> current.articleVersion() == expected && current.aclVersion() == expectedAcl)
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                                    .flatMap(current -> verifyRestrictionChange(target, mode, selected, principal, actors.principals())
                                            .then(Mono.defer(() -> saveRestriction(target, mode, selected, current, snapshot, identity, digest, meta)))))));
        }));
    }

    private Mono<CommandReceipt<Restriction>> replayRestriction(StoredCommandReceipt stored, Target target, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!RESTRICTION_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Restriction value) || !value.articleId().equals(target.articleId())
                || value.articleVersion() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, value);
    }

    private Mono<Void> verifyRestrictionChange(Target target, RestrictionMode mode, List<String> subjects, Principal principal,
                                                Map<String, Principal> principals) {
        Mono<Void> delivery = attachmentsEnabled && mode != RestrictionMode.UNRESTRICTED ? scoped(target, """
                        SELECT d.id FROM arte_article_delivery d JOIN arte_article_delivery_item i
                          ON i.delivery_id = d.id AND i.content_generation = d.content_generation
                        WHERE i.tenant_id = :tenant AND i.workspace_id = :space AND i.article_id = :article AND i.revoked = FALSE
                          AND d.state = 'ACTIVE' AND (d.expires_at IS NULL OR d.expires_at > :now) LIMIT 1 FOR UPDATE
                        """).bind("now", PlatformTimes.businessNow(clock)).mapValue(String.class).one().hasElement()
                .flatMap(active -> active ? Mono.error(new ArticleFailure(VERSION_CONFLICT)) : Mono.empty()) : Mono.empty();
        return delivery.then(Mono.defer(() -> {
            if (mode == RestrictionMode.DENY_LIST && subjects.contains(principal.subjectId())) {
                return Mono.error(new ArticleFailure(ACCESS_DENIED));
            }
            return verifyRestrictionMembers(target.scope(), subjects).then(Mono.defer(() -> {
                if (mode != RestrictionMode.ALLOW_LIST) return Mono.empty();
                return Flux.fromIterable(subjects).<Principal>handle((subject, sink) -> {
                            var candidate = principals.get(subject);
                            if (candidate != null && candidate.status() == PrincipalStatusEnum.ACTIVE) sink.next(candidate);
                        }).concatMap(candidate -> access.requireActions(candidate, target, List.of(ARTICLE_READ, RESOURCE_ACCESS_MANAGE))
                                .thenReturn(true).onErrorReturn(PlatformException.class, false), 1)
                        .any(Boolean::booleanValue).flatMap(allowed -> allowed ? Mono.empty() : Mono.error(new ArticleFailure(ACCESS_DENIED)));
            }));
        }));
    }

    private Mono<Void> verifyRestrictionMembers(Scope scope, List<String> subjects) {
        if (subjects.isEmpty()) return Mono.empty();
        return database.sql("""
                        SELECT subject_id FROM arte_platform_workspace_member
                        WHERE tenant_id = :tenant AND workspace_id = :space AND state = :active AND subject_id IN (:subjects)
                        ORDER BY subject_id FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("active", MembershipStateEnum.ACTIVE.getValue())
                .bind("subjects", subjects).mapValue(String.class).all().count()
                .filter(count -> count == subjects.size()).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then();
    }

    private Mono<CommandReceipt<Restriction>> saveRestriction(Target target, RestrictionMode mode, List<String> selected, Restriction current,
                                                               WorkspaceSnapshot snapshot, CommandIdentity identity, String digest, CommandMeta meta) {
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        if (current.mode() == mode && current.subjects().equals(selected)) {
            return save(identity, digest, meta, operation, accepted, RESTRICTION_RESULT, current, current.articleVersion());
        }
        long version = Math.incrementExact(current.articleVersion());
        long aclVersion = Math.incrementExact(current.aclVersion());
        ArticleContracts.version(version);
        ArticleContracts.version(aclVersion);
        String event = "article:restriction:changed";
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return scoped(target, """
                        DELETE FROM arte_article_access_restriction_subject
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                        """).then().thenMany(Flux.fromIterable(selected).concatMap(subject -> written(scoped(target, """
                                INSERT INTO arte_article_access_restriction_subject (tenant_id, workspace_id, article_id, subject_id)
                                VALUES (:tenant, :space, :article, :subject)
                                """).bind("subject", subject), meta), 1))
                .then(written(scoped(target, """
                        UPDATE arte_article_document SET access_restriction_mode = :mode, version = :next
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :expected
                        """).bind("mode", mode.name()).bind("next", version).bind("expected", current.articleVersion()), meta))
                .then(Mono.defer(() -> resourceSourceChanged(target, ref, identity, meta, snapshot, operation, accepted)))
                .then(Mono.defer(() -> audit(target, identity.actorSubjectId(), event, operation, target.articleId(), accepted, meta)))
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), event, 1, version, accepted,
                        Map.of("resourceId", target.articleId())))))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, RESTRICTION_RESULT,
                        new Restriction(target.articleId(), mode, selected, version, aclVersion), version)));
    }

    Mono<Map<Scope, Mono<WorkspaceSnapshot>>> displayWorkspaces(Principal principal, Set<Scope> scopes) {
        return access.displayWorkspaces(principal, scopes);
    }

    Mono<Void> requireReadInSnapshot(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return access.requireReadInSnapshot(principal, target, snapshot);
    }

    Mono<Void> requireRetrievalInSnapshot(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return access.requireActionsInSnapshot(principal, target, snapshot, List.of(ARTICLE_READ, ARTICLE_EGRESS));
    }

    @Override
    public Mono<ArticleEditPlan.Preview> previewEditPlan(Authentication authentication, ArticleEditPlan plan) {
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current ->
                transactions.readOnly(() -> previewEditPlan(current.actor().principal(), plan)));
    }

    public Mono<ArticleEditPlan.Preview> previewToolEditPlan(ExecutionContext context, ArticleEditPlan plan) {
        var authority = context.authorization();
        if (!plan.target().scope().equals(new Scope(authority.tenantId(), authority.workspaceId()))) {
            return Mono.error(new ArticleFailure(NOT_FOUND));
        }
        return transactions.readOnly(() -> identities.requireExecutionPrincipalInSnapshot(authority.principal())
                .flatMap(principal -> previewEditPlan(principal, plan)));
    }

    private Mono<ArticleEditPlan.Preview> previewEditPlan(Principal principal, ArticleEditPlan plan) {
        var target = plan.target();
        return access.displayWorkspaces(principal, Set.of(target.scope()))
                .flatMap(snapshots -> snapshots.getOrDefault(target.scope(), Mono.empty()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(snapshot -> access.requireReadInSnapshot(principal, target, snapshot).then(editPlanBase(principal, plan, false)))
                .publishOn(Schedulers.boundedElastic()).map(base -> ArticleKnowledgeService.previewPlan(codec, plan, base));
    }

    @Override
    public Mono<CommandReceipt<ArticleEditPlan.Applied>> applyEditPlan(Authentication authentication, CommandMeta meta,
                                                                      ArticleEditPlan plan, String confirmationDigest) {
        if (confirmationDigest == null || !confirmationDigest.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Confirmation digest required");
        }
        var target = plan.target();
        var scope = target.scope();
        return Mono.fromCallable(() -> DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(plan), confirmationDigest)))
                .subscribeOn(Schedulers.boundedElastic()).flatMap(digest -> transactions.required(() ->
                        identities.requireCurrentActor(authentication).flatMap(current -> {
                            var principal = current.actor().principal();
                            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                                    ArticleEditPlan.COMMAND, meta.operationKey());
                            return access.requireReadAndEdit(principal, target).then(receipts.findCurrent(identity))
                                    .flatMap(stored -> replayEditPlan(stored, digest, meta, target))
                                    .switchIfEmpty(Mono.defer(() -> commitEditPlan(authentication, meta, principal, plan,
                                            confirmationDigest, identity, digest)));
                        })));
    }

    private Mono<CommandReceipt<ArticleEditPlan.Applied>> replayEditPlan(StoredCommandReceipt stored, String digest,
                                                                         CommandMeta meta, Target target) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!ArticleEditPlan.RECEIPT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ArticleEditPlan.Applied value) || !target.equals(value.target())
                || editPlanVersion(value) != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, value);
    }

    private Mono<CommandReceipt<ArticleEditPlan.Applied>> commitEditPlan(Authentication authentication, CommandMeta meta,
            Principal principal, ArticleEditPlan plan, String confirmationDigest, CommandIdentity identity, String digest) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return editPlanBase(principal, plan, true).publishOn(Schedulers.boundedElastic())
                .map(base -> ArticleKnowledgeService.previewPlan(codec, plan, base))
                .flatMap(preview -> {
                    if (!confirmationDigest.equals(preview.confirmationDigest())) return Mono.error(new ArticleFailure(SOURCE_CHANGED));
                    return writeEditPlan(authentication, plan, preview, new CommandMeta(
                            ContentDigests.key("article-edit-plan-write", operation), meta.traceId()));
                }).flatMap(value -> save(identity, digest, meta, operation, accepted, ArticleEditPlan.RECEIPT, value, editPlanVersion(value)));
    }

    private Mono<String> editPlanBase(Principal principal, ArticleEditPlan plan, boolean lock) {
        var target = plan.target();
        var base = plan.base();
        return head(target, lock).flatMap(current -> {
            if ((lock || base.draftId() == null) && (current.version() != base.articleVersion() || current.revision() != base.revisionNo())) {
                return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            }
            if (base.draftId() == null) return revision(target, base.revisionNo(), lock).map(fixed -> fixed.content().json());
            return ownDraft(target, base.draftId(), principal.subjectId(), lock)
                    .onErrorMap(ArticleFailure.class, failure -> failure.code() == NOT_FOUND ? new ArticleFailure(DRAFT_CONFLICT) : failure)
                    .filter(owned -> "EDITING".equals(owned.draft().state()) && owned.draft().draftRevision() == base.draftRevision()
                            && owned.draft().baseArticleVersion() == base.articleVersion() && owned.draft().baseRevision() == base.revisionNo())
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(DRAFT_CONFLICT)))
                    .map(owned -> owned.document().canonicalJson());
        });
    }

    private Mono<ArticleEditPlan.Applied> writeEditPlan(Authentication authentication, ArticleEditPlan plan, ArticleEditPlan.Preview preview,
                                                       CommandMeta meta) {
        var base = plan.base();
        var target = plan.target();
        if (base.draftId() != null) {
            return syncDraft(authentication, new SyncDraft(meta, target.scope(), target.articleId(), base.draftId(), plan.editorInstance(),
                            base.draftRevision(), base.articleVersion(), base.revisionNo(), preview.candidate()))
                    .map(CommandReceipt::value).map(value -> new ArticleEditPlan.Applied(target, value.baseArticleVersion(),
                            value.baseRevision(), value.draftId(), value.draftRevision(), preview.candidateDigest()));
        }
        return head(target).flatMap(current -> save(authentication, new Save(meta, target.scope(), target.articleId(),
                        base.articleVersion(), ArticleContracts.SaveReason.MANUAL_SAVE, current.title(), preview.candidate())))
                .map(CommandReceipt::value).map(value -> new ArticleEditPlan.Applied(target, value.articleVersion(),
                        value.revisionNo(), null, null, value.contentDigest()));
    }

    private static long editPlanVersion(ArticleEditPlan.Applied result) {
        return result.draftRevision() == null ? result.articleVersion() : result.draftRevision();
    }

    @Override
    public Mono<ImportPreview> previewImport(Authentication authentication, Scope scope, ExportFormat format, byte[] bytes) {
        return previewImportScope(authentication, scope).then(Mono.fromCallable(() ->
                ArticleFileExchangeService.parseImport(codec, format, bytes).preview()).subscribeOn(Schedulers.boundedElastic()));
    }

    private Mono<WorkspaceSnapshot> previewImportScope(Authentication authentication, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(authentication)).flatMap(current -> {
            var principal = current.actor().principal();
            return transactions.readOnly(() -> access.displayWorkspaces(principal, Set.of(scope))
                    .flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                    .filter(snapshot -> DefaultRolePermissions.workspace(ARTICLE_CREATE, snapshot) == AccessReasonEnum.ALLOWED)
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                    .onErrorMap(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                            ? new ArticleFailure(ACCESS_DENIED) : failure));
        });
    }

    @Override
    public Mono<BatchImportPreview> previewMarkdownArchive(Authentication authentication, Scope scope, byte[] bytes) {
        return previewImportScope(authentication, scope).flatMap(snapshot -> Mono.fromCallable(() -> {
            var archive = ArticleFileExchangeService.parseMarkdownArchive(codec, organizationEnabled, bytes);
            if (archiveAdditionalActions(archive).stream().anyMatch(action ->
                    DefaultRolePermissions.workspace(action, snapshot) != AccessReasonEnum.ALLOWED)) {
                throw new ArticleFailure(ACCESS_DENIED);
            }
            return ArticleFileExchangeService.archivePreview(bytes, archive);
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    @Override
    public Mono<CommandReceipt<ImportBatch>> importMarkdownArchive(Authentication authentication, CommandMeta meta, Scope scope,
                                                                    byte[] bytes, String digest) {
        return Mono.fromCallable(() -> {
            if (!ContentDigests.sha256(bytes).equals(digest)) throw new ArticleFailure(VERSION_CONFLICT);
            return ArticleFileExchangeService.parseMarkdownArchive(codec, organizationEnabled, bytes);
        }).subscribeOn(Schedulers.boundedElastic()).flatMap(archive -> {
            String request = DefaultCommandExecutor.digest(List.of(digest));
            return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
                var principal = current.actor().principal();
                var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                        "article:import-markdown-archive", meta.operationKey());
                return access.requireWorkspaceAction(principal, scope, ARTICLE_CREATE).flatMap(snapshot ->
                        Flux.fromIterable(archiveAdditionalActions(archive))
                                .concatMap(action -> access.requireWorkspaceAction(principal, scope, action), 1)
                                .then(receipts.findCurrent(identity))
                                .flatMap(stored -> replayArchiveImport(principal, snapshot, scope, stored, request, meta))
                                .switchIfEmpty(Mono.defer(() -> applyArchiveImport(authentication, meta, scope, archive, identity, request))));
            }));
        });
    }

    private List<Action> archiveAdditionalActions(ArticleMarkdownArchive.Parsed archive) {
        List<Action> actions = new ArrayList<>();
        if (archive.documents().stream().anyMatch(document -> !document.folders().isEmpty())) actions.add(ARTICLE_FOLDER_CREATE);
        if (!archive.assets().isEmpty()) actions.add(ARTICLE_ATTACHMENT_CREATE);
        return actions;
    }

    private Mono<CommandReceipt<ImportBatch>> replayArchiveImport(Principal principal, WorkspaceSnapshot snapshot, Scope scope,
            StoredCommandReceipt stored, String request, CommandMeta meta) {
        if (!stored.requestDigest().equals(request)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!IMPORT_BATCH_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ImportBatch result) || receipt.resultVersion() != 0) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Flux.fromIterable(result.articles()).concatMap(article ->
                        access.requireRead(principal, new Target(scope, article.articleId()), snapshot), 1)
                .then(replayed(stored, result));
    }

    private Mono<CommandReceipt<ImportBatch>> applyArchiveImport(Authentication authentication, CommandMeta meta, Scope scope,
            ArticleMarkdownArchive.Parsed archive, CommandIdentity identity, String digest) {
        String operation = ids.nextId();
        Instant accepted = PlatformTimes.businessNow(clock);
        Map<String, String> folders = new HashMap<>();
        return Flux.fromIterable(archive.assets()).concatMap(asset -> storePackagedAttachment(authentication, scope,
                        ArticleFileExchangeService.derived(operation, "asset/" + asset.id(), meta), asset.name(),
                        asset.mediaType(), asset.payload()).map(id -> Map.entry(asset.id(), id)), 1)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .flatMapMany(attachments -> Flux.fromIterable(archive.documents()).concatMap(document ->
                        archiveFolder(authentication, scope, operation, meta, folders, document.folders(), 0, null)
                                .singleOptional().publishOn(Schedulers.boundedElastic())
                                .flatMap(folder -> create(authentication, new Create(
                                        ArticleFileExchangeService.derived(operation, "document/" + document.path(), meta),
                                        scope, folder.orElse(null), document.title(),
                                        ArticleFileExchangeService.remapImport(document.input().canonicalJson(), attachments))))
                                .map(created -> new ImportedArticle(document.path(), created.value().articleId())), 1))
                .collectList().flatMap(imported -> save(identity, digest, meta, operation, accepted, IMPORT_BATCH_RESULT,
                        new ImportBatch(List.copyOf(imported)), 0));
    }

    private Mono<String> archiveFolder(Authentication authentication, Scope scope, String operation, CommandMeta meta,
            Map<String, String> folders, List<String> parts, int depth, String parent) {
        if (depth == parts.size()) return Mono.justOrEmpty(parent);
        String path = String.join("/", parts.subList(0, depth + 1));
        String existing = folders.get(path);
        var current = existing == null ? createFolder(authentication,
                ArticleFileExchangeService.derived(operation, "folder/" + path, meta), scope, parts.get(depth), parent, 0)
                .map(saved -> saved.value().id()).doOnNext(id -> folders.put(path, id)) : Mono.just(existing);
        return current.flatMap(id -> archiveFolder(authentication, scope, operation, meta, folders, parts, depth + 1, id));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> importArticle(Authentication authentication, CommandMeta meta, Scope scope,
            ExportFormat format, byte[] bytes, String digest, String title, String folder, String sharingConfirmation) {
        return Mono.fromCallable(() -> ArticleFileExchangeService.parseImportCommit(codec, format, bytes, digest))
                .subscribeOn(Schedulers.boundedElastic()).flatMap(input -> {
                    String request = DefaultCommandExecutor.digest(Arrays.asList(format.name(), digest, title, folder, sharingConfirmation));
                    return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
                        var principal = current.actor().principal();
                        var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                                "article:import", meta.operationKey());
                        return access.requireWorkspaceAction(principal, scope, ARTICLE_CREATE).flatMap(snapshot -> {
                            Mono<Void> attachmentAccess = input.files().isEmpty() ? Mono.empty()
                                    : access.requireWorkspaceAction(principal, scope, ARTICLE_ATTACHMENT_CREATE).then();
                            return attachmentAccess.then(receipts.findCurrent(identity)).flatMap(stored -> {
                                var result = savedSave(stored, request, meta);
                                return access.requireRead(principal, new Target(scope, result.articleId()), snapshot).then(replayed(stored, result));
                            }).switchIfEmpty(Mono.defer(() -> applyImport(authentication, meta, scope, title, folder,
                                    sharingConfirmation, input, identity, request)));
                        });
                    }));
                });
    }

    private Mono<CommandReceipt<SaveReceipt>> applyImport(Authentication authentication, CommandMeta meta, Scope scope, String title,
            String folder, String sharingConfirmation, ArticleFileExchangeService.Parsed input, CommandIdentity identity, String request) {
        String operation = ids.nextId();
        Instant accepted = PlatformTimes.businessNow(clock);
        return Flux.fromIterable(input.files()).concatMap(file -> {
                    var entry = file.entry();
                    var fileMeta = ArticleFileExchangeService.derived(operation, entry.id(), meta);
                    return storePackagedAttachment(authentication, scope, fileMeta, entry.name(), entry.mediaType(), file.payload())
                            .map(id -> Map.entry(entry.id(), id));
                }, 1).collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .publishOn(Schedulers.boundedElastic())
                .flatMap(attachments -> create(authentication, new Create(ArticleFileExchangeService.derived(operation, "create", meta),
                        scope, folder, title, ArticleFileExchangeService.remapImport(input.preview().canonicalJson(), attachments),
                        sharingConfirmation))).map(CommandReceipt::value)
                .flatMap(saved -> save(identity, request, meta, operation, accepted, SAVE_RESULT_SCHEMA, saved, saved.articleVersion()));
    }

    private Mono<String> storePackagedAttachment(Authentication authentication, Scope scope, CommandMeta meta, String name,
                                                 String media, byte[] bytes) {
        if (bytes.length > ArticleAttachmentService.packagedLimit(media)) {
            return Mono.error(new IllegalArgumentException("invalid upload manifest"));
        }
        return Mono.fromCallable(() -> ContentDigests.sha256(bytes)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(digest -> createAttachmentTicket(authentication, meta, scope, name, media, bytes.length, digest))
                .flatMap(ticket -> completeAttachment(authentication, meta, scope, ticket.value().id(),
                        new ByteArrayInputStream(bytes), bytes.length)).map(completed -> completed.value().id());
    }

    @Override
    public Mono<CommandReceipt<Export>> createExport(Authentication authentication, CommandMeta meta, Target target,
                                                      long revision, ExportFormat format) {
        Objects.requireNonNull(format);
        var scope = target.scope();
        String digest = DefaultCommandExecutor.digest(List.of(target.articleId(), Long.toString(revision), format.name()));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:export", meta.operationKey());
            return access.requireActions(principal, target, List.of(ARTICLE_READ, ARTICLE_EXPORT))
                    .then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayExport(stored, target, revision, format, principal.subjectId(), digest, meta))
                    .switchIfEmpty(Mono.defer(() -> revision(target, revision).flatMap(fixed -> {
                        ArticleFileExchangeService.requireExportFormat(new DocumentInput(fixed.content().schemaVersion(), fixed.content().json()),
                                format);
                        return insertExport(identity, meta, digest, target, revision, format);
                    })));
        }));
    }

    private Mono<CommandReceipt<Export>> replayExport(StoredCommandReceipt stored, Target target, long revision, ExportFormat format,
                                                       String subject, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!EXPORT_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Export value) || !target.equals(value.target()) || value.format() != format
                || value.revisionNo() != revision || receipt.resultVersion() != revision) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return scoped(target, """
                        SELECT id FROM arte_article_export WHERE tenant_id = :tenant AND workspace_id = :space
                            AND article_id = :article AND id = :id AND subject_id = :subject FOR UPDATE
                        """).bind("id", value.id()).bind("subject", subject).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then(replayed(stored, value));
    }

    private Mono<CommandReceipt<Export>> insertExport(CommandIdentity identity, CommandMeta meta, String digest, Target target,
                                                        long revision, ExportFormat format) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var job = new Export(ids.nextId(), target, revision, format, "PENDING");
        String event = "article:export:queued";
        return written(scoped(target, """
                        INSERT INTO arte_article_export (id, tenant_id, workspace_id, article_id, revision_no, subject_id,
                            format, state, created_at)
                        VALUES (:id, :tenant, :space, :article, :revision, :subject, :format, 'PENDING', :now)
                        """).bind("id", job.id()).bind("revision", revision).bind("subject", identity.actorSubjectId())
                .bind("format", format.name()).bind("now", accepted), meta)
                .then(audit(target, identity.actorSubjectId(), event, operation, target.articleId(), accepted, meta))
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), event, 1, revision, accepted,
                        Map.of("resourceId", target.articleId())))))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, EXPORT_RESULT, job, revision)));
    }

    @Scheduled(fixedDelay = 3000)
    public Mono<Void> generateExports() {
        if (!attachmentsEnabled) return Mono.empty();
        return Mono.defer(() -> database.sql("""
                        SELECT id, tenant_id, workspace_id, article_id, revision_no, format, state, subject_id
                        FROM arte_article_export WHERE state = 'PENDING' ORDER BY created_at, id LIMIT 4
                        """).map((row, metadata) -> new PendingExport(
                        new Export(row.get("id", String.class),
                                new Target(new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class)),
                                        row.get("article_id", String.class)), row.get("revision_no", Long.class),
                                ExportFormat.valueOf(row.get("format", String.class)), row.get("state", String.class)),
                        row.get("subject_id", String.class))).all().collectList().flatMapMany(Flux::fromIterable)
                .concatMap(pending -> processExport(pending.job(), pending.subject()), 1).then());
    }

    Mono<Void> processExport(Export job, String subject) {
        var target = job.target();
        return transactions.readOnly(() -> identities.findExecutionActorInSnapshot(subject)
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                        .map(current -> current.actor().principal())
                        .flatMap(principal -> access.displayWorkspaces(principal, Set.of(target.scope()))
                                .flatMap(snapshots -> snapshots.getOrDefault(target.scope(), Mono.empty()))
                                .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED)))
                                .flatMap(snapshot -> requireExportInSnapshot(principal, target, snapshot)))
                        .then(revision(target, job.revisionNo(), false))
                        .flatMap(fixed -> exportAttachments(job, fixed.content().json())
                                .map(files -> new PreparedExport(fixed, files))))
                .flatMap(prepared -> Mono.fromCallable(() -> ArticleFileExchangeService.renderExport(job,
                                prepared.fixed().snapshot().title(), prepared.fixed().content().json(),
                                prepared.fixed().content().plainText(), prepared.files()::get))
                        .subscribeOn(Schedulers.boundedElastic()))
                .flatMap(payload -> transactions.required(() -> identities.requireCurrentExecutionActor(subject)
                        .flatMap(current -> access.requireActions(current.actor().principal(), target, List.of(ARTICLE_READ, ARTICLE_EXPORT)))
                        .then(finishExport(job, subject, "READY", payload))))
                .onErrorResume(RuntimeException.class, failure -> {
                    if (failure instanceof DataAccessException) return Mono.empty();
                    String state = failure instanceof ArticleFailure || failure instanceof PlatformException
                            || failure instanceof AccessDeniedException ? "DENIED" : "FAILED";
                    return transactions.required(() -> finishExport(job, subject, state, null));
                });
    }

    private Mono<Map<String, Binary>> exportAttachments(Export job, String canonical) {
        if (job.format() != ExportFormat.ZIP) return Mono.just(Map.of());
        return Mono.fromCallable(() -> ArticleFileExchangeService.attachmentIds(canonical)).subscribeOn(Schedulers.boundedElastic())
                .flatMap(ids -> {
                    Map<String, Binary> files = new LinkedHashMap<>();
                    Map<String, byte[]> payloads = new HashMap<>();
                    return Flux.fromIterable(ids).concatMap(id -> linkedRevisionAttachment(job.target(), job.revisionNo(), id).flatMap(content -> {
                        if (content.size() > ArticleAttachmentService.packagedLimit(content.mediaType())) {
                            return Mono.error(new ArticleFailure(LIMIT_EXCEEDED));
                        }
                        byte[] cached = payloads.get(content.digest());
                        if (cached != null) {
                            if (cached.length != content.size()) return Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
                            files.put(id, new Binary(content.name(), content.mediaType(), cached));
                            return Mono.empty();
                        }
                        long otherBytes = payloads.values().stream().mapToLong(bytes -> bytes.length).sum();
                        if (content.size() > ArticleFileExchangeService.MAX_BYTES - 64 * 1024L - otherBytes) {
                            return Mono.error(new IllegalArgumentException("article package exceeds size limit"));
                        }
                        var target = new Target(job.target().scope(), id);
                        return attachmentDownload.range(target, content, 0, content.size()).publishOn(Schedulers.boundedElastic(), 1)
                                .collect(() -> new ByteArrayOutputStream(Math.toIntExact(content.size())), ByteArrayOutputStream::writeBytes)
                                .map(ByteArrayOutputStream::toByteArray).doOnNext(bytes -> {
                                    if (!ContentDigests.sha256(bytes).equals(content.digest())) throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                                    payloads.put(content.digest(), bytes);
                                    files.put(id, new Binary(content.name(), content.mediaType(), bytes));
                                }).then();
                    }), 1).then(Mono.fromSupplier(() -> files));
                });
    }

    private Mono<Content> linkedRevisionAttachment(Target target, long revision, String id) {
        return scoped(target, """
                        SELECT attachment_id FROM arte_article_attachment_link
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                          AND reference_kind = 'REVISION' AND reference_id = :article AND reference_version = :revision
                          AND attachment_id = :id LIMIT 1
                        """).bind("id", id).bind("revision", revision).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(attachment -> attachmentDownload.contents(new Target(target.scope(), attachment)));
    }

    private Mono<Void> finishExport(Export job, String subject, String state, byte[] payload) {
        var query = scoped(job.target(), """
                        UPDATE arte_article_export SET state = :state, payload = :payload
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id
                          AND revision_no = :revision AND format = :format AND subject_id = :subject AND state = 'PENDING'
                        """).bind("id", job.id()).bind("revision", job.revisionNo()).bind("format", job.format().name())
                .bind("subject", subject).bind("state", state);
        return (payload == null ? query.bindNull("payload", ByteBuffer.class) : query.bind("payload", ByteBuffer.wrap(payload))).then();
    }

    /**
     * 待生成的导出及其请求主体。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 18:29 ✾
     */
    private record PendingExport(Export job, String subject) {
    }

    /**
     * 只读快照取得的固定修订及已复核的附件。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 18:29 ✾
     */
    private record PreparedExport(Revision fixed, Map<String, Binary> files) {
    }

    Mono<Void> requireExportInSnapshot(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return access.requireActionsInSnapshot(principal, target, snapshot, List.of(ARTICLE_READ, ARTICLE_EXPORT));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> copyPublication(Authentication authentication, CommandMeta meta, Scope destination,
                                                              String publicationId, long generation, String articleId) {
        ArticleContracts.resourceId(publicationId);
        ArticleContracts.resourceId(articleId);
        if (generation < 1) throw new IllegalArgumentException("content generation required");
        String digest = DefaultCommandExecutor.digest(List.of(publicationId, Long.toString(generation), articleId));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var range = new CommandScope(destination.tenantId(), destination.workspaceId());
            var identity = new CommandIdentity(principal.subjectId(), range, "article:publication:copy", meta.operationKey());
            return storedDelivery(publicationId, false).map(StoredDelivery::delivery)
                    .filter(delivery -> delivery.kind() == DeliveryKind.PUBLICATION)
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(observed -> {
                        var source = observed.source().scope();
                        return access.lockDeliveryCopyScopes(principal, source, destination)
                                .then(access.requireWorkspaceAction(principal, destination, ARTICLE_CREATE)).flatMap(snapshot ->
                                        receipts.findCurrent(identity).flatMap(stored -> {
                                            var result = savedSave(stored, digest, meta);
                                            return access.requireRead(principal, new Target(destination, result.articleId()), snapshot)
                                                    .then(replayed(stored, result));
                                        }).switchIfEmpty(Mono.defer(() -> publicCopySnapshot(publicationId, source, generation, articleId)
                                                .flatMap(copy -> applyPublicationCopy(authentication, destination, meta, copy, identity, digest)))));
                    });
        }));
    }

    private Mono<PublicCopySnapshot> publicCopySnapshot(String publicationId, Scope source, long generation, String articleId) {
        return storedDelivery(publicationId, true).map(StoredDelivery::delivery)
                .filter(delivery -> delivery.kind() == DeliveryKind.PUBLICATION && "ACTIVE".equals(delivery.state())
                        && delivery.allowCopy() && ARTICLE.equals(delivery.source().resource().type())
                        && source.equals(delivery.source().scope()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(delivery -> {
                    if (delivery.contentGeneration() != generation || !articleId.equals(delivery.source().resource().resourceId())) {
                        return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    }
                    var target = new Target(source, articleId);
                    return requirePublicCopyScope(source)
                            .then(deliveryPolicies.read(source, true).doOnNext(policy -> ArticleDeliveryService.requireDeliveryRules(
                                    policy.effective(), DeliveryKind.PUBLICATION, DeliveryMode.FIXED, null, PlatformTimes.businessNow(clock), false)))
                            .then(headForDelivery(target, true).filter(DeliveryHead::available)
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))))
                            .then(scoped(target, """
                                    SELECT revision_no FROM arte_article_delivery_item
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND delivery_id = :id
                                      AND content_generation = :generation AND article_id = :article AND revoked = FALSE LIMIT 1 FOR UPDATE
                                    """).bind("id", delivery.id()).bind("generation", generation).mapValue(Long.class).one())
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                            .flatMap(number -> revision(target, number).map(fixed -> new PublicCopySnapshot(delivery, number, fixed)));
                });
    }

    private Mono<Void> requirePublicCopyScope(Scope scope) {
        return database.sql("""
                        SELECT 1 FROM arte_platform_workspace workspace JOIN arte_platform_tenant tenant ON tenant.id = workspace.tenant_id
                        WHERE workspace.tenant_id = :tenant AND workspace.id = :space
                          AND tenant.state = :tenantState AND workspace.state IN (:workspaceStates)
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                .bind("tenantState", TenantStateEnum.ACTIVE.getValue())
                .bind("workspaceStates", List.of(WorkspaceStateEnum.ACTIVE.getValue(), WorkspaceStateEnum.ARCHIVED.getValue()))
                .mapValue(Integer.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).then();
    }

    private Mono<CommandReceipt<SaveReceipt>> applyPublicationCopy(Authentication authentication, Scope destination, CommandMeta meta,
            PublicCopySnapshot copy, CommandIdentity identity, String digest) {
        String operation = ids.nextId();
        Instant accepted = PlatformTimes.businessNow(clock);
        var origin = copy.delivery();
        String original = origin.source().resource().resourceId();
        String canonical = copy.fixed().content().json();
        return Mono.fromCallable(() -> ArticleFileExchangeService.attachmentIds(canonical)).subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(Flux::fromIterable).concatMap(id -> database.sql("""
                                SELECT media_type, payload FROM arte_article_delivery_asset
                                WHERE delivery_id = :id AND content_generation = :generation AND article_id = :article AND attachment_id = :asset
                                """).bind("id", origin.id()).bind("generation", origin.contentGeneration())
                        .bind("article", original).bind("asset", id).map((row, metadata) -> new Binary(
                                "article-image", row.get("media_type", String.class), row.get("payload", byte[].class))).one()
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                        .flatMap(asset -> storePackagedAttachment(authentication, destination,
                                ArticleFileExchangeService.derived(operation, "asset/" + id, meta), asset.name(),
                                asset.mediaType(), asset.bytes()).map(replacement -> Map.entry(id, replacement))), 1)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue).publishOn(Schedulers.boundedElastic())
                .flatMap(attachments -> create(authentication, new Create(ArticleFileExchangeService.derived(operation, "create", meta),
                        destination, null, copy.fixed().snapshot().title(), ArticleFileExchangeService.remapImport(canonical, attachments))))
                .map(CommandReceipt::value)
                .flatMap(saved -> {
                    var target = new Target(destination, saved.articleId());
                    String action = "article:publication:copied";
                    return written(scoped(target, """
                                    INSERT INTO arte_article_public_copy_source (tenant_id, workspace_id, article_id, publication_id,
                                        source_article_id, content_generation, source_revision)
                                    VALUES (:tenant, :space, :article, :publication, :original, :generation, :revision)
                                    """).bind("publication", origin.id()).bind("original", original)
                            .bind("generation", origin.contentGeneration()).bind("revision", copy.revision()), meta)
                            .then(audit(target, identity.actorSubjectId(), action, operation, saved.articleId(), accepted, meta))
                            .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), action, 1,
                                    saved.articleVersion(), accepted, Map.of("resourceId", saved.articleId())))))
                            .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, SAVE_RESULT_SCHEMA,
                                    saved, saved.articleVersion())));
                });
    }

    /**
     * 公开另存使用的交付指针及固定修订。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 20:05 ✾
     */
    private record PublicCopySnapshot(Delivery delivery, long revision, Revision fixed) {
    }

    @Override
    public Mono<Issued> createDelivery(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind, DeliveryMode mode,
                                      Instant expiresAt, String label, List<ItemSelection> selection, boolean allowCopy) {
        if (allowCopy) ArticleDeliveryService.requireSinglePublication(source, kind);
        ArticleDeliveryService.validateSelection(source, mode, selection);
        String name = ArticleDeliveryService.normalizeLabel(label);
        String digest = DefaultCommandExecutor.digest(ArticleDeliveryService.deliveryFields(source, kind, mode, expiresAt, name, selection));
        var scope = source.scope();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:delivery:create", meta.operationKey());
            return access.currentWorkspace(principal, scope)
                    .flatMap(snapshot -> requireDeliveryChange(principal, snapshot, source, kind).thenReturn(snapshot))
                    .flatMap(snapshot -> receipts.findCurrent(identity).flatMap(stored -> {
                        if (!(stored.receipt().value() instanceof Delivery prior)) {
                            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
                        }
                        if (allowCopy != prior.allowCopy()) {
                            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                        }
                        return replayDeliveryReceipt(stored, source, kind, prior.id(), digest, meta)
                                .map(receipt -> new Issued(receipt, null));
                    }).switchIfEmpty(Mono.defer(() -> applyDeliveryCreate(principal, snapshot, source, kind, mode, expiresAt, name,
                            selection, allowCopy, identity, meta, digest))));
        }));
    }

    private Mono<Issued> applyDeliveryCreate(Principal principal, WorkspaceSnapshot snapshot, Container source, DeliveryKind kind,
                                             DeliveryMode mode, Instant expiresAt, String label, List<ItemSelection> selection,
                                             boolean allowCopy, CommandIdentity identity, CommandMeta meta, String digest) {
        var scope = source.scope();
        if (snapshot.workspace().state() != WorkspaceStateEnum.ACTIVE) return Mono.error(new ArticleFailure(NOT_FOUND));
        Instant now = PlatformTimes.businessNow(clock);
        return deliveryPolicies.read(scope, true).doOnNext(policy ->
                        ArticleDeliveryService.requireDeliveryRules(policy.effective(), kind, mode, expiresAt, now, true))
                .then(database.sql("""
                        SELECT id FROM arte_article_delivery
                        WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                          AND kind = :kind AND state = 'ACTIVE' ORDER BY id LIMIT 100 FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                        .bind("sourceKind", source.resource().type().value()).bind("source", source.resource().resourceId())
                        .bind("kind", kind.name()).mapValue(String.class).all().count())
                .flatMap(active -> {
                    if (active >= 100 || kind == DeliveryKind.PUBLICATION && active != 0) {
                        return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    }
                    String operation = ids.nextId();
                    String secret = kind == DeliveryKind.LINK ? ArticleDeliveryService.randomSecret() : null;
                    var view = new Delivery(ids.nextId(), source, kind, mode, "ACTIVE", 0, 1, expiresAt, label, now,
                            null, List.of(), false, allowCopy);
                    return insertDelivery(view, principal.subjectId(), secret, meta)
                            .then(writeDeliverySnapshot(principal, snapshot, view, selection))
                            .then(kind == DeliveryKind.PUBLICATION ? projections.publicDelivery(scope, view.id(), 0, now) : Mono.empty())
                            .then(audit(scope, principal.subjectId(), "article:delivery:created", operation, view.id(), now, meta))
                            .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), "article:delivery:created", 1,
                                    0, now, Map.of("resourceId", view.id())))))
                            .then(Mono.defer(() -> save(identity, digest, meta, operation, now, DELIVERY_RESULT, view, 0)))
                            .map(receipt -> new Issued(receipt, secret));
                });
    }

    private Mono<Void> insertDelivery(Delivery view, String owner, String secret, CommandMeta meta) {
        var insert = deliveryKey(view.source(), view.kind(), view.id(), """
                        INSERT INTO arte_article_delivery (id, tenant_id, workspace_id, source_kind, source_id, kind, state, mode, mode_epoch,
                            version, content_generation, credential_generation, secret_digest, expires_at, label, owner_id, follow_actor,
                            published_at, updated_at, allow_copy)
                        VALUES (:id, :tenant, :space, :sourceKind, :source, :kind, 'ACTIVE', :mode, 0, 0, 1, 0,
                            :digest, :expiry, :label, :owner, :follow, :published, :now, :copy)
                        """).bind("mode", view.mode().name()).bind("label", view.label()).bind("owner", owner)
                .bind("now", view.updatedAt()).bind("copy", view.allowCopy());
        insert = secret == null ? insert.bindNull("digest", String.class) : insert.bind("digest", ArticleDeliveryService.digest(secret));
        insert = view.expiresAt() == null ? insert.bindNull("expiry", Instant.class) : insert.bind("expiry", view.expiresAt());
        insert = view.mode() == DeliveryMode.FOLLOW ? insert.bind("follow", owner) : insert.bindNull("follow", String.class);
        insert = view.kind() == DeliveryKind.PUBLICATION ? insert.bind("published", view.updatedAt()) : insert.bindNull("published", Instant.class);
        return written(insert, meta);
    }

    private Mono<Void> writeDeliverySnapshot(Principal principal, WorkspaceSnapshot snapshot, Delivery view, List<ItemSelection> selection) {
        var source = view.source();
        var scope = source.scope();
        return Mono.defer(() -> {
            var bytes = new AtomicLong();
            return Flux.fromIterable(selection).index().concatMap(entry -> {
                var item = entry.getT2();
                return previewDeliveryItem(principal, snapshot, source, view.kind(), item, true).flatMap(current -> {
                    var insert = database.sql("""
                                    INSERT INTO arte_article_delivery_item (tenant_id, workspace_id, delivery_id, content_generation,
                                        article_id, revision_no, position_no, relation_generation, revoked)
                                    VALUES (:tenant, :space, :id, :generation, :article, :revision, :position, :relation, FALSE)
                                    """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("id", view.id())
                            .bind("generation", view.contentGeneration()).bind("article", current.articleId())
                            .bind("revision", current.revisionNo()).bind("position", Math.toIntExact(entry.getT1()));
                    insert = item.relationGeneration() == null ? insert.bindNull("relation", Long.class) : insert.bind("relation", item.relationGeneration());
                    return insert.then().thenMany(Flux.fromIterable(current.attachments()).concatMap(attachment ->
                            writeDeliveryAsset(view, new Target(scope, current.articleId()), current.revisionNo(), attachment, bytes), 1)).then();
                });
            }, 1).then();
        });
    }

    private Mono<Void> writeDeliveryAsset(Delivery view, Target article, long revision, String attachment, AtomicLong total) {
        return linkedRevisionAttachment(article, revision, attachment).flatMap(file -> {
            if (file.size() > ArticleAttachmentService.packagedLimit(file.mediaType())) {
                return Mono.error(new ArticleFailure(LIMIT_EXCEEDED));
            }
            var target = new Target(article.scope(), attachment);
            return attachmentDownload.range(target, file, 0, file.size()).publishOn(Schedulers.boundedElastic(), 1)
                    .collect(() -> new ByteArrayOutputStream(Math.toIntExact(file.size())), ByteArrayOutputStream::writeBytes)
                    .map(ByteArrayOutputStream::toByteArray).map(payload -> {
                        if (!ContentDigests.sha256(payload).equals(file.digest())) throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                        var derivative = ArticleDeliveryService.raster(new Binary(file.name(), file.mediaType(), payload));
                        ArticleDeliveryService.requireDerivativeBudget(total.addAndGet(derivative.bytes().length));
                        return derivative;
                    }).flatMap(derivative -> database.sql("""
                                    INSERT INTO arte_article_delivery_asset (delivery_id, content_generation, article_id, attachment_id, media_type, payload)
                                    VALUES (:id, :generation, :article, :attachment, :media, :bytes)
                                    """).bind("id", view.id()).bind("generation", view.contentGeneration()).bind("article", article.articleId())
                            .bind("attachment", attachment).bind("media", derivative.mediaType())
                            .bind("bytes", ByteBuffer.wrap(derivative.bytes())).then());
        });
    }

    @Override
    public Mono<Issued> updateDelivery(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind,
                                      String id, long expected, DeliveryMode mode, List<ItemSelection> selection, String itemId) {
        ArticleContracts.resourceId(id);
        ArticleContracts.version(expected);
        if (itemId != null) ArticleContracts.resourceId(itemId);
        ArticleDeliveryService.validateSelection(source, DeliveryMode.FIXED, selection);
        String command = "article:delivery:update";
        String digest = DefaultCommandExecutor.digest(
                ArticleDeliveryService.changeFields(source, kind, id, expected, "update", mode, selection, itemId, null));
        var scope = source.scope();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    command, meta.operationKey());
            return access.currentWorkspace(principal, scope)
                    .flatMap(snapshot -> requireDeliveryChange(principal, snapshot, source, kind).thenReturn(snapshot))
                    .flatMap(snapshot -> receipts.findCurrent(identity).flatMap(stored -> replayDeliveryReceipt(stored, source, kind, id, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> applyDeliveryUpdate(principal, snapshot, source, kind, id, expected,
                                    mode, selection, identity, meta, digest))))
                    .map(receipt -> new Issued(receipt, null));
        }));
    }

    private Mono<CommandReceipt<Delivery>> applyDeliveryUpdate(Principal principal, WorkspaceSnapshot snapshot, Container source,
            DeliveryKind kind, String id, long expected, DeliveryMode mode, List<ItemSelection> selection,
            CommandIdentity identity, CommandMeta meta, String digest) {
        return lockedDelivery(source, kind, id).flatMap(previous -> {
            if (previous.version() != expected || !"ACTIVE".equals(previous.state())) {
                return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            }
            if (snapshot.workspace().state() != WorkspaceStateEnum.ACTIVE) return Mono.error(new ArticleFailure(NOT_FOUND));
            Instant now = PlatformTimes.businessNow(clock);
            var scope = source.scope();
            long version = Math.incrementExact(expected);
            ArticleContracts.version(version);
            long generation = Math.incrementExact(previous.contentGeneration());
            var next = new Delivery(id, source, kind, previous.mode(), previous.state(), version, generation, previous.expiresAt(),
                    previous.label(), now, null, List.of(), false, previous.allowCopy());
            String operation = ids.nextId();
            return deliveryPolicies.read(scope, true).doOnNext(policy -> ArticleDeliveryService.requireDeliveryRules(
                            policy.effective(), kind, Objects.requireNonNullElse(mode, previous.mode()), previous.expiresAt(), now, false))
                    .then(advanceDeliverySnapshot(next, expected, 1))
                    .then(writeDeliverySnapshot(principal, snapshot, next, selection))
                    .then(kind == DeliveryKind.PUBLICATION ? projections.publicDelivery(scope, id, version, now) : Mono.empty())
                    .then(audit(scope, identity.actorSubjectId(), identity.commandType(), operation, id, now, meta))
                    .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), identity.commandType(), 1,
                            version, now, Map.of("resourceId", id)))))
                    .then(Mono.defer(() -> save(identity, digest, meta, operation, now, DELIVERY_RESULT, next, version)));
        });
    }

    private Mono<Void> advanceDeliverySnapshot(Delivery next, long expected, int epochDelta) {
        return changedOne(deliveryKey(next.source(), next.kind(), next.id(), """
                        UPDATE arte_article_delivery SET published_at = CASE WHEN kind = 'PUBLICATION' THEN :now ELSE published_at END,
                            version = :version, content_generation = :generation, mode_epoch = mode_epoch + :epoch, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                          AND kind = :kind AND id = :id AND version = :expected AND state = 'ACTIVE'
                        """).bind("now", next.updatedAt()).bind("version", next.version()).bind("generation", next.contentGeneration())
                .bind("epoch", epochDelta).bind("expected", expected));
    }

    @Scheduled(fixedDelay = 3000)
    public Mono<Void> followDeliveryCandidates() {
        if (!attachmentsEnabled) return Mono.empty();
        return Mono.defer(() -> database.sql("""
                        SELECT delivery_id, mode_epoch, revision_no, state FROM arte_article_delivery_candidate
                        WHERE state = 'PENDING' ORDER BY updated_at, delivery_id LIMIT 12
                        """).map((row, metadata) -> deliveryCandidate(row)).all().collectList().flatMapMany(Flux::fromIterable)
                .concatMap(this::processDeliveryCandidate, 1).then());
    }

    Mono<Void> processDeliveryCandidate(Candidate candidate) {
        return transactions.readOnly(() -> storedDelivery(candidate.deliveryId(), false)).flatMap(observed -> {
            if (!observed.matches(candidate)) {
                return transactions.required(() -> finishDeliveryCandidate(candidate, "CANCELLED").then());
            }
            return transactions.readOnly(() -> deliverySubmitters(observed.delivery(), candidate))
                    .flatMap(submitters -> transactions.required(() -> applyFollowDelivery(observed, candidate, submitters)));
        }).onErrorResume(RuntimeException.class, failure -> {
            String state = failure instanceof ArticleFailure || failure instanceof PlatformException
                    || failure instanceof AccessDeniedException ? "NEEDS_CONFIRMATION" : "FAILED";
            return transactions.required(() -> finishDeliveryCandidate(candidate, state).then());
        });
    }

    private Mono<Void> applyFollowDelivery(StoredDelivery observed, Candidate candidate, List<String> submitters) {
        var involved = new ArrayList<>(submitters);
        involved.add(observed.follower());
        var delivery = observed.delivery();
        var scope = delivery.source().scope();
        return identities.lockCurrentSubjects(involved).flatMap(principals -> {
            if (involved.stream().anyMatch(subject -> principals.get(subject) == null
                    || principals.get(subject).status() != PrincipalStatusEnum.ACTIVE)) {
                return Mono.error(new ArticleFailure(ACCESS_DENIED));
            }
            var follower = principals.get(observed.follower());
            return access.currentWorkspace(follower, scope).flatMap(snapshot ->
                    requireMatchingFollowCandidate(observed, candidate).then(Mono.defer(() -> {
                        if (snapshot.workspace().state() != WorkspaceStateEnum.ACTIVE) return Mono.error(new ArticleFailure(NOT_FOUND));
                        Instant now = PlatformTimes.businessNow(clock);
                        var source = delivery.source();
                        var selection = new ItemSelection(source.resource().resourceId(), candidate.revisionNo(), null);
                        var kind = delivery.kind();
                        var checks = deliveryPolicies.read(scope, true).doOnNext(policy -> ArticleDeliveryService.requireDeliveryRules(
                                        policy.effective(), kind, DeliveryMode.FOLLOW, delivery.expiresAt(), now, false))
                                .then(requireDeliveryChange(follower, snapshot, source, kind));
                        return checks.thenMany(Flux.fromIterable(submitters).filter(subject -> !subject.equals(follower.subjectId()))
                                        .concatMap(subject -> access.currentWorkspace(principals.get(subject), scope)
                                                .flatMap(member -> previewDeliveryItem(principals.get(subject), member, source, kind, selection, true)), 1))
                                .then(commitFollowDelivery(follower, snapshot, delivery, candidate, selection, now));
                    })));
        });
    }

    private Mono<Void> requireMatchingFollowCandidate(StoredDelivery observed, Candidate candidate) {
        return storedDelivery(candidate.deliveryId(), true).filter(current -> current.matches(candidate)
                        && observed.delivery().version() == current.delivery().version()
                        && observed.follower().equals(current.follower()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .then(database.sql("""
                                SELECT delivery_id, mode_epoch, revision_no, state FROM arte_article_delivery_candidate
                                WHERE delivery_id = :id FOR UPDATE
                                """).bind("id", candidate.deliveryId()).map((row, metadata) -> deliveryCandidate(row)).one())
                .filter(candidate::equals).switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    private Mono<Void> commitFollowDelivery(Principal follower, WorkspaceSnapshot snapshot, Delivery previous, Candidate candidate,
                                            ItemSelection selection, Instant now) {
        long version = Math.incrementExact(previous.version());
        ArticleContracts.version(version);
        var source = previous.source();
        var scope = source.scope();
        var next = new Delivery(previous.id(), source, previous.kind(), previous.mode(), previous.state(), version,
                Math.incrementExact(previous.contentGeneration()), previous.expiresAt(), previous.label(), now,
                null, List.of(), false, previous.allowCopy());
        String operation = ids.nextId();
        String action = "article:delivery:followed";
        return writeDeliverySnapshot(follower, snapshot, next, List.of(selection))
                .then(advanceDeliverySnapshot(next, previous.version(), 0))
                .then(previous.kind() == DeliveryKind.PUBLICATION ? projections.publicDelivery(scope, previous.id(), version, now) : Mono.empty())
                .then(finishDeliveryCandidate(candidate, "APPLIED").filter(rows -> rows == 1)
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))))
                .then(audit(scope, follower.subjectId(), action, operation, previous.id(), now, new CommandMeta(operation, operation)))
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                        action, 1, version, now, Map.of("resourceId", previous.id())))));
    }

    private Mono<List<String>> deliverySubmitters(Delivery previous, Candidate candidate) {
        var scope = previous.source().scope();
        String article = previous.source().resource().resourceId();
        return database.sql("""
                        SELECT revision_no FROM arte_article_delivery_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND delivery_id = :id
                          AND content_generation = :generation AND article_id = :article AND revoked = FALSE
                        ORDER BY position_no LIMIT 1
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("id", previous.id())
                .bind("generation", previous.contentGeneration()).bind("article", article).mapValue(Long.class).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(since -> {
                    long length = candidate.revisionNo() - since;
                    if (length <= 0 || length > 100) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    return scoped(new Target(scope, article), """
                                    SELECT created_by, origin_kind FROM arte_article_revision
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                                      AND revision_no > :since AND revision_no <= :until ORDER BY revision_no
                                    """).bind("since", since).bind("until", candidate.revisionNo())
                            .map((row, metadata) -> {
                                if (!ArticleDeliveryService.isFollowOrigin(row.get("origin_kind", String.class))) {
                                    throw new ArticleFailure(ACCESS_DENIED);
                                }
                                return row.get("created_by", String.class);
                            }).all().collectList().filter(subjects -> subjects.size() == length)
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                            .map(subjects -> subjects.stream().distinct().toList());
                });
    }

    private Mono<StoredDelivery> storedDelivery(String id, boolean lock) {
        return database.sql("""
                        SELECT tenant_id, workspace_id, source_kind, source_id, kind, mode, state, version, content_generation,
                               expires_at, label, updated_at, allow_copy, mode_epoch, follow_actor
                        FROM arte_article_delivery WHERE id = :id
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", id).map((row, metadata) -> {
                    var scope = new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class));
                    var source = new Container(scope, new ResourceRef(scope.tenantId(), new ResourceType(row.get("source_kind", String.class)),
                            row.get("source_id", String.class)));
                    var delivery = new Delivery(id, source, DeliveryKind.valueOf(row.get("kind", String.class)),
                            DeliveryMode.valueOf(row.get("mode", String.class)), row.get("state", String.class),
                            row.get("version", Long.class), row.get("content_generation", Long.class), row.get("expires_at", Instant.class),
                            row.get("label", String.class), row.get("updated_at", Instant.class), null, List.of(), false,
                            Boolean.TRUE.equals(row.get("allow_copy", Boolean.class)));
                    return new StoredDelivery(delivery, row.get("mode_epoch", Long.class), row.get("follow_actor", String.class));
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Long> finishDeliveryCandidate(Candidate candidate, String state) {
        return database.sql("""
                        UPDATE arte_article_delivery_candidate SET state = :state, updated_at = :now
                        WHERE delivery_id = :id AND mode_epoch = :epoch AND revision_no = :revision AND state = 'PENDING'
                        """).bind("state", state).bind("now", PlatformTimes.businessNow(clock)).bind("id", candidate.deliveryId())
                .bind("epoch", candidate.epoch()).bind("revision", candidate.revisionNo()).fetch().rowsUpdated();
    }

    private static Candidate deliveryCandidate(io.r2dbc.spi.Row row) {
        return new Candidate(row.get("delivery_id", String.class), row.get("mode_epoch", Long.class),
                row.get("revision_no", Long.class), row.get("state", String.class));
    }

    /**
     * 交付指针、模式代次及跟随主体。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 20:05 ✾
     */
    private record StoredDelivery(Delivery delivery, long epoch, String follower) {
        boolean matches(Candidate candidate) {
            return follower != null && epoch == candidate.epoch() && delivery.mode() == DeliveryMode.FOLLOW
                    && "ACTIVE".equals(delivery.state()) && ARTICLE.equals(delivery.source().resource().type());
        }
    }

    @Override
    public Mono<Issued> changeDeliverySettings(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind, String id,
                                               long expected, String operation, DeliveryMode mode, List<ItemSelection> selection,
                                               String itemId, Boolean allowCopy) {
        ArticleContracts.resourceId(id);
        ArticleContracts.version(expected);
        if (itemId != null) ArticleContracts.resourceId(itemId);
        String type = switch (operation) {
            case "rotate" -> "article:delivery:rotate";
            case "setCopy" -> "article:delivery:set-copy";
            case "setMode" -> "article:delivery:set-mode";
            default -> throw new IllegalArgumentException("unknown delivery settings operation");
        };
        if ("setMode".equals(operation) && mode == null) throw new IllegalArgumentException("mode required");
        String digest = DefaultCommandExecutor.digest(
                ArticleDeliveryService.changeFields(source, kind, id, expected, operation, mode, selection, itemId, allowCopy));
        var scope = source.scope();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    type, meta.operationKey());
            return access.requireWorkspaceAction(principal, scope, WORKSPACE_READ)
                    .flatMap(snapshot -> requireDeliveryChange(principal, snapshot, source, kind).thenReturn(snapshot))
                    .flatMap(snapshot -> receipts.findCurrent(identity).flatMap(stored -> replayDeliveryReceipt(stored, source, kind, id, digest, meta)
                                    .map(receipt -> new Issued(receipt, null)))
                            .switchIfEmpty(Mono.defer(() -> applyDeliverySettings(principal, snapshot, source, kind, id, expected,
                                    operation, mode, allowCopy, identity, meta, digest))));
        }));
    }

    private Mono<Void> requireDeliveryChange(Principal principal, WorkspaceSnapshot snapshot, Container source, DeliveryKind kind) {
        var ref = source.resource();
        if (!ARTICLE.equals(ref.type())) return access.requireDeliveryContainer(principal, snapshot, ref, true);
        var action = kind == DeliveryKind.LINK ? ARTICLE_LINK_CREATE : ARTICLE_PUBLISH;
        return access.requireResourceAction(principal, snapshot, ref, ARTICLE_READ)
                .then(access.requireResourceAction(principal, snapshot, ref, action));
    }

    private Mono<Issued> applyDeliverySettings(Principal principal, WorkspaceSnapshot snapshot, Container source, DeliveryKind kind,
                                               String id, long expected, String operation, DeliveryMode mode, Boolean allowCopy,
                                               CommandIdentity identity, CommandMeta meta, String digest) {
        return lockedDelivery(source, kind, id).flatMap(previous -> {
            if (previous.version() != expected || !"ACTIVE".equals(previous.state())) {
                return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            }
            Instant now = PlatformTimes.businessNow(clock);
            Mono<Void> policy = Mono.empty();
            if (!("setCopy".equals(operation) && Boolean.FALSE.equals(allowCopy))) {
                if (snapshot.workspace().state() != WorkspaceStateEnum.ACTIVE) return Mono.error(new ArticleFailure(NOT_FOUND));
                DeliveryMode selected = "setCopy".equals(operation) ? DeliveryMode.FIXED : Objects.requireNonNullElse(mode, previous.mode());
                policy = deliveryPolicies.read(source.scope(), true).doOnNext(current -> ArticleDeliveryService.requireDeliveryRules(
                        current.effective(), kind, selected, previous.expiresAt(), now, false)).then();
            }
            return policy.then(Mono.defer(() -> {
                var checked = "setMode".equals(operation) && mode == DeliveryMode.FOLLOW
                        ? requireFollowItem(principal, snapshot, previous) : Mono.<Void>empty();
                return checked.then(Mono.defer(() -> writeDeliverySettings(previous, operation, mode, allowCopy, identity, meta, digest, now)));
            }));
        });
    }

    private Mono<Void> requireFollowItem(Principal principal, WorkspaceSnapshot snapshot, Delivery delivery) {
        var source = delivery.source();
        if (!ARTICLE.equals(source.resource().type())) return Mono.error(new IllegalArgumentException("follow requires a single article"));
        return database.sql("""
                        SELECT article_id, revision_no, relation_generation FROM arte_article_delivery_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND delivery_id = :id
                          AND content_generation = :generation AND revoked = FALSE ORDER BY position_no LIMIT 1 FOR UPDATE
                        """).bind("tenant", source.scope().tenantId()).bind("space", source.scope().workspaceId())
                .bind("id", delivery.id()).bind("generation", delivery.contentGeneration())
                .map((row, metadata) -> new ItemSelection(row.get("article_id", String.class), row.get("revision_no", Long.class),
                        row.get("relation_generation", Long.class))).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(item -> previewDeliveryItem(principal, snapshot, source, delivery.kind(), item, true)).then();
    }

    private Mono<Issued> writeDeliverySettings(Delivery previous, String action, DeliveryMode mode, Boolean allowCopy,
                                               CommandIdentity identity, CommandMeta meta, String digest, Instant now) {
        boolean rotate = "rotate".equals(action);
        boolean changeMode = "setMode".equals(action);
        var source = previous.source();
        var kind = previous.kind();
        var scope = source.scope();
        if (rotate && kind != DeliveryKind.LINK) return Mono.error(new IllegalArgumentException("only links have credentials"));
        long version = Math.incrementExact(previous.version());
        ArticleContracts.version(version);
        String secret = rotate ? ArticleDeliveryService.randomSecret() : null;
        boolean copy = "setCopy".equals(action) ? Boolean.TRUE.equals(allowCopy) : previous.allowCopy();
        DeliveryMode nextMode = changeMode ? mode : previous.mode();
        String follower = changeMode && nextMode == DeliveryMode.FOLLOW ? identity.actorSubjectId() : null;
        String operation = ids.nextId();
        var view = new Delivery(previous.id(), source, kind, nextMode, previous.state(), version, previous.contentGeneration(),
                previous.expiresAt(), previous.label(), now, null, List.of(), false, copy);
        var update = deliveryKey(source, kind, previous.id(), """
                        UPDATE arte_article_delivery SET version = :version, mode = :mode, mode_epoch = mode_epoch + :epoch,
                            credential_generation = credential_generation + :rotation, secret_digest = COALESCE(:digest, secret_digest),
                            allow_copy = :copy, follow_actor = CASE WHEN :changeMode = 1 THEN :follower ELSE follow_actor END, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                          AND kind = :kind AND id = :id AND version = :expected AND state = 'ACTIVE'
                        """).bind("version", version).bind("rotation", rotate ? 1 : 0).bind("copy", copy)
                .bind("mode", nextMode.name()).bind("epoch", rotate || changeMode ? 1 : 0).bind("changeMode", changeMode ? 1 : 0)
                .bind("now", now).bind("expected", previous.version());
        update = follower == null ? update.bindNull("follower", String.class) : update.bind("follower", follower);
        update = secret == null ? update.bindNull("digest", String.class) : update.bind("digest", ArticleDeliveryService.digest(secret));
        return changedOne(update)
                .then(kind == DeliveryKind.PUBLICATION ? projections.publicDelivery(scope, previous.id(), version, now) : Mono.empty())
                .then(audit(scope, identity.actorSubjectId(), identity.commandType(), operation, previous.id(), now, meta))
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), identity.commandType(), 1, version,
                        now, Map.of("resourceId", previous.id())))))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, now, DELIVERY_RESULT, view, version)))
                .map(receipt -> new Issued(receipt, secret));
    }

    @Override
    public Mono<Issued> revokeDelivery(Authentication authentication, CommandMeta meta, Container source, DeliveryKind kind, String id,
                                       long expected, boolean singleItem, DeliveryMode mode, List<ItemSelection> selection, String itemId) {
        ArticleContracts.resourceId(id);
        ArticleContracts.version(expected);
        if (itemId != null) ArticleContracts.resourceId(itemId);
        String operation = singleItem ? "revokeItem" : "revoke";
        String type = singleItem ? "article:delivery:revoke-item" : "article:delivery:revoke";
        String digest = DefaultCommandExecutor.digest(
                ArticleDeliveryService.changeFields(source, kind, id, expected, operation, mode, selection, itemId, null));
        var scope = source.scope();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    type, meta.operationKey());
            return access.requireWorkspaceAction(principal, scope, WORKSPACE_READ)
                    .flatMap(snapshot -> requireDeliveryRevoke(principal, snapshot, source, kind, singleItem ? itemId : null))
                    .then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayDeliveryReceipt(stored, source, kind, id, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> applyDeliveryRevoke(source, kind, id, expected, singleItem, itemId, identity, meta, digest)))
                    .map(receipt -> new Issued(receipt, null));
        }));
    }

    private Mono<Void> requireDeliveryRevoke(Principal principal, WorkspaceSnapshot snapshot, Container source, DeliveryKind kind,
                                               String item) {
        var action = kind == DeliveryKind.LINK ? ARTICLE_LINK_REVOKE : ARTICLE_WITHDRAW;
        var ref = source.resource();
        if (item != null) {
            return access.requireResourceAction(principal, snapshot, new ResourceRef(source.scope().tenantId(), ARTICLE, item), action);
        }
        if (ARTICLE.equals(ref.type())) return access.requireResourceAction(principal, snapshot, ref, action);
        return access.requireShareReduction(principal, source.scope(), ref).then();
    }

    private Mono<CommandReceipt<Delivery>> replayDeliveryReceipt(StoredCommandReceipt stored, Container source, DeliveryKind kind, String id,
                                                                   String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!DELIVERY_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Delivery value) || !id.equals(value.id()) || !source.equals(value.source())
                || kind != value.kind() || value.version() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, value);
    }

    private Mono<CommandReceipt<Delivery>> applyDeliveryRevoke(Container source, DeliveryKind kind, String id, long expected,
                                                                   boolean singleItem, String itemId, CommandIdentity identity,
                                                                   CommandMeta meta, String digest) {
        return lockedDelivery(source, kind, id).flatMap(previous -> {
            if (previous.version() != expected || !"ACTIVE".equals(previous.state())
                    || singleItem && (itemId == null || ARTICLE.equals(source.resource().type()))) {
                return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            }
            long version = Math.incrementExact(expected);
            ArticleContracts.version(version);
            var scope = source.scope();
            String operation = ids.nextId();
            Instant now = PlatformTimes.businessNow(clock);
            String state = singleItem ? "ACTIVE" : "REVOKED";
            var next = new Delivery(id, source, kind, previous.mode(), state, version, previous.contentGeneration(),
                    previous.expiresAt(), previous.label(), now, null, List.of(), false, previous.allowCopy());
            var revokeItem = !singleItem ? Mono.<Void>empty() : changedOne(database.sql("""
                        UPDATE arte_article_delivery_item SET revoked = TRUE
                        WHERE tenant_id = :tenant AND workspace_id = :space AND delivery_id = :id AND content_generation = :generation
                          AND article_id = :item AND revoked = FALSE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("id", id)
                    .bind("generation", previous.contentGeneration()).bind("item", itemId));
            return revokeItem.then(changedOne(deliveryKey(source, kind, id, """
                            UPDATE arte_article_delivery SET state = :state, version = :version, mode_epoch = mode_epoch + 1,
                                credential_generation = credential_generation + :rotate, updated_at = :now
                            WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                              AND kind = :kind AND id = :id AND version = :expected AND state = 'ACTIVE'
                            """).bind("state", state).bind("version", version).bind("rotate", singleItem ? 0 : 1)
                            .bind("now", now).bind("expected", expected)))
                    .then(kind == DeliveryKind.PUBLICATION ? projections.publicDelivery(scope, id, version, now) : Mono.empty())
                    .then(audit(scope, identity.actorSubjectId(), identity.commandType(), operation, id, now, meta))
                    .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), identity.commandType(), 1,
                            version, now, Map.of("resourceId", id)))))
                    .then(Mono.defer(() -> save(identity, digest, meta, operation, now, DELIVERY_RESULT, next, version)));
        });
    }

    private Mono<Delivery> lockedDelivery(Container source, DeliveryKind kind, String id) {
        return deliveryKey(source, kind, id, """
                        SELECT mode, state, version, content_generation, expires_at, label, updated_at, allow_copy FROM arte_article_delivery
                        WHERE tenant_id = :tenant AND workspace_id = :space AND source_kind = :sourceKind AND source_id = :source
                          AND kind = :kind AND id = :id FOR UPDATE
                        """).map((row, metadata) -> new Delivery(id, source, kind, DeliveryMode.valueOf(row.get("mode", String.class)),
                        row.get("state", String.class), row.get("version", Long.class), row.get("content_generation", Long.class),
                        row.get("expires_at", Instant.class), row.get("label", String.class), row.get("updated_at", Instant.class),
                        null, List.of(), false, Boolean.TRUE.equals(row.get("allow_copy", Boolean.class)))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private DatabaseClient.GenericExecuteSpec deliveryKey(Container source, DeliveryKind kind, String id, String sql) {
        return database.sql(sql).bind("tenant", source.scope().tenantId()).bind("space", source.scope().workspaceId())
                .bind("sourceKind", source.resource().type().value()).bind("source", source.resource().resourceId())
                .bind("kind", kind.name()).bind("id", id);
    }

    Mono<Preview> deliveryPreview(Principal principal, Container source, DeliveryKind kind, DeliveryMode mode,
                                   Instant expiresAt, List<ItemSelection> selection) {
        ArticleDeliveryService.validateSelection(source, mode, selection);
        return deliveryWorkspace(principal, source).flatMap(snapshot -> {
            if (snapshot.workspace().state() != WorkspaceStateEnum.ACTIVE) return Mono.error(new ArticleFailure(NOT_FOUND));
            return deliveryPolicies.read(source.scope(), false).flatMap(policy -> {
                var effective = policy.effective();
                ArticleDeliveryService.requireDeliveryRules(effective, kind, mode, expiresAt, PlatformTimes.businessNow(clock), true);
                return requireDeliverySource(principal, snapshot, source, kind)
                        .thenMany(Flux.fromIterable(selection).concatMap(item ->
                                previewDeliveryItem(principal, snapshot, source, kind, item, false), 1))
                        .collectList().map(items -> new Preview(items, effective.tenantVersion(), effective.workspaceVersion()));
            });
        }).onErrorMap(PlatformException.class, R2dbcArticleRevisionCommands::deliveryReadFailure);
    }

    Mono<List<DeliveryOption>> deliveryOptions(Principal principal, Container source, DeliveryKind kind) {
        return deliveryWorkspace(principal, source).flatMap(snapshot ->
                requireDeliverySource(principal, snapshot, source, kind).then(Mono.defer(() -> {
                    if (ARTICLE.equals(source.resource().type())) return Mono.just(List.<DeliveryOption>of());
                    return sharing.relations(source, false, 1000).flatMapMany(Flux::fromIterable)
                            .concatMap(relation -> deliveryOption(principal, snapshot, source, kind, relation.articleId(), relation.generation()), 1)
                            .take(100).collectList();
                }))).onErrorMap(PlatformException.class, R2dbcArticleRevisionCommands::deliveryReadFailure);
    }

    private Mono<WorkspaceSnapshot> deliveryWorkspace(Principal principal, Container source) {
        return access.displayWorkspaces(principal, Set.of(source.scope()))
                .flatMap(snapshots -> snapshots.getOrDefault(source.scope(), Mono.empty()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> requireDeliverySource(Principal principal, WorkspaceSnapshot snapshot, Container source, DeliveryKind kind) {
        var ref = source.resource();
        if (!ARTICLE.equals(ref.type())) return access.requireDeliveryContainer(principal, snapshot, ref, false);
        var action = kind == DeliveryKind.LINK ? ARTICLE_LINK_CREATE : ARTICLE_PUBLISH;
        return access.requireActionsInSnapshot(principal, new Target(source.scope(), ref.resourceId()), snapshot, List.of(action));
    }

    private Mono<DeliveryOption> deliveryOption(Principal principal, WorkspaceSnapshot snapshot, Container source,
                                                 DeliveryKind kind, String articleId, long generation) {
        var target = new Target(source.scope(), articleId);
        return access.requireReadInSnapshot(principal, target, snapshot).thenReturn(true)
                .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                        ? Mono.empty() : Mono.error(failure))
                .flatMap(allowed -> headForDelivery(target, false))
                .flatMap(head -> previewDeliveryItem(principal, snapshot, source, kind,
                                new ItemSelection(articleId, head.revision(), generation), false).hasElement()
                        .onErrorReturn(ArticleFailure.class, false).onErrorReturn(PlatformException.class, false)
                        .map(eligible -> new DeliveryOption(articleId, head.revision(), generation, head.title(), eligible)));
    }

    private Mono<DeliveredArticle> previewDeliveryItem(Principal principal, WorkspaceSnapshot snapshot, Container source, DeliveryKind kind,
                                                       ItemSelection item, boolean lock) {
        var target = new Target(source.scope(), item.articleId());
        var action = kind == DeliveryKind.LINK ? ARTICLE_LINK_CREATE : ARTICLE_PUBLISH;
        return access.requireActions(principal, target, snapshot, List.of(ARTICLE_READ, ARTICLE_EXPORT, action), lock)
                .then(headForDelivery(target, lock)).flatMap(head -> {
                    if (!head.available()) return Mono.error(new ArticleFailure(ACCESS_DENIED));
                    var relation = ARTICLE.equals(source.resource().type()) ? Mono.<Void>empty()
                            : sharing.relationGeneration(source, item.articleId(), lock).filter(generation -> generation.equals(item.relationGeneration()))
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
                    return relation.then(revision(target, item.revisionNo(), lock))
                            .flatMap(fixed -> requireDeliveryReview(target, kind, item.revisionNo(), lock).thenReturn(fixed))
                            .publishOn(Schedulers.boundedElastic()).map(fixed -> {
                                String canonical = fixed.content().json();
                                ArticleDeliveryService.validatePublicContent(canonical);
                                return new DeliveredArticle(item.articleId(), item.revisionNo(), fixed.snapshot().title(), head.author(),
                                        canonical, List.copyOf(ArticleFileExchangeService.attachmentIds(canonical)));
                            });
                });
    }

    private Mono<Void> requireDeliveryReview(Target target, DeliveryKind kind, long revision, boolean lock) {
        if (!governanceEnabled || kind != DeliveryKind.PUBLICATION) return Mono.empty();
        return database.sql("SELECT profile_json FROM arte_article_writing_profile WHERE id = :id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", ArticleGovernanceStore.profileId(target.scope(), null)).mapValue(String.class).one()
                .filter(saved -> ArticleGovernanceStore.readProfile(saved, WorkspaceTerms.class).requireApprovedPublicRevision())
                .flatMap(ignored -> scoped(target, """
                                SELECT id FROM arte_article_review WHERE tenant_id = :tenant AND workspace_id = :space
                                  AND article_id = :article AND revision_no = :revision AND state = 'APPROVED' LIMIT 1
                                """ + (lock ? " FOR UPDATE" : "")).bind("revision", revision).mapValue(String.class).one()
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(REVIEW_REQUIRED))))
                .then();
    }

    private Mono<DeliveryHead> headForDelivery(Target target, boolean lock) {
        return scoped(target, """
                        SELECT current_revision, title, author_display, state, access_restriction_mode
                        FROM arte_article_document WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                        """ + (lock ? " FOR UPDATE" : "")).map((row, metadata) -> new DeliveryHead(row.get("current_revision", Long.class), row.get("title", String.class),
                        row.get("author_display", String.class), "ACTIVE".equals(row.get("state", String.class))
                        && "UNRESTRICTED".equals(row.get("access_restriction_mode", String.class)))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private static RuntimeException deliveryReadFailure(PlatformException failure) {
        return ArticleSharingService.isItemDenial(failure) ? new ArticleFailure(NOT_FOUND) : failure;
    }

    /**
     * 当前标题、作者和发布资格。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 18:43 ✾
     */
    private record DeliveryHead(long revision, String title, String author, boolean available) {
    }

    Mono<List<Delivery>> deliveries(Principal principal, Container source, DeliveryKind kind) {
        var scope = source.scope();
        return access.displayWorkspaces(principal, Set.of(scope))
                .flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(snapshot -> requireDeliveryList(principal, snapshot, source, kind)
                        .then(deliveryRows(source, kind)).flatMapMany(Flux::fromIterable)
                        .concatMap(delivery -> deliveryStatus(principal, snapshot, delivery), 1).collectList())
                .onErrorMap(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                        ? new ArticleFailure(NOT_FOUND) : failure);
    }

    private Mono<Void> requireDeliveryList(Principal principal, WorkspaceSnapshot snapshot, Container source, DeliveryKind kind) {
        var ref = source.resource();
        if (!ARTICLE.equals(ref.type())) return access.requireDeliveryContainer(principal, snapshot, ref, false);
        var target = new Target(source.scope(), ref.resourceId());
        Action create = kind == DeliveryKind.LINK ? ARTICLE_LINK_CREATE : ARTICLE_PUBLISH;
        Action revoke = kind == DeliveryKind.LINK ? ARTICLE_LINK_REVOKE : ARTICLE_WITHDRAW;
        return access.requireActionsInSnapshot(principal, target, snapshot, List.of(ARTICLE_READ, create))
                .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                        ? access.requireActionsInSnapshot(principal, target, snapshot, List.of(ARTICLE_READ, revoke))
                        : Mono.error(failure));
    }

    private Mono<List<Delivery>> deliveryRows(Container source, DeliveryKind kind) {
        return database.sql("""
                        SELECT delivery.id, delivery.mode, delivery.state, delivery.version, delivery.content_generation,
                               delivery.expires_at, delivery.label, delivery.updated_at, delivery.allow_copy, candidate.state AS update_state
                        FROM arte_article_delivery delivery
                        LEFT JOIN arte_article_delivery_candidate candidate ON candidate.delivery_id = delivery.id
                            AND delivery.mode = 'FOLLOW' AND candidate.mode_epoch = delivery.mode_epoch
                        WHERE delivery.tenant_id = :tenant AND delivery.workspace_id = :space AND delivery.source_kind = :sourceKind
                          AND delivery.source_id = :source AND delivery.kind = :kind AND delivery.state = 'ACTIVE'
                        ORDER BY delivery.id LIMIT 100
                        """).bind("tenant", source.scope().tenantId()).bind("space", source.scope().workspaceId())
                .bind("sourceKind", source.resource().type().value()).bind("source", source.resource().resourceId()).bind("kind", kind.name())
                .map((row, metadata) -> new Delivery(row.get("id", String.class), source, kind,
                        DeliveryMode.valueOf(row.get("mode", String.class)), row.get("state", String.class),
                        row.get("version", Long.class), row.get("content_generation", Long.class),
                        row.get("expires_at", Instant.class), row.get("label", String.class), row.get("updated_at", Instant.class),
                        row.get("update_state", String.class), List.of(), false, Boolean.TRUE.equals(row.get("allow_copy", Boolean.class))))
                .all().collectList();
    }

    private Mono<Delivery> deliveryStatus(Principal principal, WorkspaceSnapshot snapshot, Delivery delivery) {
        var source = delivery.source();
        var scope = source.scope();
        boolean expired = delivery.expiresAt() != null && !delivery.expiresAt().isAfter(PlatformTimes.businessNow(clock));
        return database.sql("""
                        SELECT item.article_id, item.revision_no, item.relation_generation, item.revoked, revision.metadata_snapshot,
                               article.current_revision,
                               CASE WHEN article.state = 'ACTIVE' AND article.access_restriction_mode = 'UNRESTRICTED'
                                    THEN 1 ELSE 0 END AS available
                        FROM arte_article_delivery_item item
                        LEFT JOIN arte_article_document article ON article.tenant_id = item.tenant_id
                            AND article.workspace_id = item.workspace_id AND article.id = item.article_id
                        LEFT JOIN arte_article_revision revision ON revision.tenant_id = item.tenant_id
                            AND revision.workspace_id = item.workspace_id AND revision.article_id = item.article_id
                            AND revision.revision_no = item.revision_no
                        WHERE item.tenant_id = :tenant AND item.workspace_id = :space AND item.delivery_id = :id
                          AND item.content_generation = :generation
                        ORDER BY item.position_no
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                .bind("id", delivery.id()).bind("generation", delivery.contentGeneration())
                .map((row, metadata) -> new DeliveryListItem(row.get("article_id", String.class),
                        row.get("revision_no", Long.class), row.get("relation_generation", Long.class),
                        Boolean.TRUE.equals(row.get("revoked", Boolean.class)), row.get("metadata_snapshot", String.class),
                        row.get("current_revision", Long.class), row.get("available", Long.class) == 1))
                .all().collectList().flatMapMany(Flux::fromIterable)
                .concatMap(item -> access.requireReadInSnapshot(principal, new Target(scope, item.articleId()), snapshot)
                        .then(Mono.defer(() -> visibleDeliveryItem(source, item, expired)))
                        .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                                ? Mono.empty() : Mono.error(failure)), 1)
                .collectList().map(items -> new Delivery(delivery.id(), source, delivery.kind(), delivery.mode(), delivery.state(),
                        delivery.version(), delivery.contentGeneration(), delivery.expiresAt(), delivery.label(), delivery.updatedAt(),
                        expired ? "EXPIRED" : delivery.updateState(), items.stream().map(Map.Entry::getKey).toList(),
                        items.stream().anyMatch(Map.Entry::getValue), delivery.allowCopy()));
    }

    private Mono<Map.Entry<DeliveredItemStatus, Boolean>> visibleDeliveryItem(Container source, DeliveryListItem item, boolean expired) {
        if (item.metadata() == null) return Mono.error(new ArticleFailure(NOT_FOUND));
        Mono<Boolean> valid = Mono.just(!expired && !item.revoked() && item.available());
        if (!expired && !item.revoked() && item.available() && item.relationGeneration() != null) {
            valid = sharing.relationGeneration(source, item.articleId(), false).filter(item.relationGeneration()::equals).hasElement();
        }
        String pinnedTitle = ArticleJdbcStore.readRevisionMetadata(item.metadata()).title();
        return valid.map(deliverable -> Map.entry(
                new DeliveredItemStatus(item.articleId(), item.revision(), pinnedTitle, deliverable),
                deliverable && item.currentRevision() != null && item.currentRevision() > item.revision()));
    }

    /**
     * 管理列表中关联的固定修订和当前文章状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 18:06 ✾
     */
    private record DeliveryListItem(String articleId, long revision, Long relationGeneration, boolean revoked, String metadata,
                                    Long currentRevision, boolean available) {
    }

    Mono<Void> requireFolderReadInSnapshot(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return access.requireFolderReadInSnapshot(principal, target, snapshot);
    }

    Mono<JoinPreview> joinPreview(Principal principal, Container container) {
        var scope = container.scope();
        var resource = container.resource();
        return access.displayWorkspaces(principal, Set.of(scope)).flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                .flatMap(snapshot -> access.requireContainerEditInSnapshot(principal, snapshot, resource)
                        .then(sharing.joinPreview(scope, resource.type(), resource.resourceId(), principal.subjectId())))
                .onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<List<ShareRule>> sharingRules(Principal principal, Container container) {
        var scope = container.scope();
        return access.requireShareReduction(principal, scope, container.resource())
                .flatMap(snapshot -> sharing.rules(container, id -> sharingArticleReadable(principal, snapshot, new Target(scope, id))));
    }

    Mono<SharePreview> sharingPreview(Principal principal, Container container, long page) {
        var scope = container.scope();
        return access.displayWorkspaces(principal, Set.of(scope)).flatMap(snapshots -> snapshots.getOrDefault(scope, Mono.empty()))
                .flatMap(snapshot -> access.requireContainerShareInSnapshot(principal, snapshot, container.resource())
                        .onErrorMap(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                                ? new ArticleFailure(NOT_FOUND) : failure)
                        .then(sharing.containerVersion(container, false)).flatMap(version -> sharing.relations(container, false)
                                .flatMapMany(Flux::fromIterable).concatMap(relation -> access.previewShareItem(principal, snapshot,
                                                new Target(scope, relation.articleId()), relation.generation())
                                        .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                                                ? Mono.empty() : Mono.error(failure)), 1)
                                .skip((page - 1) * 100).take(100).collectList()
                                .map(items -> new SharePreview(version, List.copyOf(items)))))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<SharePreview> qualifySharingPreview(Authentication authentication, Container container, SharePreview preview,
                                            Recipient recipient, Instant expiresAt) {
        var scope = container.scope();
        var ref = container.resource();
        var requested = recipient.grantRecipient(scope);
        var subjects = requested instanceof GrantRecipient.Subject subject ? List.of(subject.subjectId()) : List.<String>of();
        return transactions.required(() -> identities.requireCurrentActorAndLockSubjects(authentication, subjects).flatMap(actors -> {
            var principal = actors.actor().actor().principal();
            return access.currentWorkspace(principal, scope).flatMap(snapshot ->
                    access.requireResourceAction(principal, snapshot, ref, R2dbcArticleWriteAccess.shareAction(ref.type()))
                            .then(access.currentResourceAccess(scope, ref))
                            .then(grantTarget(snapshot, requested, actors.principals(), expiresAt))
                            .flatMap(target -> sharing.containerVersion(container, true)
                                    .filter(version -> version == preview.containerVersion())
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                                    .thenMany(Flux.fromIterable(preview.items()).concatMap(item ->
                                            qualifyShareItem(principal, snapshot, container, item, target, actors.principals()), 1))
                                    .collectList().map(items -> new SharePreview(preview.containerVersion(), List.copyOf(items)))));
        }));
    }

    private Mono<ShareItem> qualifyShareItem(Principal principal, WorkspaceSnapshot snapshot, Container container, ShareItem item,
                                            GrantTarget recipient, Map<String, Principal> principals) {
        var target = new Target(container.scope(), item.articleId());
        return validateShareSelection(principal, snapshot, container, target, item.generation(), item.articleVersion(), item.aclVersion())
                .then(Mono.defer(() -> item.shareable() ? previewShareRecipient(principal, snapshot, target, item, recipient, principals)
                        : Mono.just(item)));
    }

    private Mono<Void> validateShareSelection(Principal principal, WorkspaceSnapshot snapshot, Container container, Target target,
                                             long expectedGeneration, long articleVersion, long aclVersion) {
        return access.requireShareSelection(principal, snapshot, target, articleVersion, aclVersion)
                .then(sharing.relationGeneration(container, target.articleId()).filter(generation -> generation == expectedGeneration)
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))))
                .then();
    }

    private Mono<ShareItem> previewShareRecipient(Principal principal, WorkspaceSnapshot snapshot, Target target, ShareItem item,
                                                  GrantTarget recipient, Map<String, Principal> principals) {
        var scope = target.scope();
        String subjectId = recipient instanceof GrantTarget.Subject direct ? direct.subjectId() : null;
        Mono<Optional<Boolean>> readable = recipient instanceof GrantTarget.Subject subject
                ? Mono.defer(() -> {
                    var reader = principals.get(subject.subjectId());
                    return access.currentWorkspace(reader, scope).flatMap(current -> sharingArticleReadable(reader, current, target))
                            .singleOptional();
                }) : Mono.just(Optional.empty());
        return requireRuleReadGrant(principal, snapshot, target, recipient)
                .then(readable)
                .flatMap(alreadyReadable -> access.shareRestrictionBlocks(target, subjectId).map(blocked ->
                        new ShareItem(item.articleId(), item.generation(), item.articleVersion(), item.aclVersion(),
                                !blocked, blocked ? "ARTICLE_RESTRICTED" : null, item.title(), alreadyReadable.orElse(null))))
                .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                        ? Mono.just(new ShareItem(item.articleId(), item.generation(), item.articleVersion(), item.aclVersion(),
                                false, failure.getCode().name(), item.title(), null)) : Mono.error(failure));
    }

    private Mono<Void> requireRuleReadGrant(Principal principal, WorkspaceSnapshot snapshot, Target target, GrantTarget recipient) {
        var scope = target.scope();
        var ref = new ResourceRef(scope.tenantId(), ARTICLE, target.articleId());
        return requireGrantPermission(principal, snapshot, ref, ARTICLE_SHARE, List.of(ARTICLE_READ))
                .then(access.currentResourceAccess(scope, ref))
                .filter(root -> recipient instanceof GrantTarget.Subject || root.visibility() == ResourceVisibilityEnum.SPACE_SHARED)
                .switchIfEmpty(Mono.error(() -> resourceError(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
    }

    @Override
    public Mono<CommandReceipt<RuleResult>> createSharingRule(Authentication authentication, CommandMeta meta, Container container,
                                                             Recipient recipient, ShareMode mode, Instant expiresAt, long expectedContainer,
                                                             List<Selection> selected, List<Exclusion> exclusions) {
        var normalized = ArticleSharingService.normalizeExclusions(exclusions, 100);
        var selection = List.copyOf(selected);
        String digest = DefaultCommandExecutor.digest(ArticleSharingService.createFields(container, recipient, mode, expiresAt,
                expectedContainer, selection, normalized));
        var scope = container.scope();
        var ref = container.resource();
        var gate = ArticleSharingService.shareAction(container);
        var requested = recipient.grantRecipient(scope);
        var subjects = requested instanceof GrantRecipient.Subject subject ? List.of(subject.subjectId()) : List.<String>of();
        return transactions.required(() -> identities.requireCurrentActorAndLockSubjects(authentication, subjects).flatMap(actors -> {
            var principal = actors.actor().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:sharing:create", meta.operationKey());
            return access.currentWorkspace(principal, scope).flatMap(snapshot -> access.requireResourceAction(principal, snapshot, ref, gate)
                    .then(receipts.findCurrent(identity)).flatMap(saved -> replaySharingRule(principal, snapshot, container, saved, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> sharing.containerVersion(container, true)
                            .filter(version -> version == expectedContainer)
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                            .then(access.currentResourceAccess(scope, ref))
                            .then(grantTarget(snapshot, requested, actors.principals(), expiresAt))
                            .flatMap(target -> validateShareExclusions(principal, snapshot, scope, normalized)
                                    .then(sharing.activeRuleCount(container)).filter(count -> count < 100)
                                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(LIMIT_EXCEEDED)))
                                    .thenMany(Flux.fromIterable(selection).concatMap(item -> validateShareSelection(principal, snapshot,
                                            container, new Target(scope, item.articleId()), item.generation(), item.articleVersion(), item.aclVersion()), 1))
                                    .then(Mono.defer(() -> insertSharingRule(principal, snapshot, container, recipient, target, mode, expiresAt,
                                            selection, normalized, identity, digest, meta)))))));
        }));
    }

    private Mono<CommandReceipt<RuleResult>> replaySharingRule(Principal principal, WorkspaceSnapshot snapshot, Container container,
                                                               StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!RULE_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof RuleResult value) || !container.equals(value.rule().container())
                || receipt.resultVersion() != value.rule().version()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        var scope = container.scope();
        return validateShareExclusions(principal, snapshot, scope, value.rule().exclusions())
                .thenMany(Flux.fromIterable(value.results()).concatMap(item -> access.requireRead(principal,
                        new Target(scope, item.articleId()), snapshot), 1)).then(replayed(stored, value));
    }

    private Mono<Void> validateShareExclusions(Principal principal, WorkspaceSnapshot snapshot, Scope scope, List<Exclusion> exclusions) {
        return Flux.fromIterable(exclusions).filter(item -> item.articleId() != null)
                .concatMap(item -> sharingArticleReadable(principal, snapshot, new Target(scope, item.articleId()))
                        .filter(Boolean::booleanValue).switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))), 1).then();
    }

    private Mono<CommandReceipt<RuleResult>> insertSharingRule(Principal principal, WorkspaceSnapshot snapshot, Container container,
                                                              Recipient recipient, GrantTarget grantTarget, ShareMode mode, Instant expiresAt,
                                                              List<Selection> selection, List<Exclusion> exclusions,
                                                              CommandIdentity identity, String digest, CommandMeta meta) {
        var scope = container.scope();
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var chosen = selection.stream().map(Selection::articleId).collect(Collectors.toUnmodifiableSet());
        var ruleExclusions = mode == ShareMode.AUTOMATIC
                ? sharing.relations(container, true).map(relations -> Stream.concat(exclusions.stream(), relations.stream()
                        .filter(relation -> !chosen.contains(relation.articleId())).map(relation -> new Exclusion(relation.articleId(), null)))
                        .distinct().toList()) : Mono.just(exclusions);
        return ruleExclusions.flatMap(omitted -> {
            var rule = new ShareRule(ids.nextId(), container, recipient, mode, expiresAt, 0, omitted);
            return sharing.insertRule(rule, principal.subjectId())
                    .thenMany(Flux.fromIterable(selection).concatMap(item ->
                            deliverShareSelection(principal, rule, Mono.just(grantTarget), item, identity, meta), 1)).collectList()
                    .flatMap(results -> publishSharingRule(identity, meta, rule, "article:sharing:created", operation, accepted)
                            .then(saveSharingRule(principal, snapshot, identity, digest, meta, operation, accepted, rule, List.copyOf(results))));
        });
    }

    @Override
    public Mono<CommandReceipt<RuleResult>> updateSharingRule(Authentication authentication, CommandMeta meta, Container container,
                                                             String id, long expectedVersion, ShareMode mode, List<Exclusion> requested) {
        ArticleContracts.resourceId(id);
        ArticleContracts.version(expectedVersion);
        var exclusions = requested == null ? null : ArticleSharingService.normalizeExclusions(requested, 10000);
        String digest = DefaultCommandExecutor.digest(ArticleSharingService.updateFields(container, id, expectedVersion, mode, exclusions));
        var scope = container.scope();
        var ref = container.resource();
        boolean revoke = mode == ShareMode.REVOKED;
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:sharing:update", meta.operationKey());
            var gate = revoke ? access.requireWorkspaceAction(principal, scope, WORKSPACE_READ)
                    .then(Mono.defer(() -> access.requireShareReduction(principal, scope, ref)))
                    : access.currentWorkspace(principal, scope).flatMap(snapshot ->
                            access.requireResourceAction(principal, snapshot, ref, ArticleSharingService.shareAction(container)).thenReturn(snapshot));
            return gate.flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(saved -> replaySharingRule(principal, snapshot, container, saved, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> sharing.rule(scope, id, true).filter(rule -> container.equals(rule.container()))
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                            .filter(rule -> rule.version() == expectedVersion)
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                            .flatMap(sharing::ruleWithExclusions)
                            .flatMap(rule -> applySharingRuleUpdate(principal, snapshot, rule, mode, exclusions, identity, digest, meta)))));
        }));
    }

    private Mono<CommandReceipt<RuleResult>> applySharingRuleUpdate(Principal principal, WorkspaceSnapshot snapshot, ShareRule current,
                                                                    ShareMode mode, List<Exclusion> requested, CommandIdentity identity,
                                                                    String digest, CommandMeta meta) {
        if (current.mode() == ShareMode.REVOKED || mode == ShareMode.AUTOMATIC && current.mode() != ShareMode.AUTOMATIC) {
            return Mono.error(new IllegalArgumentException("invalid share mode transition"));
        }
        var container = current.container();
        var scope = container.scope();
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var exclusions = requested == null || mode == ShareMode.REVOKED ? Mono.just(current.exclusions())
                : validateShareExclusions(principal, snapshot, scope, requested)
                        .thenMany(Flux.fromIterable(current.exclusions()).filter(exclusion -> exclusion.articleId() != null)
                                .concatMap(exclusion -> sharingArticleReadable(principal, snapshot, new Target(scope, exclusion.articleId()))
                                        .filter(allowed -> !allowed).map(allowed -> exclusion), 1))
                        .collectList().map(hidden -> Stream.concat(requested.stream(), hidden.stream()).distinct().toList());
        return exclusions.flatMap(omitted -> {
            if (current.mode() == mode && Set.copyOf(current.exclusions()).equals(Set.copyOf(omitted))) {
                return saveSharingRule(principal, snapshot, identity, digest, meta, operation, accepted, current, List.of());
            }
            long nextVersion = Math.incrementExact(current.version());
            ArticleContracts.version(nextVersion);
            var updated = new ShareRule(current.id(), container, current.recipient(), mode, current.expiresAt(), nextVersion, omitted);
            var detach = current.mode() == ShareMode.AUTOMATIC && mode == ShareMode.FIXED
                    ? sharing.disableDetachedSources(current) : Mono.<Void>empty();
            var ref = container.resource();
            return detach.then(sharing.updateRule(updated, current.version()))
                    .then(Mono.defer(() -> resourceSourceChanged(new Target(scope, ref.resourceId()), ref, identity, meta, snapshot, operation, accepted)))
                    .then(saveSharingRule(principal, snapshot, identity, digest, meta, operation, accepted, updated, List.of()));
        });
    }

    @Override
    public Mono<CommandReceipt<RuleResult>> retrySharingRule(Authentication authentication, CommandMeta meta, Container container, String id,
                                                            long expectedVersion, String articleId) {
        ArticleContracts.resourceId(id);
        ArticleContracts.resourceId(articleId);
        ArticleContracts.version(expectedVersion);
        String digest = DefaultCommandExecutor.digest(List.of(id, articleId, Long.toString(expectedVersion)));
        var scope = container.scope();
        var target = new Target(scope, articleId);
        var ref = container.resource();
        var gate = ArticleSharingService.shareAction(container);
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:sharing:retry", meta.operationKey());
            return access.currentWorkspace(principal, scope).flatMap(snapshot -> access.requireResourceAction(principal, snapshot, ref, gate)
                    .then(access.requireRead(principal, target, snapshot))
                    .then(receipts.findCurrent(identity)).flatMap(saved -> replaySharingRule(principal, snapshot, container, saved, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> sharing.rule(scope, id, true).filter(rule -> container.equals(rule.container()))
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                            .filter(rule -> rule.version() == expectedVersion)
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                            .flatMap(sharing::ruleWithExclusions)
                            .flatMap(rule -> enqueueSharingRetry(principal, snapshot, rule, target, identity, digest, meta)))));
        }));
    }

    private Mono<CommandReceipt<RuleResult>> enqueueSharingRetry(Principal principal, WorkspaceSnapshot snapshot, ShareRule rule,
                                                                Target target, CommandIdentity identity, String digest, CommandMeta meta) {
        if (rule.mode() != ShareMode.AUTOMATIC) {
            return Mono.error(new IllegalArgumentException("automatic sharing is not active"));
        }
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return sharing.relationGeneration(rule.container(), target.articleId())
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(generation -> sharing.retry(rule, principal.subjectId(), target.articleId(), generation, accepted)
                        .then(Mono.defer(() -> publishSharingRule(identity, meta, rule, "article:sharing:retry", operation, accepted))))
                .then(saveSharingRule(principal, snapshot, identity, digest, meta, operation, accepted, rule, List.of()));
    }

    @Scheduled(fixedDelay = 2500)
    public Mono<Void> processPendingSharing() {
        return Mono.defer(() -> sharing.readyJobs(PlatformTimes.businessNow(clock))
                .flatMapMany(Flux::fromIterable).concatMap(job -> processSharingJob(job).onErrorResume(failure -> {
                    boolean denial = failure instanceof PlatformException platform && ArticleSharingService.isItemDenial(platform);
                    if (!denial) {
                        LOG.warn("Article share job {} failed", job.id(), failure);
                    }
                    var reason = denial ? ((PlatformException) failure).getCode().name() : "AUTHORITY_UNAVAILABLE";
                    boolean retry = !denial && job.attempts() < 4;
                    return transactions.required(() -> sharing.finish(job, retry ? "PENDING" : "FAILED", reason,
                            PlatformTimes.businessNow(clock).plusSeconds(retry ? 1L << (job.attempts() + 1) : 0L)));
                }), 1).then());
    }

    private Mono<Void> processSharingJob(Job candidate) {
        var scope = candidate.scope();
        var target = new Target(scope, candidate.articleId());
        return transactions.required(() -> sharing.findRule(scope, candidate.ruleId(), false).singleOptional().flatMap(observed -> {
            var subjects = new ArrayList<>(List.of(candidate.actor()));
            observed.map(ShareRule::recipient).filter(recipient -> recipient.kind() == RecipientKind.SUBJECT)
                    .ifPresent(recipient -> subjects.add(recipient.value()));
            return identities.lockCurrentSubjects(subjects).flatMap(principals -> {
                var actor = principals.get(candidate.actor());
                var now = PlatformTimes.businessNow(clock);
                if (actor == null || actor.status() != PrincipalStatusEnum.ACTIVE) {
                    return sharing.finish(candidate, "FAILED", "ACTOR_UNAVAILABLE", now);
                }
                if (observed.isEmpty()) return sharing.finish(candidate, "SKIPPED", "SOURCE_CHANGED", now);
                return access.currentWorkspace(actor, scope).flatMap(snapshot ->
                        access.currentShareSelection(actor, snapshot, target, candidate.generation()).flatMap(selection ->
                                sharing.currentJob(candidate).flatMap(job ->
                                        applySharingJob(job, observed.orElseThrow(), actor, snapshot, principals, target, selection))));
            });
        }));
    }

    private Mono<Void> applySharingJob(Job job, ShareRule observed, Principal actor, WorkspaceSnapshot snapshot,
                                       Map<String, Principal> principals, Target target, Selection selection) {
        var scope = job.scope();
        var now = PlatformTimes.businessNow(clock);
        return sharing.findRule(scope, job.ruleId(), true)
                .filter(rule -> rule.container().equals(observed.container()) && rule.recipient().equals(observed.recipient())
                        && rule.mode() == ShareMode.AUTOMATIC && rule.version() == job.ruleVersion()
                        && (rule.expiresAt() == null || rule.expiresAt().isAfter(now)))
                .filterWhen(rule -> sharing.relationGeneration(rule.container(), job.articleId()).filter(generation -> generation == job.generation()).hasElement())
                .singleOptional().flatMap(current -> {
                    if (current.isEmpty()) return sharing.finish(job, "SKIPPED", "SOURCE_CHANGED", now);
                    var rule = current.orElseThrow();
                    return sharing.hasSource(target, rule.id(), job.generation()).flatMap(exists -> {
                        if (exists) return sharing.finish(job, "SHARED", null, now);
                        var identity = new CommandIdentity(actor.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                                "article:sharing:worker", job.id());
                        var meta = new CommandMeta(job.id(), job.id());
                        return sharing.ruleWithExclusions(rule).flatMap(eligible -> deliverShareSelection(actor, eligible,
                                        Mono.defer(() -> grantTarget(snapshot, rule.recipient().grantRecipient(scope), principals, rule.expiresAt())),
                                        selection, identity, meta))
                                .flatMap(result -> sharing.finish(job, result.shareable() ? "SHARED" : "SKIPPED", result.reason(),
                                        PlatformTimes.businessNow(clock)));
                    });
                });
    }

    private Mono<CommandReceipt<RuleResult>> saveSharingRule(Principal principal, WorkspaceSnapshot snapshot, CommandIdentity identity,
                                                            String digest, CommandMeta meta, String operation, Instant accepted, ShareRule rule,
                                                            List<ShareItem> results) {
        var scope = rule.container().scope();
        return sharing.filterRuleExclusions(rule, article -> sharingArticleReadable(principal, snapshot, new Target(scope, article)))
                .flatMap(visible -> save(identity, digest, meta, operation, accepted, RULE_RESULT, new RuleResult(visible, results), rule.version()));
    }

    private Mono<ShareItem> deliverShareSelection(Principal principal, ShareRule rule, Mono<GrantTarget> recipient, Selection item,
                                                  CommandIdentity identity, CommandMeta meta) {
        var scope = rule.container().scope();
        var target = new Target(scope, item.articleId());
        String subject = rule.recipient().kind() == RecipientKind.SUBJECT ? rule.recipient().value() : null;
        if (ArticleSharingStore.excluded(rule, item.articleId(), subject)) return Mono.just(shareOutcome(item, "EXCLUDED"));
        return access.shareRestrictionBlocks(target, subject).flatMap(blocked -> {
            if (blocked) return Mono.just(shareOutcome(item, "ARTICLE_RESTRICTED"));
            var ref = new ResourceRef(scope.tenantId(), ARTICLE, item.articleId());
            return recipient.flatMap(resolved -> access.currentWorkspace(principal, scope).flatMap(snapshot ->
                    requireRuleReadGrant(principal, snapshot, target, resolved).then(Mono.defer(() -> {
                        var now = PlatformTimes.businessNow(clock);
                        var grant = new ResourceGrant(ids.nextId(), ref, resolved, ARTICLE_READ, GrantStateEnum.ACTIVE, rule.expiresAt(),
                                GrantSourceEnum.COLLECTION, rule.id(), principal.subjectId(), now, 0);
                        return insertGrant(grant, meta).then(Mono.defer(() ->
                                changeResourceAcl(target, ref, identity, meta, snapshot, rule.id(), now, "resource:granted")))
                                .then(sharing.insertSource(rule, grant.id(), item.articleId(), item.generation()));
                    })))).thenReturn(shareOutcome(item, null))
                    .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                            ? Mono.just(shareOutcome(item, failure.getCode().name())) : Mono.error(failure));
        });
    }

    private static ShareItem shareOutcome(Selection item, String reason) {
        return new ShareItem(item.articleId(), item.generation(), item.articleVersion(), item.aclVersion(), reason == null, reason, null, null);
    }

    private Mono<Void> publishSharingRule(CommandIdentity identity, CommandMeta meta, ShareRule rule, String event, String operation, Instant now) {
        return audit(rule.container().scope(), identity.actorSubjectId(), event, operation, rule.id(), now, meta)
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), event, 1, rule.version(), now,
                        Map.of("resourceId", rule.id())))));
    }

    Mono<AccessView> shareAccess(Principal principal, Container container) {
        return access.requireResourceShareAccess(principal, container.scope(), container.resource())
                .then(access.currentResourceAccess(container.scope(), container.resource())).map(DefaultResourceAccessService::view);
    }

    public boolean supportsAcl(ResourceRef ref) {
        return !ARTICLE_ATTACHMENT.equals(ref.type()) || attachmentsEnabled;
    }

    public Mono<AccessDecision> checkInSnapshot(AccessRequest request, WorkspaceSnapshot snapshot) {
        return access.checkInSnapshot(request, snapshot);
    }

    Mono<AccessView> managedResourceAccess(Principal principal, Container container) {
        var scope = container.scope();
        var ref = container.resource();
        return access.currentWorkspace(principal, scope)
                .flatMap(snapshot -> access.requireResourceAction(principal, snapshot, ref, RESOURCE_ACCESS_MANAGE)
                        .then(Mono.defer(() -> access.currentResourceAccess(scope, ref))))
                .map(DefaultResourceAccessService::view);
    }

    Mono<PageResult<GrantView>> shareGrants(Principal principal, Container container, PageQuery page, boolean issued) {
        var ref = container.resource();
        return access.requireGrantView(principal, container.scope(), ref, issued)
                .then(access.currentResourceAccess(container.scope(), ref))
                .then(Mono.defer(() -> issued ? issuedShareGrants(principal, ref, page)
                        : access.grantPage(ref, page).map(rows -> new PageResult<>(rows.current(), rows.size(), rows.total(),
                                rows.records().stream().map(DefaultResourceAccessService::view).toList()))));
    }

    private Mono<PageResult<GrantView>> issuedShareGrants(Principal principal, ResourceRef ref, PageQuery page) {
        return access.grants(ref).map(grants -> {
            var issued = grants.stream().filter(grant -> grant.source() == GrantSourceEnum.SHARE
                    && grant.issuedBy().equals(principal.subjectId())
                    && !grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE)).toList();
            var rows = issued.stream().skip(Math.multiplyExact(page.current() - 1, page.size())).limit(page.size())
                    .map(DefaultResourceAccessService::view).toList();
            return new PageResult<>(page.current(), page.size(), issued.size(), rows);
        });
    }

    Mono<GrantResult> ownShareGrants(Principal principal, Container container) {
        var scope = container.scope();
        var ref = container.resource();
        return access.currentWorkspace(principal, scope).flatMap(snapshot -> access.currentResourceAccess(scope, ref)
                .flatMap(root -> access.grants(ref).map(grants -> grants.stream().filter(grant -> grant.state() == GrantStateEnum.ACTIVE
                                && DefaultResourceAccessService.ownedBy(grant, scope, principal.subjectId(), snapshot.member().generation()))
                        .map(DefaultResourceAccessService::view).toList())
                        .filter(records -> !records.isEmpty())
                        .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.NOT_FOUND, "resource-acl")))
                        .map(records -> new GrantResult(records, root.aclVersion()))));
    }

    @Override
    public Mono<CommandReceipt<GrantResult>> grantShare(Authentication auth, GrantResource command) {
        var meta = command.meta();
        var scope = command.scope();
        var ref = command.resource();
        var target = new Target(scope, ref.resourceId());
        var share = ARTICLE_ATTACHMENT.equals(ref.type()) ? null : R2dbcArticleWriteAccess.shareAction(ref.type());
        var related = command.recipient() instanceof GrantRecipient.Subject subject ? List.of(subject.subjectId()) : List.<String>of();
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.grantFields(command));
        var requested = command.actions().stream().sorted(Comparator.comparing(Action::value)).toList();
        return transactions.required(() -> identities.requireCurrentActorAndLockSubjects(auth, related).flatMap(actors -> {
            var principal = actors.actor().actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:grant", meta.operationKey());
            return access.currentWorkspace(principal, scope).flatMap(snapshot ->
                    requireGrantPermission(principal, snapshot, ref, share, requested).flatMap(manager -> receipts.findCurrent(identity)
                            .flatMap(saved -> replayGrant(saved, ref, digest, meta))
                            .switchIfEmpty(Mono.defer(() -> access.currentResourceAccess(scope, ref)
                                    .filter(current -> current.aclVersion() == command.expectedAclVersion())
                                    .switchIfEmpty(Mono.error(() -> resourceError(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                                    .then(grantTarget(snapshot, command.recipient(), actors.principals(), command.expiresAt()))
                                    .flatMap(recipient -> saveGrant(target, command, snapshot, identity, digest, requested, recipient,
                                            manager ? GrantSourceEnum.MANAGEMENT : GrantSourceEnum.SHARE))))));
        }));
    }

    private Mono<Boolean> requireGrantPermission(Principal principal, WorkspaceSnapshot snapshot, ResourceRef ref, Action share,
                                                 List<Action> actions) {
        return access.requireResourceAction(principal, snapshot, ref, RESOURCE_ACCESS_MANAGE).thenReturn(true)
                .onErrorReturn(PlatformException.class, false).flatMap(manager -> {
                    var permission = manager ? Mono.<Void>empty() : share == null
                            ? Mono.<Void>error(resourceError(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED))
                            : access.requireResourceAction(principal, snapshot, ref, share);
                    return permission.thenMany(Flux.fromIterable(actions).concatMap(action -> {
                        var definition = ACTIONS.find(action).orElseThrow(() -> resourceError(PlatformErrorCodeEnum.UNKNOWN_ACTION));
                        if (!definition.resourceTypes().contains(ref.type()) || !manager && !definition.shareDelegable()) {
                            return Mono.error(resourceError(PlatformErrorCodeEnum.ACCESS_DENIED));
                        }
                        return access.requireResourceAction(principal, snapshot, ref, action);
                    }, 1)).then().thenReturn(manager);
                });
    }

    private Mono<GrantTarget> grantTarget(WorkspaceSnapshot snapshot, GrantRecipient recipient, Map<String, Principal> principals, Instant expiry) {
        return resourceAcl.resolveRecipient(snapshot, false, recipient, principals, expiry);
    }

    private Mono<CommandReceipt<GrantResult>> saveGrant(Target target, GrantResource command, WorkspaceSnapshot snapshot,
                                                        CommandIdentity identity, String digest, List<Action> actions,
                                                        GrantTarget recipient, GrantSourceEnum source) {
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var ref = command.resource();
        return Flux.fromIterable(actions).concatMap(action -> {
            var grant = new ResourceGrant(ids.nextId(), ref, recipient, action, GrantStateEnum.ACTIVE, command.expiresAt(), source,
                    operation, identity.actorSubjectId(), PlatformTimes.businessNow(clock), 0);
            return insertGrant(grant, command.meta()).thenReturn(DefaultResourceAccessService.view(grant));
        }, 1).collectList().flatMap(grants ->
                changeResourceAcl(target, ref, identity, command.meta(), snapshot, operation, accepted, "resource:granted")
                        .flatMap(version -> save(identity, digest, command.meta(), operation, accepted, "resource:grant:v1",
                                new GrantResult(grants, version), version)));
    }

    private Mono<Void> insertGrant(ResourceGrant grant, CommandMeta meta) {
        return written(database.sql("""
                        INSERT INTO arte_platform_resource_grant (id, resource_key, source_identity_digest, payload, version)
                        VALUES (:id, :key, :source, :payload, 0)
                        """).bind("id", grant.id()).bind("key", PlatformJson.resourceKey(grant.resource()))
                .bind("source", PlatformJson.resourceGrantSourceKey(grant)).bind("payload", json.write(grant)), meta)
                .onErrorMap(DuplicateKeyException.class, ignored -> resourceError(PlatformErrorCodeEnum.VERSION_CONFLICT));
    }

    private Mono<CommandReceipt<GrantResult>> replayGrant(StoredCommandReceipt stored, ResourceRef ref, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:grant:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof GrantResult value) || value.aclVersion() != receipt.resultVersion()
                || value.grants().stream().anyMatch(record -> !record.resource().equals(ref))) {
            return Mono.error(resourceError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return replayed(stored, value);
    }

    @Override
    public Mono<CommandReceipt<Void>> revokeShare(Authentication auth, RevokeGrant command, boolean own) {
        var meta = command.meta();
        var scope = command.scope();
        var ref = command.resource();
        var target = new Target(scope, ref.resourceId());
        var share = ARTICLE_ATTACHMENT.equals(ref.type()) ? null : R2dbcArticleWriteAccess.shareAction(ref.type());
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.revokeFields(command));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    own ? "resource:leave" : "resource:revoke", meta.operationKey());
            return access.currentWorkspace(principal, scope).flatMap(snapshot -> access.currentResourceAccess(scope, ref).flatMap(root -> {
                Mono<Void> permission = own ? access.currentGrant(ref, command.grantId())
                        .filter(grant -> DefaultResourceAccessService.ownedBy(grant, scope, principal.subjectId(), snapshot.member().generation()))
                        .switchIfEmpty(Mono.error(() -> resourceError(PlatformErrorCodeEnum.NOT_FOUND))).then()
                        : requireRevokePermission(principal, snapshot, command, share);
                return permission.then(receipts.findCurrent(identity)).flatMap(saved -> replayRevocation(saved, digest, meta))
                        .switchIfEmpty(Mono.defer(() -> {
                            if (root.aclVersion() != command.expectedAclVersion()) {
                                return Mono.error(resourceError(PlatformErrorCodeEnum.VERSION_CONFLICT));
                            }
                            return access.currentGrant(ref, command.grantId())
                                    .filter(grant -> grant.version() == command.expectedGrantVersion() && grant.state() == GrantStateEnum.ACTIVE)
                                    .switchIfEmpty(Mono.error(() -> resourceError(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                                    .flatMap(grant -> {
                                        var accepted = PlatformTimes.businessNow(clock);
                                        String operation = ids.nextId();
                                        return revokeRecord(grant, meta)
                                                .then(Mono.defer(() -> changeResourceAcl(target, ref, identity, meta, snapshot, operation,
                                                        accepted, "resource:revoked")))
                                                .flatMap(version -> this.<Void>save(identity, digest, meta, operation, accepted,
                                                        "resource:void:v1", null, version));
                                    });
                        }));
            }));
        }));
    }

    private Mono<Void> requireRevokePermission(Principal principal, WorkspaceSnapshot snapshot, RevokeGrant command, Action share) {
        if (DefaultRolePermissions.workspace(WORKSPACE_RESOURCE_GOVERN, snapshot) == AccessReasonEnum.ALLOWED) return Mono.empty();
        var ref = command.resource();
        if (share == null) {
            return access.requireResourceAction(principal, snapshot, ref, RESOURCE_ACCESS_MANAGE)
                    .onErrorMap(PlatformException.class, denied -> resourceError(PlatformErrorCodeEnum.CAPABILITY_NOT_ENABLED));
        }
        return access.requireReduction(principal, snapshot, ref, RESOURCE_ACCESS_MANAGE).onErrorResume(PlatformException.class, denied ->
                access.requireReduction(principal, snapshot, ref, share)
                        .onErrorMap(PlatformException.class, ignored -> resourceError(PlatformErrorCodeEnum.ACCESS_DENIED))
                        .then(access.currentGrant(ref, command.grantId()))
                        .filter(grant -> grant.source() == GrantSourceEnum.SHARE && grant.issuedBy().equals(principal.subjectId())
                                && !grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE))
                        .switchIfEmpty(Mono.error(() -> resourceError(PlatformErrorCodeEnum.ACCESS_DENIED))).then());
    }

    private Mono<Void> revokeRecord(ResourceGrant grant, CommandMeta meta) {
        var next = new ResourceGrant(grant.id(), grant.resource(), grant.target(), grant.action(), GrantStateEnum.REVOKED,
                grant.expiresAt(), grant.source(), grant.sourceOperationId(), grant.issuedBy(), grant.createdAt(), Math.incrementExact(grant.version()));
        return written(database.sql("""
                        UPDATE arte_platform_resource_grant SET payload = :payload, version = :next
                        WHERE resource_key = :key AND id = :id AND version = :previous
                        """).bind("payload", json.write(next)).bind("next", next.version()).bind("key", PlatformJson.resourceKey(grant.resource()))
                .bind("id", grant.id()).bind("previous", grant.version()), meta);
    }

    private static Mono<CommandReceipt<Void>> replayRevocation(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:void:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.value() != null) {
            return Mono.error(resourceError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return replayed(stored, (Void) null);
    }

    @Override
    public Mono<CommandReceipt<AccessView>> changeShareVisibility(Authentication auth, ChangeVisibility command) {
        var meta = command.meta();
        var scope = command.scope();
        var ref = command.resource();
        var target = new Target(scope, ref.resourceId());
        String digest = DefaultCommandExecutor.digest(DefaultResourceAccessService.changeVisibilityFields(command));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "resource:visibility", meta.operationKey());
            return access.currentWorkspace(principal, scope).flatMap(snapshot -> access.requireResourceAction(principal, snapshot, ref, RESOURCE_ACCESS_MANAGE)
                    .then(receipts.findCurrent(identity)).flatMap(saved -> replayVisibility(saved, ref, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> access.currentResourceAccess(scope, ref)
                            .filter(root -> root.aclVersion() == command.expectedAclVersion())
                            .switchIfEmpty(Mono.error(() -> resourceError(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                            .flatMap(root -> applyVisibility(principal, snapshot, target, command, identity, digest)))));
        }));
    }

    private Mono<CommandReceipt<AccessView>> applyVisibility(Principal principal, WorkspaceSnapshot snapshot, Target target,
                                                             ChangeVisibility command, CommandIdentity identity, String digest) {
        var meta = command.meta();
        var ref = command.resource();
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var seen = new HashMap<GrantTarget, Set<Action>>();
        return Flux.fromIterable(command.sharedGrants()).concatMap(shared -> grantTarget(snapshot, shared.recipient(), Map.of(), shared.expiresAt())
                        .flatMapMany(recipient -> Flux.fromIterable(shared.actions()).concatMap(action -> {
                            var definition = ACTIONS.find(action).orElseThrow(() -> resourceError(PlatformErrorCodeEnum.UNKNOWN_ACTION));
                            if (!definition.resourceTypes().contains(ref.type()) || !definition.shareDelegable()) {
                                return Mono.error(resourceError(PlatformErrorCodeEnum.ACCESS_DENIED));
                            }
                            return access.requireResourceAction(principal, snapshot, ref, action).then(Mono.fromSupplier(() -> {
                                if (!seen.computeIfAbsent(recipient, ignored -> new HashSet<>()).add(action)) {
                                    throw resourceError(PlatformErrorCodeEnum.INVALID_ARGUMENT);
                                }
                                return new ResourceGrant(ids.nextId(), ref, recipient, action, GrantStateEnum.ACTIVE, shared.expiresAt(),
                                        GrantSourceEnum.SHARE, ResourceAclSupport.VISIBILITY_SOURCE + operation, principal.subjectId(),
                                        PlatformTimes.businessNow(clock), 0);
                            }));
                        }, 1)), 1).collectList().flatMap(pending -> access.grants(ref).flatMapMany(Flux::fromIterable)
                        .filter(grant -> grant.state() == GrantStateEnum.ACTIVE && grant.source() == GrantSourceEnum.SHARE
                                && grant.sourceOperationId().startsWith(ResourceAclSupport.VISIBILITY_SOURCE))
                        .concatMap(grant -> revokeRecord(grant, meta), 1)
                        .thenMany(Flux.fromIterable(pending).concatMap(grant -> insertGrant(grant, meta), 1)).then())
                .then(Mono.defer(() -> access.advanceResourceAcl(command.scope(), ref, command.visibility())))
                .flatMap(version -> publishResourceAclChange(target, ref, identity, meta, snapshot, operation, accepted, "resource:visibility:changed", version)
                        .then(access.currentResourceAccess(command.scope(), ref))
                        .flatMap(root -> save(identity, digest, meta, operation, accepted, "resource:access:v1",
                                DefaultResourceAccessService.view(root), version)));
    }

    private static Mono<CommandReceipt<AccessView>> replayVisibility(StoredCommandReceipt stored, ResourceRef ref, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!"resource:access:v1".equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof AccessView value) || !value.resource().equals(ref) || value.aclVersion() != receipt.resultVersion()) {
            return Mono.error(resourceError(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return replayed(stored, value);
    }

    private static PlatformException resourceError(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "resource-acl");
    }

    Mono<RuleStatus> sharingRuleStatus(Principal principal, Scope scope, String id) {
        ArticleContracts.resourceId(id);
        return sharing.rule(scope, id, false).flatMap(observed -> access.requireShareReduction(principal, scope, observed.container().resource())
                .flatMap(snapshot -> sharing.status(observed, article -> sharingArticleReadable(principal, snapshot, new Target(scope, article)))));
    }

    private Mono<Boolean> sharingArticleReadable(Principal principal, WorkspaceSnapshot snapshot, Target target) {
        return access.requireRead(principal, target, snapshot).thenReturn(true)
                .onErrorResume(PlatformException.class, failure -> ArticleSharingService.isItemDenial(failure)
                        ? Mono.just(false) : Mono.error(failure));
    }

    Mono<WorkspaceSnapshot> folderOptionsWorkspace(Principal principal, Scope scope, boolean creating) {
        return access.folderOptionsWorkspace(principal, scope, creating);
    }

    Mono<WorkspaceSnapshot> projectionWorkspace(Principal principal, Scope scope) {
        return access.requireWorkspaceAction(principal, scope, WORKSPACE_RESOURCE_GOVERN)
                .onErrorMap(PlatformException.class, failure -> new ArticleFailure(ACCESS_DENIED));
    }

    Mono<Void> requireRestorableArticle(Principal principal, WorkspaceSnapshot snapshot, Target target) {
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return access.require(principal, snapshot, new AccessRequest(target.scope(), ref, ARTICLE_RESTORE, "article-organization"));
    }

    Mono<Set<String>> allowedFolderOptions(WorkspaceSnapshot snapshot, List<String> ids) {
        return access.allowedFolderOptions(snapshot, ids);
    }

    Mono<Set<String>> allowedFolders(WorkspaceSnapshot snapshot, List<String> ids, boolean trashed) {
        return access.allowedContainers(snapshot, ARTICLE_FOLDER, ids, Set.of(trashed ? ARTICLE_FOLDER_RESTORE : ARTICLE_FOLDER_READ));
    }

    Mono<Set<String>> allowedCollections(WorkspaceSnapshot snapshot, List<String> ids, boolean trashed) {
        return access.allowedContainers(snapshot, COLLECTION, ids, Set.of(trashed ? COLLECTION_RESTORE : COLLECTION_READ));
    }

    private Mono<CommandReceipt<Folder>> insertFolder(CommandIdentity identity, CommandMeta meta, Scope scope, String name,
                                                     String parentId, long rank, String digest, Principal principal, WorkspaceSnapshot snapshot) {
        var target = new Target(scope, ids.nextId());
        var folder = new Folder(scope, target.articleId(), parentId, name, rank, 0);
        Instant now = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return insertFolder(target, folder, meta, principal, snapshot, operation, now)
                .then(Mono.defer(() -> emitContainer(target, identity, meta, "article:folder:created", operation, 0, now)))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, now, FOLDER_RESULT, folder, 0)));
    }

    private Mono<Void> insertFolder(Target target, Folder folder, CommandMeta meta, Principal principal,
                                    WorkspaceSnapshot snapshot, String operation, Instant now) {
        var insert = scoped(target, """
                INSERT INTO arte_article_folder (id, tenant_id, workspace_id, parent_id, name, sort_rank, state, version,
                    created_by, updated_by, created_at, updated_at)
                VALUES (:article, :tenant, :space, :parent, :name, :rank, 'ACTIVE', 0, :subject, :subject, :now, :now)
                """).bind("name", folder.name()).bind("rank", folder.rank()).bind("subject", principal.subjectId()).bind("now", now);
        insert = folder.parentId() == null ? insert.bindNull("parent", String.class) : insert.bind("parent", folder.parentId());
        return written(insert, meta).then(Mono.defer(() -> registerCreated(target, ARTICLE_FOLDER, 0, principal, snapshot,
                        new CommandMeta(operation, meta.traceId()))));
    }

    @Override
    public Mono<CommandReceipt<Folder>> changeFolder(Authentication auth, CommandMeta meta, Scope scope, String folderId, long expected,
                                                     String operation, String name, String parent, Long rank, DropPlacement placement) {
        ArticleContracts.version(expected);
        if (rank != null) ArticleContracts.version(rank);
        var target = new Target(scope, folderId);
        Action permission = switch (operation) {
            case "rename", "move", "reorder" -> ARTICLE_FOLDER_EDIT;
            case "trash" -> ARTICLE_FOLDER_DELETE;
            case "restore" -> ARTICLE_FOLDER_RESTORE;
            default -> throw new IllegalArgumentException("unknown folder operation");
        };
        if (placement != null) {
            PlatformChecks.require(operation.equals("move") || operation.equals("reorder"), "invalid drop operation");
            PlatformChecks.require(scope.equals(placement.scope()), "cannot move entries across workspaces");
        }
        String label = operation.equals("rename") ? PlatformChecks.name(name) : null;
        List<String> fields = new ArrayList<>(Arrays.asList(folderId, Long.toString(expected), label, parent, Objects.toString(rank, "")));
        if (placement != null) {
            fields.add(placement.side().name());
            fields.add(placement.anchorId());
        }
        var request = new FolderChange(expected, label, parent, rank, placement, operation.equals("move") || operation.equals("restore"),
                operation.equals("trash"));
        String digest = DefaultCommandExecutor.digest(fields);
        var actor = identities.requireCurrentActor(auth);
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, "article:folder:" + operation, meta.operationKey());
            return access.requireFolderAction(principal, target, permission).flatMap(snapshot -> folderChangeGuards(principal, snapshot, scope, request)
                    .then(receipts.findCurrent(identity)).flatMap(stored -> replayFolderChange(principal, snapshot, target, stored, meta, digest))
                    .switchIfEmpty(Mono.defer(() -> applyFolderChange(target, principal, snapshot, identity, meta, digest, request))));
        }));
    }

    private Mono<Void> folderChangeGuards(Principal principal, WorkspaceSnapshot snapshot, Scope scope, FolderChange change) {
        var placement = change.placement();
        var anchor = placement == null || placement.anchorId() == null ? Mono.<Void>empty()
                : access.requireFolderRead(principal, new Target(scope, placement.anchorId()), snapshot);
        return change.parent() == null || !change.relocating() && placement == null ? anchor
                : anchor.then(access.requireEditableFolder(principal, new Target(scope, change.parent()), snapshot));
    }

    private Mono<CommandReceipt<Folder>> replayFolderChange(Principal principal, WorkspaceSnapshot snapshot, Target target,
                                                           StoredCommandReceipt stored, CommandMeta meta, String digest) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!FOLDER_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Folder value) || !value.scope().equals(target.scope()) || !value.id().equals(target.articleId())
                || value.version() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return value.parentId() == null ? replayed(stored, value)
                : access.requireFolderRead(principal, new Target(value.scope(), value.parentId()), snapshot).then(replayed(stored, value));
    }

    private Mono<CommandReceipt<Folder>> applyFolderChange(Target target, Principal principal, WorkspaceSnapshot snapshot,
                                                           CommandIdentity identity, CommandMeta meta, String digest, FolderChange request) {
        var scope = target.scope();
        var ref = new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, target.articleId());
        return lockedFolder(target).flatMap(current -> {
                    var old = current.folder();
                    String destination = request.relocating() ? request.parent() : old.parentId();
                    if (old.version() != request.version() || request.placement() != null && !Objects.equals(destination, request.parent())) {
                        return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    }
                    Instant now = PlatformTimes.businessNow(clock);
                    String operationId = ids.nextId();
                    var hierarchy = request.relocating() ? folderHeight(target, Set.of()).flatMap(height ->
                            checkFolderAncestors(scope, destination, target.articleId(), height, new HashSet<>())) : Mono.<Void>empty();
                    var retirement = request.trash() ? requireEmptyFolder(target)
                            .then(Mono.defer(() -> retireContainerRules(target, ref, identity, meta, snapshot, operationId, now))) : Mono.<Void>empty();
                    var rank = request.placement() == null ? Mono.just(request.rank() == null ? old.rank() : request.rank())
                            : dropRank(scope, destination, target.articleId(), request.placement(), true);
                    return hierarchy.then(retirement).then(rank).flatMap(next -> persistFolderChange(target, current, destination,
                            request, next, principal, snapshot, identity, meta, digest, operationId, now));
                });
    }

    private Mono<CurrentFolder> lockedFolder(Target target) {
        return scoped(target, """
                        SELECT parent_id, name, sort_rank, state, version FROM arte_article_folder
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                        """).map((row, metadata) -> new CurrentFolder(new Folder(target.scope(), target.articleId(),
                        row.get("parent_id", String.class), row.get("name", String.class), row.get("sort_rank", Long.class),
                        row.get("version", Long.class)), row.get("state", String.class)))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<CommandReceipt<Folder>> persistFolderChange(Target target, CurrentFolder current, String parent, FolderChange request, long rank,
                                                              Principal principal, WorkspaceSnapshot snapshot, CommandIdentity identity, CommandMeta meta,
                                                              String digest, String operation, Instant now) {
        var old = current.folder();
        String name = request.name() == null ? old.name() : request.name();
        String state = request.trash() ? "TRASHED" : "ACTIVE";
        if (current.state().equals(state) && old.name().equals(name) && Objects.equals(old.parentId(), parent) && old.rank() == rank) {
            return redactFolderParent(principal, old, snapshot)
                    .flatMap(visible -> save(identity, digest, meta, operation, now, FOLDER_RESULT, visible, old.version()));
        }
        long version = Math.incrementExact(old.version());
        ArticleContracts.version(version);
        var next = new Folder(target.scope(), target.articleId(), parent, name, rank, version);
        var sql = scoped(target, """
                UPDATE arte_article_folder SET parent_id = :parent, name = :name, sort_rank = :rank, state = :state,
                    version = :version, updated_by = :actor, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :expected
                """).bind("name", name).bind("rank", rank).bind("state", state).bind("version", version)
                .bind("actor", principal.subjectId()).bind("now", now).bind("expected", old.version());
        var update = parent == null ? sql.bindNull("parent", String.class) : sql.bind("parent", parent);
        return written(update, meta).then(Mono.defer(() -> emitContainer(target, identity, meta, identity.commandType(), operation, version, now)))
                .then(Mono.defer(() -> redactFolderParent(principal, next, snapshot)))
                .flatMap(visible -> save(identity, digest, meta, operation, now, FOLDER_RESULT, visible, version));
    }

    private Mono<Integer> folderHeight(Target folder, Set<String> ancestors) {
        if (ancestors.size() >= MAX_FOLDER_DEPTH || ancestors.contains(folder.articleId())) {
            return Mono.error(new IllegalArgumentException("invalid folder hierarchy"));
        }
        var path = new HashSet<>(ancestors);
        path.add(folder.articleId());
        return folderChildHeight(folder, path, 0, 1);
    }

    private Mono<Integer> folderChildHeight(Target folder, Set<String> path, long offset, int height) {
        return scoped(folder, """
                        SELECT id FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space
                          AND parent_id = :article AND state = 'ACTIVE' ORDER BY sort_rank, id LIMIT :limit OFFSET :offset FOR UPDATE
                        """).bind("limit", FOLDER_CHILD_BATCH).bind("offset", offset).mapValue(String.class).all().collectList()
                .flatMap(children -> Flux.fromIterable(children).concatMap(child -> folderHeight(new Target(folder.scope(), child), path), 1)
                        .reduce(height, (maximum, childHeight) -> Math.max(maximum, 1 + childHeight))
                        .flatMap(next -> children.size() < FOLDER_CHILD_BATCH ? Mono.just(next)
                                : folderChildHeight(folder, path, offset + FOLDER_CHILD_BATCH, next)));
    }

    private Mono<Void> requireEmptyFolder(Target folder) {
        return scoped(folder, """
                        SELECT id FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space
                          AND parent_id = :article AND state = 'ACTIVE' LIMIT 1 FOR UPDATE
                        """).mapValue(String.class).one().switchIfEmpty(scoped(folder, """
                        SELECT article_id FROM arte_article_location WHERE tenant_id = :tenant AND workspace_id = :space
                          AND folder_id = :article LIMIT 1 FOR UPDATE
                        """).mapValue(String.class).one()).hasElement().flatMap(occupied -> occupied
                        ? Mono.error(new ArticleFailure(VERSION_CONFLICT)) : Mono.empty());
    }

    private Mono<Long> dropRank(Scope scope, String parent, String source, DropPlacement placement, boolean folders) {
        String candidates = folders ? """
                        SELECT id, sort_rank FROM arte_article_folder WHERE tenant_id = :tenant AND workspace_id = :space
                          AND state = 'ACTIVE' AND parent_id <=> :parent ORDER BY sort_rank, id FOR UPDATE
                        """ : """
                        SELECT l.article_id AS id, l.sort_rank FROM arte_article_location l
                        WHERE l.tenant_id = :tenant AND l.workspace_id = :space AND l.folder_id <=> :parent AND EXISTS (
                            SELECT 1 FROM arte_article_document d WHERE d.tenant_id = l.tenant_id AND d.workspace_id = l.workspace_id
                                AND d.id = l.article_id AND d.state = 'ACTIVE')
                        ORDER BY l.sort_rank, l.article_id FOR UPDATE
                        """;
        String table = folders ? "arte_article_folder" : "arte_article_location";
        String id = folders ? "id" : "article_id";
        var query = database.sql(candidates).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId());
        return (parent == null ? query.bindNull("parent", String.class) : query.bind("parent", parent))
                .map((row, metadata) -> new CatalogRank(row.get("id", String.class), row.get("sort_rank", Long.class))).all().collectList()
                .flatMap(rows -> {
                    var order = ArticleCatalogOrder.place(rows, source, placement.side(), placement.anchorId());
                    return Flux.fromIterable(order.relabel()).concatMap(rank -> scoped(new Target(scope, rank.id()), """
                                    UPDATE %s SET sort_rank = :rank, version = version + 1
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND %s = :article
                                    """.formatted(table, id)).bind("rank", rank.rank()).then(), 1).then(Mono.just(order.rank()));
                });
    }

    @Override
    public Mono<CommandReceipt<Position>> changePosition(Authentication auth, CommandMeta meta, Target target, long articleVersion,
                                                        long positionVersion, String folder, long rank, boolean reorder, String confirmation, DropPlacement placement) {
        ArticleContracts.version(articleVersion);
        ArticleContracts.version(positionVersion);
        ArticleContracts.version(rank);
        var scope = target.scope();
        if (placement != null) PlatformChecks.require(scope.equals(placement.scope()), "cannot move entries across workspaces");
        var request = new PositionChange(articleVersion, positionVersion, folder, rank, reorder, confirmation, placement);
        var actor = identities.requireCurrentActor(auth);
        return transactions.required(() -> actor.flatMap(current -> changePosition(current.actor().principal(), meta, target, request)));
    }

    private Mono<CommandReceipt<Position>> changePosition(Principal principal, CommandMeta meta, Target target, PositionChange request) {
        var scope = target.scope();
        List<String> fields = new ArrayList<>(Arrays.asList(target.articleId(), Long.toString(request.articleVersion()),
                Long.toString(request.positionVersion()), request.folder(), Long.toString(request.rank()), request.confirmation()));
        if (request.placement() != null) {
            fields.add(request.placement().side().name());
            fields.add(request.placement().anchorId());
        }
        String digest = DefaultCommandExecutor.digest(fields);
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        var identity = new CommandIdentity(principal.subjectId(), range, request.reorder() ? "article:reorder" : "article:move", meta.operationKey());
        return access.requireReadAndEdit(principal, target).flatMap(snapshot -> positionGuards(principal, snapshot, scope, request)
                .then(receipts.findCurrent(identity)).flatMap(stored -> replayPosition(principal, snapshot, target, stored, meta, digest))
                .switchIfEmpty(Mono.defer(() -> applyPosition(target, principal, snapshot, identity, meta, digest, request))));
    }

    @Override
    public Mono<CommandReceipt<Positions>> moveArticles(Authentication auth, CommandMeta meta, Scope scope, List<MoveItem> items,
                                                        String folder, String confirmation) {
        var requested = List.copyOf(items);
        var idsInOrder = requested.stream().map(MoveItem::articleId).toList();
        if (requested.isEmpty() || requested.size() > 48 || Set.copyOf(idsInOrder).size() != requested.size()) {
            return Mono.error(new IllegalArgumentException("invalid batch move"));
        }
        List<String> fields = new ArrayList<>(Arrays.asList(folder, confirmation));
        for (MoveItem item : requested) {
            fields.addAll(List.of(item.articleId(), Long.toString(item.articleVersion()), Long.toString(item.positionVersion())));
        }
        String digest = DefaultCommandExecutor.digest(fields);
        var actor = identities.requireCurrentActor(auth);
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, "article:batch-move", meta.operationKey());
            return access.folderOptionsWorkspace(principal, scope, false).flatMap(snapshot -> {
                var destination = folder == null ? Mono.<Void>empty() : access.requireEditableFolder(principal, new Target(scope, folder), snapshot);
                return destination.thenMany(Flux.fromIterable(requested).concatMap(item ->
                                access.requireReadAndEdit(principal, new Target(scope, item.articleId()), snapshot), 1))
                        .then(receipts.findCurrent(identity)).flatMap(stored -> replayBatchMove(stored, meta, digest, idsInOrder))
                        .switchIfEmpty(Mono.defer(() -> applyBatchMove(principal, scope, requested, folder, confirmation, meta, identity, digest)));
            });
        }));
    }

    private static Mono<CommandReceipt<Positions>> replayBatchMove(StoredCommandReceipt stored, CommandMeta meta, String digest, List<String> ids) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!POSITIONS_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.resultVersion() != 0
                || !(receipt.value() instanceof Positions positions) || !ids.equals(positions.items().stream().map(Position::articleId).toList())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, positions);
    }

    private Mono<CommandReceipt<Positions>> applyBatchMove(Principal principal, Scope scope, List<MoveItem> items, String folder,
                                                           String confirmation, CommandMeta meta, CommandIdentity identity, String digest) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return Flux.fromIterable(items).concatMap(item -> {
                    String key = DefaultCommandExecutor.digest(List.of(operation, item.articleId()));
                    var entry = new CommandMeta(key, meta.traceId());
                    var change = new PositionChange(item.articleVersion(), item.positionVersion(), folder, 0, false, confirmation, null);
                    return changePosition(principal, entry, new Target(scope, item.articleId()), change).map(CommandReceipt::value);
                }, 1).collectList().flatMap(positions -> save(identity, digest, meta, operation, accepted, POSITIONS_RESULT,
                        new Positions(List.copyOf(positions)), 0));
    }

    private Mono<Void> positionGuards(Principal principal, WorkspaceSnapshot snapshot, Scope scope, PositionChange request) {
        var placement = request.placement();
        var anchor = placement == null || placement.anchorId() == null ? Mono.<Void>empty()
                : access.requireRead(principal, new Target(scope, placement.anchorId()), snapshot);
        return request.folder() == null || request.reorder() && placement == null ? anchor
                : anchor.then(access.requireEditableFolder(principal, new Target(scope, request.folder()), snapshot));
    }

    private Mono<CommandReceipt<Position>> replayPosition(Principal principal, WorkspaceSnapshot snapshot, Target target,
                                                         StoredCommandReceipt stored, CommandMeta meta, String digest) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!POSITION_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Position value) || !target.articleId().equals(value.articleId()) || value.version() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return value.folderId() == null ? replayed(stored, value)
                : access.requireFolderRead(principal, new Target(target.scope(), value.folderId()), snapshot).then(replayed(stored, value));
    }

    private Mono<CommandReceipt<Position>> applyPosition(Target target, Principal principal, WorkspaceSnapshot snapshot, CommandIdentity identity,
                                                         CommandMeta meta, String digest, PositionChange request) {
        var scope = target.scope();
        return head(target).filter(current -> current.version() == request.articleVersion())
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then(scoped(target, """
                        SELECT folder_id, sort_rank, version FROM arte_article_location
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article FOR UPDATE
                        """).map((row, metadata) -> new Position(target.articleId(), row.get("folder_id", String.class),
                        row.get("sort_rank", Long.class), row.get("version", Long.class))).one())
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(old -> {
                    String folder = request.reorder() ? old.folderId() : request.folder();
                    if (old.version() != request.positionVersion() || request.placement() != null && !Objects.equals(folder, request.folder())) {
                        return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    }
                    var currentFolder = request.reorder() && request.placement() == null && folder != null
                            ? access.requireEditableFolder(principal, new Target(scope, folder), snapshot) : Mono.<Void>empty();
                    boolean moved = !Objects.equals(old.folderId(), folder);
                    var rules = moved ? sharing.confirm(scope, ARTICLE_FOLDER, folder, principal.subjectId(), request.confirmation())
                            : Mono.just(List.<R2dbcArticleContainerSharing.Rule>of());
                    var rank = request.placement() == null ? Mono.just(request.rank()) : dropRank(scope, folder, target.articleId(), request.placement(), false);
                    return currentFolder.then(rules).flatMap(confirmed -> rank.flatMap(value -> persistPosition(target, old, folder, value, request.articleVersion(),
                            confirmed, identity, meta, digest, snapshot)));
                });
    }

    private Mono<CommandReceipt<Position>> persistPosition(Target target, Position old, String folder, long rank, long articleVersion,
                                                           List<R2dbcArticleContainerSharing.Rule> rules, CommandIdentity identity, CommandMeta meta,
                                                           String digest, WorkspaceSnapshot snapshot) {
        Instant now = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        boolean moved = !Objects.equals(old.folderId(), folder);
        if (!moved && old.rank() == rank) return save(identity, digest, meta, operation, now, POSITION_RESULT, old, old.version());
        long version = Math.incrementExact(old.version());
        ArticleContracts.version(version);
        var next = new Position(target.articleId(), folder, rank, version);
        var sql = scoped(target, """
                UPDATE arte_article_location SET folder_id = :folder, sort_rank = :rank, version = :next, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND version = :expected
                """).bind("rank", rank).bind("next", version).bind("now", now).bind("expected", old.version());
        var update = folder == null ? sql.bindNull("folder", String.class) : sql.bind("folder", folder);
        var membership = moved ? Mono.defer(() -> updateFolderMembership(target, old.folderId(), folder, articleVersion, rules, identity, meta, snapshot, operation, now))
                : Mono.<Void>empty();
        return written(update, meta).then(membership)
                .then(Mono.defer(() -> emitContainer(target, identity, meta, "article:position:changed", operation, version, now)))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, now, POSITION_RESULT, next, version)));
    }

    private Mono<Void> updateFolderMembership(Target target, String previous, String destination, long version,
                                             List<R2dbcArticleContainerSharing.Rule> rules, CommandIdentity identity, CommandMeta meta,
                                             WorkspaceSnapshot snapshot, String operation, Instant now) {
        long next = Math.incrementExact(version);
        ArticleContracts.version(next);
        var scope = target.scope();
        var unlink = previous == null ? Mono.<Void>empty() : sharing.advanceFolder(scope, previous).then(Mono.defer(() ->
                invalidateAutomaticSource(new Target(scope, previous), new ResourceRef(scope.tenantId(), ARTICLE_FOLDER, previous),
                        identity, meta, snapshot, operation, now)));
        return written(scoped(target, """
                        UPDATE arte_article_document SET version = :next WHERE tenant_id = :tenant AND workspace_id = :space
                          AND id = :article AND version = :expected
                        """).bind("next", next).bind("expected", version), meta)
                .then(projections.metadata(target, next, now)).then(advanceFolderGeneration(target, meta)).flatMap(generation ->
                        destination == null ? unlink : unlink.then(sharing.advanceFolder(scope, destination))
                                .then(Mono.defer(() -> sharing.enqueue(target, identity.actorSubjectId(), generation, rules))));
    }

    private Mono<Long> advanceFolderGeneration(Target target, CommandMeta meta) {
        return scoped(target, """
                        SELECT generation FROM arte_article_folder_membership WHERE tenant_id = :tenant AND workspace_id = :space
                          AND article_id = :article FOR UPDATE
                        """).mapValue(Long.class).one().defaultIfEmpty(0L).flatMap(current -> {
                    long next = Math.incrementExact(current);
                    var sql = current == 0 ? scoped(target, """
                            INSERT INTO arte_article_folder_membership (tenant_id, workspace_id, article_id, generation)
                            VALUES (:tenant, :space, :article, :next)
                            """) : scoped(target, """
                            UPDATE arte_article_folder_membership SET generation = :next WHERE tenant_id = :tenant AND workspace_id = :space
                              AND article_id = :article AND generation = :expected
                            """).bind("expected", current);
                    return written(sql.bind("next", next), meta).thenReturn(next);
                });
    }

    Mono<Tags> tags(Target target) {
        return head(target).flatMap(current -> scoped(target, """
                        SELECT t.name FROM arte_article_document_tag d JOIN arte_article_tag t
                          ON t.tenant_id = d.tenant_id AND t.workspace_id = d.workspace_id AND t.id = d.tag_id
                        WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.article_id = :article
                        ORDER BY t.normalized_name FOR SHARE
                        """).mapValue(String.class).all().collectList().map(names -> new Tags(target.articleId(), names, current.version())));
    }

    @Override
    public Mono<CommandReceipt<Tags>> setTags(Authentication auth, CommandMeta meta, Target target, long expected, List<String> names) {
        ArticleContracts.version(expected);
        if (names.size() > 50) return Mono.error(new ArticleFailure(LIMIT_EXCEEDED));
        Map<String, String> requested = new TreeMap<>();
        for (String name : names) requested.putIfAbsent(ArticleOrganizationService.normalizeTag(name), PlatformChecks.name(name));
        List<String> fields = new ArrayList<>(List.of(target.articleId(), Long.toString(expected)));
        requested.forEach((normalized, display) -> fields.addAll(List.of(normalized, display)));
        String digest = DefaultCommandExecutor.digest(fields);
        var actor = identities.requireCurrentActor(auth);
        var scope = target.scope();
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, "article:tags:set", meta.operationKey());
            return access.requireReadAndEdit(principal, target).then(receipts.findCurrent(identity)).flatMap(stored -> {
                if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                var receipt = stored.receipt();
                if (!TAGS_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                        || !(receipt.value() instanceof Tags tags) || !target.articleId().equals(tags.articleId()) || receipt.resultVersion() != tags.articleVersion()) {
                    return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
                }
                return replayed(stored, tags);
            }).switchIfEmpty(Mono.defer(() -> applyTags(target, identity, meta, digest, expected, requested)));
        }));
    }

    private Mono<CommandReceipt<Tags>> applyTags(Target target, CommandIdentity identity, CommandMeta meta, String digest,
                                                 long expected, Map<String, String> requested) {
        return tags(target).flatMap(current -> {
            if (current.articleVersion() != expected) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            Instant now = PlatformTimes.businessNow(clock);
            String operation = ids.nextId();
            var existing = current.names().stream().map(ArticleOrganizationService::normalizeTag).collect(Collectors.toSet());
            if (existing.equals(requested.keySet())) return save(identity, digest, meta, operation, now, TAGS_RESULT, current, expected);
            long next = Math.incrementExact(expected);
            ArticleContracts.version(next);
            var scope = target.scope();
            return Flux.fromIterable(requested.entrySet()).concatMap(entry -> findOrCreateTag(scope, entry.getKey(), entry.getValue(), meta), 1)
                    .collectList().flatMap(ids -> scoped(target, """
                                    DELETE FROM arte_article_document_tag WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                                    """).then().thenMany(Flux.fromIterable(ids).concatMap(id -> written(scoped(target, """
                                    INSERT INTO arte_article_document_tag (tenant_id, workspace_id, article_id, tag_id) VALUES (:tenant, :space, :article, :tag)
                                    """).bind("tag", id), meta), 1)).then())
                    .then(written(scoped(target, """
                            UPDATE arte_article_document SET version = :next WHERE tenant_id = :tenant AND workspace_id = :space
                              AND id = :article AND version = :expected
                            """).bind("next", next).bind("expected", expected), meta))
                    .then(projections.metadata(target, next, now))
                    .then(Mono.defer(() -> emitContainer(target, identity, meta, "article:tags:changed", operation, next, now)))
                    .then(Mono.defer(() -> tags(target))).flatMap(tags -> save(identity, digest, meta, operation, now, TAGS_RESULT, tags, next));
        });
    }

    private Mono<String> findOrCreateTag(Scope scope, String normalized, String display, CommandMeta meta) {
        return database.sql("""
                        SELECT id FROM arte_article_tag WHERE tenant_id = :tenant AND workspace_id = :space AND normalized_name = :normalized FOR UPDATE
                        """).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId()).bind("normalized", normalized)
                .mapValue(String.class).one().switchIfEmpty(Mono.defer(() -> {
                    String id = ids.nextId();
                    var insert = database.sql("""
                            INSERT INTO arte_article_tag (id, tenant_id, workspace_id, name, normalized_name)
                            VALUES (:id, :tenant, :space, :name, :normalized)
                            """).bind("id", id).bind("tenant", scope.tenantId()).bind("space", scope.workspaceId())
                            .bind("name", display).bind("normalized", normalized);
                    return written(insert, meta).thenReturn(id);
                }));
    }

    /**
     * 文章移动或排序的正文版本、位置版本和目标目录条件。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:47 ✾
     */
    private record PositionChange(long articleVersion, long positionVersion, String folder, long rank, boolean reorder,
                                  String confirmation, DropPlacement placement) { }

    /**
     * 目录命令的预期版本、位置和名称变更。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:40 ✾
     */
    private record FolderChange(long version, String name, String parent, Long rank, DropPlacement placement, boolean relocating, boolean trash) { }

    /**
     * 同一事务中锁定的目录资料与当前状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:40 ✾
     */
    private record CurrentFolder(Folder folder, String state) { }

    @Override
    public Mono<CommandReceipt<CollectionView>> createCollection(Authentication auth, CommandMeta meta, Scope scope,
                                                               String name, String description, String cover) {
        String title = PlatformChecks.name(name);
        String about = PlatformChecks.description(description);
        String safeCover = new Metadata("", cover).cover();
        String digest = DefaultCommandExecutor.digest(Arrays.asList(title, about, safeCover));
        var actor = identities.requireCurrentActor(auth);
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, "article:collection:create", meta.operationKey());
            return access.requireCollectionCreate(principal, scope).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(stored -> replayCollection(stored, meta, digest, principal, snapshot))
                    .switchIfEmpty(Mono.defer(() -> insertCollection(identity, meta, digest, principal, snapshot, title, about, safeCover,
                            "article:collection:created", List.of()))));
        }));
    }

    @Override
    public Mono<CommandReceipt<CollectionView>> copyCollection(Authentication auth, CommandMeta meta, Container source, long version,
                                                             long membershipVersion, String name, String description, String cover, List<String> selection) {
        var ref = source.resource();
        var scope = source.scope();
        if (!COLLECTION.equals(ref.type())) return Mono.error(new IllegalArgumentException("collection resource required"));
        PlatformChecks.version(version, "version");
        PlatformChecks.version(membershipVersion, "membershipVersion");
        if (selection.size() > 98 || Set.copyOf(selection).size() != selection.size()) {
            return Mono.error(new IllegalArgumentException("invalid copy selection"));
        }
        String title = PlatformChecks.name(name);
        String about = PlatformChecks.description(description);
        String safeCover = new Metadata("", cover).cover();
        List<String> fields = new ArrayList<>(Arrays.asList(ref.resourceId(), Long.toString(version), Long.toString(membershipVersion), title, about, safeCover));
        fields.addAll(selection);
        String digest = DefaultCommandExecutor.digest(fields);
        var members = selection.stream().map(id -> {
            ArticleContracts.resourceId(id);
            return new ResourceRef(scope.tenantId(), ARTICLE, id);
        }).toList();
        var actor = identities.requireCurrentActor(auth);
        var target = new Target(scope, ref.resourceId());
        var range = new CommandScope(scope.tenantId(), scope.workspaceId());
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, "article:collection:copy", meta.operationKey());
            return access.requireCollectionRead(principal, scope, ref).flatMap(snapshot -> access.requireCollectionCreate(snapshot)
                    .thenMany(Flux.fromIterable(members).concatMap(member -> access.requireRead(principal, new Target(scope, member.resourceId()), snapshot), 1))
                    .then(receipts.findCurrent(identity)).flatMap(stored -> replayCollection(stored, meta, digest, principal, snapshot))
                    .switchIfEmpty(Mono.defer(() -> currentCollection(target, ref).flatMap(collection -> {
                        var value = collection.view().collection();
                        if (value.version() != version || value.membershipVersion() != membershipVersion) {
                            return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                        }
                        return selectedRelations(target, members).flatMap(selected -> selected.size() == members.size()
                                ? insertCollection(identity, meta, digest, principal, snapshot, title, about, safeCover, "article:collection:copied",
                                        selected.stream().map(row -> new ResourceRef(scope.tenantId(), ARTICLE, row.articleId())).toList())
                                : Mono.error(new ArticleFailure(VERSION_CONFLICT)));
                    }))));
        }));
    }

    private Mono<CommandReceipt<CollectionView>> replayCollection(StoredCommandReceipt stored, CommandMeta meta, String digest,
                                                                 Principal principal, WorkspaceSnapshot snapshot) {
        var view = savedCollection(stored, meta, digest, snapshot.workspace().scope());
        return access.requireCollectionRead(principal, snapshot, view.collection().resource()).then(replayed(stored, view));
    }

    private static CollectionView savedCollection(StoredCommandReceipt stored, CommandMeta meta, String digest, Scope scope) {
        if (!stored.requestDigest().equals(digest)) throw new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId());
        var receipt = stored.receipt();
        if (!COLLECTION_VIEW_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof CollectionView view) || !scope.equals(view.collection().scope())
                || receipt.resultVersion() != view.collection().version()) {
            throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId());
        }
        return view;
    }

    private Mono<CommandReceipt<CollectionView>> insertCollection(CommandIdentity identity, CommandMeta meta, String digest,
                                                                  Principal principal, WorkspaceSnapshot snapshot, String title,
                                                                  String description, String cover, String event, List<ResourceRef> members) {
        var scope = snapshot.workspace().scope();
        var target = new Target(scope, ids.nextId());
        var ref = new ResourceRef(scope.tenantId(), COLLECTION, target.articleId());
        long membershipVersion = members.isEmpty() ? 0 : 1;
        var value = new CollectionView(new ResourceCollection(scope, ref, ARTICLE, title, description, 0, membershipVersion), cover);
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var insert = scoped(target, """
                INSERT INTO arte_article_collection (id, tenant_id, workspace_id, name, description, cover_ref, state,
                    version, membership_version, created_by, updated_at)
                VALUES (:article, :tenant, :space, :name, :description, :cover, 'ACTIVE', 0, 0, :subject, :now)
                """).bind("name", title).bind("description", description).bind("subject", principal.subjectId()).bind("now", accepted);
        insert = cover == null ? insert.bindNull("cover", String.class) : insert.bind("cover", cover);
        var copyMembers = members.isEmpty() ? Mono.<Void>empty() : Mono.defer(() -> addCollectionMembers(target, members, meta,
                principal.subjectId(), accepted, List.of()).then(advanceCollectionMembers(target, 0, 1, meta)));
        return written(insert, meta).then(Mono.defer(() -> registerCreated(target, COLLECTION, 0, principal, snapshot,
                        new CommandMeta(operation, meta.traceId()))))
                .then(copyMembers)
                .then(Mono.defer(() -> emitContainer(target, identity, meta, event, operation, 0, accepted)))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, COLLECTION_VIEW_RESULT, value, 0)));
    }

    private Mono<Void> emitContainer(Target target, CommandIdentity identity, CommandMeta meta, String type, String operation, long version, Instant now) {
        return emitChange(target.scope(), target.articleId(), identity, meta, type, operation, version, now);
    }

    private Mono<Void> emitChange(Scope scope, String resourceId, CommandIdentity identity, CommandMeta meta, String type, String operation,
                                  long version, Instant now) {
        return audit(scope, identity.actorSubjectId(), type, operation, resourceId, now, meta)
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), type, 1, version, now,
                        Map.of("resourceId", resourceId))))).then();
    }

    @Override
    public Mono<CommandReceipt<CollectionView>> updateCollection(Authentication auth, CommandMeta meta, Container input,
                                                               long expected, String name, String description, String cover, String operation) {
        var ref = input.resource();
        if (!COLLECTION.equals(ref.type())) return Mono.error(new IllegalArgumentException("collection resource required"));
        PlatformChecks.version(expected, "expectedVersion");
        Action permission = switch (operation) {
            case "update" -> COLLECTION_EDIT;
            case "trash" -> COLLECTION_DELETE;
            case "restore" -> COLLECTION_RESTORE;
            default -> throw new IllegalArgumentException("invalid collection operation");
        };
        boolean edit = permission.equals(COLLECTION_EDIT);
        var change = new CollectionChange(expected, edit ? PlatformChecks.name(name) : null,
                edit ? PlatformChecks.description(description) : null, new Metadata("", cover).cover(), permission.equals(COLLECTION_DELETE));
        var target = new Target(input.scope(), ref.resourceId());
        var actor = identities.requireCurrentActor(auth);
        String digest = DefaultCommandExecutor.digest(Arrays.asList(ref.resourceId(), Long.toString(expected), change.name(),
                change.description(), change.cover()));
        var range = new CommandScope(input.scope().tenantId(), input.scope().workspaceId());
        String type = "article:collection:" + operation;
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), range, type, meta.operationKey());
            return access.requireCollectionAction(principal, input.scope(), ref, permission).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(stored -> {
                        var value = savedCollection(stored, meta, digest, target.scope());
                        return ref.equals(value.collection().resource()) ? replayed(stored, value)
                                : Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
                    }).switchIfEmpty(Mono.defer(() -> changeCollection(target, ref, identity, meta, digest, snapshot, change))));
        }));
    }

    private Mono<CommandReceipt<CollectionView>> changeCollection(Target target, ResourceRef ref, CommandIdentity identity,
                                                                 CommandMeta meta, String digest, WorkspaceSnapshot snapshot, CollectionChange change) {
        return currentCollection(target, ref).flatMap(current -> {
                    var original = current.view();
                    var old = original.collection();
                    if (change.version() != old.version()) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    boolean edit = change.name() != null;
                    String name = edit ? change.name() : old.name();
                    String about = edit ? change.description() : old.description();
                    String cover = edit ? change.cover() : original.cover();
                    String state = change.trash() ? "TRASHED" : "ACTIVE";
                    Instant now = PlatformTimes.businessNow(clock);
                    String operationId = ids.nextId();
                    if (current.state().equals(state) && old.name().equals(name) && old.description().equals(about) && Objects.equals(original.cover(), cover)) {
                        return save(identity, digest, meta, operationId, now, COLLECTION_VIEW_RESULT, original, old.version());
                    }
                    long version = Math.incrementExact(old.version());
                    var updated = new CollectionView(new ResourceCollection(old.scope(), old.resource(), old.memberType(), name, about,
                            version, old.membershipVersion()), cover);
                    var sql = scoped(target, """
                            UPDATE arte_article_collection SET name = :name, description = :description, cover_ref = :cover,
                                state = :state, version = :version, updated_at = :time
                            WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND version = :expected
                            """).bind("name", name).bind("description", about).bind("state", state).bind("version", version)
                            .bind("time", now).bind("expected", old.version());
                    var update = cover == null ? sql.bindNull("cover", String.class) : sql.bind("cover", cover);
                    var retire = change.trash() ? retireContainerRules(target, ref, identity, meta, snapshot, operationId, now) : Mono.empty();
                    return retire.then(written(update, meta))
                            .then(Mono.defer(() -> emitContainer(target, identity, meta, identity.commandType(), operationId, version, now)))
                            .then(Mono.defer(() -> save(identity, digest, meta, operationId, now, COLLECTION_VIEW_RESULT, updated, version)));
                });
    }

    private Mono<CurrentCollection> currentCollection(Target target, ResourceRef ref) {
        return scoped(target, """
                        SELECT name, description, cover_ref, state, version, membership_version FROM arte_article_collection
                        WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                        """).map((row, metadata) -> new CurrentCollection(new CollectionView(new ResourceCollection(target.scope(), ref, ARTICLE,
                        row.get("name", String.class), row.get("description", String.class), row.get("version", Long.class),
                        row.get("membership_version", Long.class)), row.get("cover_ref", String.class)), row.get("state", String.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> retireContainerRules(Target target, ResourceRef ref, CommandIdentity identity, CommandMeta meta,
                                            WorkspaceSnapshot snapshot, String operation, Instant now) {
        return scoped(target, """
                        UPDATE arte_article_share_rule SET mode = 'REVOKED', version = version + 1
                        WHERE tenant_id = :tenant AND workspace_id = :space AND container_kind = :kind AND container_id = :article
                          AND mode = 'AUTOMATIC'
                        """).bind("kind", ref.type().value()).fetch().rowsUpdated().filter(count -> count > 0)
                .flatMap(ignored -> resourceSourceChanged(target, ref, identity, meta, snapshot, operation, now));
    }

    private Mono<Void> resourceSourceChanged(Target target, ResourceRef ref, CommandIdentity identity, CommandMeta meta,
                                              WorkspaceSnapshot snapshot, String operation, Instant now) {
        return changeResourceAcl(target, ref, identity, meta, snapshot, operation, now, "resource:source-changed").then();
    }

    private Mono<Long> changeResourceAcl(Target target, ResourceRef ref, CommandIdentity identity, CommandMeta meta,
                                          WorkspaceSnapshot snapshot, String operation, Instant now, String event) {
        return access.advanceResourceAcl(target.scope(), ref).flatMap(aclVersion ->
                publishResourceAclChange(target, ref, identity, meta, snapshot, operation, now, event, aclVersion).thenReturn(aclVersion));
    }

    private Mono<Void> publishResourceAclChange(Target target, ResourceRef ref, CommandIdentity identity, CommandMeta meta,
                                                WorkspaceSnapshot snapshot, String operation, Instant now, String event, long aclVersion) {
        return bumpWorkspaceAccess(snapshot, meta)
                .then(Mono.defer(() -> outbox.append(new PublicEvent(ids.nextId(), identity.scope(), event,
                        1, aclVersion, now, Map.of("resourceType", ref.type().value(), "resourceId", target.articleId(), "operationId", operation)))))
                .then(Mono.defer(() -> audit(target, identity.actorSubjectId(), event, operation, now, meta)));
    }

    @Override
    public Mono<CommandReceipt<ResourceCollection>> changeCollectionMembers(Authentication auth, CollectionMemberChange change,
                                                                             String sharingConfirmation) {
        var scope = change.scope();
        var collection = new Target(scope, change.collection().resourceId());
        var meta = change.meta();
        List<String> fields = new ArrayList<>(List.of(collection.articleId(), Long.toString(change.expectedMembershipVersion()), change.operation().name()));
        for (var member : change.members()) {
            if (!ARTICLE.equals(member.type())) throw new IllegalArgumentException("collection members must be articles");
            fields.add(member.resourceId());
        }
        fields.add(sharingConfirmation);
        String digest = DefaultCommandExecutor.digest(fields);
        var actor = identities.requireCurrentActor(auth);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "article:collection:members", meta.operationKey());
            return access.requireCollectionAction(principal, scope, change.collection(), COLLECTION_EDIT).flatMap(snapshot ->
                    Flux.fromIterable(change.members()).concatMap(member -> access.requireRead(principal, new Target(scope, member.resourceId()), snapshot), 1)
                            .then(receipts.findCurrent(identity)).flatMap(stored -> replayCollectionMembers(stored, meta, digest, change))
                            .switchIfEmpty(Mono.defer(() -> applyCollectionMembers(collection, change, identity, digest, snapshot, sharingConfirmation))));
        }));
    }

    private static Mono<CommandReceipt<ResourceCollection>> replayCollectionMembers(StoredCommandReceipt stored, CommandMeta meta,
                                                                                   String digest, CollectionMemberChange change) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!COLLECTION_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ResourceCollection collection) || !change.scope().equals(collection.scope())
                || !change.collection().equals(collection.resource()) || receipt.resultVersion() != collection.membershipVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, collection);
    }

    private Mono<CommandReceipt<ResourceCollection>> applyCollectionMembers(Target target, CollectionMemberChange change, CommandIdentity identity,
                                                                            String digest, WorkspaceSnapshot snapshot, String confirmation) {
        var meta = change.meta();
        return currentCollection(target, change.collection()).map(current -> current.view().collection()).flatMap(collection -> {
            change.validateAgainst(collection);
            return selectedRelations(target, change.members()).flatMap(existing -> {
                var actual = change.membersToChange(existing.stream().map(row -> new ResourceRef(target.scope().tenantId(), ARTICLE, row.articleId())).toList());
                Instant accepted = PlatformTimes.businessNow(clock);
                String operation = ids.nextId();
                if (actual.isEmpty()) return save(identity, digest, meta, operation, accepted, COLLECTION_RESULT, collection, collection.membershipVersion());
                long next = Math.incrementExact(collection.membershipVersion());
                var rules = change.operation() == CollectionMemberOperation.ADD
                        ? sharing.confirm(target.scope(), COLLECTION, target.articleId(), identity.actorSubjectId(), confirmation) : Mono.just(List.<R2dbcArticleContainerSharing.Rule>of());
                return rules.flatMap(currentRules -> advanceCollectionMembers(target, collection.membershipVersion(), next, meta).then(Mono.defer(() -> switch (change.operation()) {
                    case ADD -> addCollectionMembers(target, actual, meta, identity.actorSubjectId(), accepted, currentRules);
                    case REMOVE -> removeCollectionMembers(target, actual, identity, meta, snapshot, operation, accepted);
                    case REORDER -> reorderCollectionMembers(target, actual, existing);
                }))).then(Mono.defer(() -> emitContainer(target, identity, meta, identity.commandType(), operation, next, accepted)))
                        .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, COLLECTION_RESULT,
                                new ResourceCollection(collection.scope(), collection.resource(), collection.memberType(), collection.name(),
                                        collection.description(), collection.version(), next), next)));
            });
        });
    }

    private Mono<Void> advanceCollectionMembers(Target target, long expected, long next, CommandMeta meta) {
        return written(scoped(target, """
                UPDATE arte_article_collection SET membership_version = :next
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND membership_version = :expected
                """).bind("next", next).bind("expected", expected), meta);
    }

    private Mono<List<CollectionRelation>> selectedRelations(Target target, List<ResourceRef> members) {
        if (members.isEmpty()) return Mono.just(List.of());
        return scoped(target, """
                        SELECT article_id, sort_rank FROM arte_article_collection_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND active_slot = 1
                          AND article_id IN (:members) ORDER BY sort_rank, article_id FOR UPDATE
                        """).bind("members", members.stream().map(ResourceRef::resourceId).toList())
                .map((row, metadata) -> new CollectionRelation(row.get("article_id", String.class), row.get("sort_rank", Long.class)))
                .all().collectList();
    }

    private Mono<Void> addCollectionMembers(Target target, List<ResourceRef> actual, CommandMeta meta, String actor, Instant now,
                                            List<R2dbcArticleContainerSharing.Rule> rules) {
        return scoped(target, """
                        SELECT sort_rank FROM arte_article_collection_item
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND active_slot = 1
                        ORDER BY sort_rank DESC LIMIT 1 FOR UPDATE
                        """).mapValue(Long.class).one().defaultIfEmpty(0L).flatMapMany(last -> Flux.fromIterable(actual).index().concatMap(indexed -> {
                    String article = indexed.getT2().resourceId();
                    long rank = Math.addExact(last, Math.incrementExact(indexed.getT1()));
                    return scoped(target, """
                                    SELECT relation_generation FROM arte_article_collection_item
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND article_id = :member
                                    ORDER BY relation_generation DESC LIMIT 1 FOR UPDATE
                                    """).bind("member", article).mapValue(Long.class).one().defaultIfEmpty(0L).map(Math::incrementExact)
                            .flatMap(generation -> written(scoped(target, """
                                            INSERT INTO arte_article_collection_item (tenant_id, workspace_id, collection_id, article_id,
                                                relation_generation, active_slot, sort_rank, added_by, added_at)
                                            VALUES (:tenant, :space, :article, :member, :generation, 1, :rank, :actor, :now)
                                            """).bind("member", article).bind("generation", generation).bind("rank", rank).bind("actor", actor).bind("now", now), meta)
                                    .then(Mono.defer(() -> sharing.enqueue(new Target(target.scope(), article), actor, generation, rules))));
                }, 1)).then();
    }

    private Mono<Void> removeCollectionMembers(Target target, List<ResourceRef> actual, CommandIdentity identity, CommandMeta meta,
                                               WorkspaceSnapshot snapshot, String operation, Instant now) {
        return Flux.fromIterable(actual).concatMap(member -> written(scoped(target, """
                        UPDATE arte_article_collection_item SET active_slot = NULL
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND article_id = :member AND active_slot = 1
                        """).bind("member", member.resourceId()), meta), 1).then(Mono.defer(() -> invalidateAutomaticSource(target,
                        new ResourceRef(target.scope().tenantId(), COLLECTION, target.articleId()), identity, meta, snapshot, operation, now)));
    }

    private Mono<Void> invalidateAutomaticSource(Target target, ResourceRef ref, CommandIdentity identity, CommandMeta meta,
                                                WorkspaceSnapshot snapshot, String operation, Instant now) {
        return scoped(target, """
                        SELECT id FROM arte_article_share_rule WHERE tenant_id = :tenant AND workspace_id = :space
                          AND container_kind = :kind AND container_id = :article AND mode = 'AUTOMATIC' LIMIT 1 FOR UPDATE
                        """).bind("kind", ref.type().value()).mapValue(String.class).one()
                .flatMap(ignored -> resourceSourceChanged(target, ref, identity, meta, snapshot, operation, now)).then();
    }

    private Mono<Void> reorderCollectionMembers(Target target, List<ResourceRef> actual, List<CollectionRelation> original) {
        return Flux.range(0, actual.size()).concatMap(index -> scoped(target, """
                        UPDATE arte_article_collection_item SET sort_rank = :rank
                        WHERE tenant_id = :tenant AND workspace_id = :space AND collection_id = :article AND article_id = :member AND active_slot = 1
                        """).bind("rank", original.get(index).rank()).bind("member", actual.get(index).resourceId()).then(), 1).then();
    }

    /**
     * 集合中当前成员的文章标识和排序位置。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:28 ✾
     */
    private record CollectionRelation(String articleId, long rank) { }

    /**
     * 集合编辑或生命周期操作的期望版本及名称、描述、封面变更。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:22 ✾
     */
    private record CollectionChange(long version, String name, String description, String cover, boolean trash) { }

    /**
     * 同一事务内锁定的集合资料及生命周期状态。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 10:22 ✾
     */
    private record CurrentCollection(CollectionView view, String state) { }

    Mono<WorkspaceSnapshot> requireCollectionRead(Principal principal, Scope scope, ResourceRef resource) {
        return access.requireCollectionRead(principal, scope, resource).onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND));
    }

    Mono<Void> requireRead(Principal principal, Target target, WorkspaceSnapshot snapshot) {
        return access.requireRead(principal, target, snapshot).onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND));
    }

    @Override
    public Mono<CommandReceipt<Checkpoint>> checkpoint(Authentication authentication, CommandMeta meta, Target target, long revisionNo, String name) {
        ArticleContracts.version(revisionNo);
        if (name == null || name.isBlank() || name.length() > 100) return Mono.error(new IllegalArgumentException("invalid checkpoint name"));
        var actor = identities.requireCurrentActor(authentication);
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        var digest = DefaultCommandExecutor.digest(List.of(target.articleId(), Long.toString(revisionNo), name));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, CHECKPOINT, meta.operationKey());
            return access.requireReadAndEdit(principal, target).then(receipts.findCurrent(identity))
                    .flatMap(saved -> replay(saved, digest, meta, target))
                    .switchIfEmpty(Mono.defer(() -> apply(identity, digest, meta, target, revisionNo, name)));
        }));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> save(Authentication authentication, Save input) {
        var content = codec.validate(input.document());
        var target = new Target(input.scope(), input.articleId());
        return revise(authentication, input.meta(), target, "article:save", input.expectedVersion(),
                List.of(input.title(), Long.toString(input.expectedVersion()), input.reason().name(), content.digest()),
                (head, previous) -> Mono.just(new RevisionChange(input.title(), previous.snapshot().metadata(), content, input.reason().name(), null)));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> updateMetadata(Authentication authentication, CommandMeta meta, Target target, long expected,
                                                             String title, Metadata metadata) {
        if (title == null || title.length() > 500) return Mono.error(new IllegalArgumentException("invalid article title"));
        ArticleContracts.version(expected);
        Objects.requireNonNull(metadata, "metadata");
        List<String> fields = new ArrayList<>(Arrays.asList(Long.toString(expected), title, metadata.summary(), metadata.cover(), metadata.articleType()));
        if (metadata.coverAttachmentId() != null) fields.add(metadata.coverAttachmentId());
        return revise(authentication, meta, target, "article:metadata", expected, fields,
                (head, previous) -> Mono.just(new RevisionChange(title, metadata, previous.content(), "METADATA", null)));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> restore(Authentication authentication, CommandMeta meta, Target target, long expected, long sourceRevision) {
        ArticleContracts.version(expected);
        ArticleContracts.version(sourceRevision);
        return revise(authentication, meta, target, "article:revision:restore", expected, List.of(Long.toString(expected), Long.toString(sourceRevision)),
                (head, previous) -> (head.revision() == sourceRevision ? Mono.just(previous) : revision(target, sourceRevision))
                        .map(source -> new RevisionChange(source.snapshot().title(), source.snapshot().metadata(), source.content(), "RESTORE", sourceRevision)));
    }

    @Override
    public Mono<CommandReceipt<DraftReceipt>> createDraft(Authentication authentication, CommandMeta meta, Target target, String editorInstance,
                                                         long baseVersion, long baseRevision, DocumentInput document) {
        PlatformChecks.id(editorInstance, "editorInstance");
        ArticleContracts.version(baseVersion);
        ArticleContracts.version(baseRevision);
        var content = codec.validate(document);
        return writeDraft(authentication, meta, target, "article:draft:create",
                List.of(editorInstance, Long.toString(baseVersion), Long.toString(baseRevision), content.digest()),
                (principal, snapshot) -> head(target).flatMap(head -> {
                    if (head.version() != baseVersion || head.revision() != baseRevision) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    String id = ids.nextId();
                    Instant now = PlatformTimes.businessNow(clock);
                    return written(scoped(target, """
                                    INSERT INTO arte_article_draft
                                    (id, tenant_id, workspace_id, article_id, subject_id, editor_instance, base_revision, base_article_version,
                                     draft_revision, document_schema, digest_version, canonical_json, digest, state, created_at, updated_at)
                                    VALUES (:id, :tenant, :space, :article, :subject, :editor, :revision, :version,
                                             0, :schema, :digestVersion, :json, :digest, 'EDITING', :now, :now)
                                    """).bind("id", id).bind("subject", principal.subjectId()).bind("editor", editorInstance)
                            .bind("revision", baseRevision).bind("version", baseVersion).bind("schema", content.schemaVersion())
                            .bind("digestVersion", ArticleDocumentCodec.DIGEST_VERSION).bind("json", content.json())
                            .bind("digest", content.digest()).bind("now", now), meta)
                            .then(bindings.bindDraft(principal, snapshot, target, content, id, 0, baseRevision, null))
                            .thenReturn(new DraftReceipt(target.articleId(), id, 0, baseVersion, baseRevision, "EDITING"));
                }));
    }

    @Override
    public Mono<CommandReceipt<DraftReceipt>> syncDraft(Authentication authentication, SyncDraft command) {
        var target = new Target(command.scope(), command.articleId());
        var content = codec.validate(command.document());
        long expected = command.expectedDraftRevision();
        return writeDraft(authentication, command.meta(), target, "article:draft:save",
                List.of(command.draftId(), command.editorInstance(), Long.toString(expected),
                        Long.toString(command.baseArticleVersion()), Long.toString(command.baseRevision()), content.digest()),
                (principal, snapshot) -> ownDraft(target, command.draftId(), principal.subjectId()).flatMap(draft -> {
                    var previous = draft.draft();
                    if (previous.baseArticleVersion() != command.baseArticleVersion() || previous.baseRevision() != command.baseRevision())
                        return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
                    long next = nextDraftRevision(expected);
                    return saveDraft(target, principal.subjectId(), previous.draftId(), command.editorInstance(), expected, content)
                            .then(bindings.bindDraft(principal, snapshot, target, content, previous.draftId(), next, previous.baseRevision(), expected))
                            .thenReturn(new DraftReceipt(target.articleId(), previous.draftId(), next, previous.baseArticleVersion(), previous.baseRevision(), "EDITING"));
                }));
    }

    @Override
    public Mono<CommandReceipt<DraftReceipt>> discardDraft(Authentication authentication, CommandMeta meta, Target target, String draftId, long expected) {
        ArticleContracts.resourceId(draftId);
        ArticleContracts.version(expected);
        return writeDraft(authentication, meta, target, "article:draft:discard", List.of(draftId, Long.toString(expected)),
                (principal, snapshot) -> ownDraft(target, draftId, principal.subjectId()).flatMap(draft -> {
                    var previous = draft.draft();
                    long next = nextDraftRevision(expected);
                    return finishDraft(target, principal.subjectId(), draftId, expected, "DISCARDED")
                            .thenReturn(new DraftReceipt(target.articleId(), draftId, next, previous.baseArticleVersion(), previous.baseRevision(), "DISCARDED"));
                }));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> commitDraft(Authentication authentication, CommandMeta meta, Target target, String draftId,
                                                        long expectedDraftRevision, long expectedArticleVersion) {
        ArticleContracts.resourceId(draftId);
        ArticleContracts.version(expectedDraftRevision);
        ArticleContracts.version(expectedArticleVersion);
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        String digest = DefaultCommandExecutor.digest(List.of(target.articleId(), draftId, Long.toString(expectedDraftRevision),
                Long.toString(expectedArticleVersion)));
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, "article:draft:commit", meta.operationKey());
            return access.requireReadAndEdit(principal, target).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(saved -> replaySave(saved, digest, meta, target)
                            .flatMap(receipt -> ownDraft(target, draftId, principal.subjectId()).thenReturn(receipt)))
                    .switchIfEmpty(Mono.defer(() -> applyDraft(identity, digest, meta, principal, snapshot, target, draftId,
                            expectedDraftRevision, expectedArticleVersion))));
        }));
    }

    private Mono<CommandReceipt<SaveReceipt>> applyDraft(CommandIdentity identity, String digest, CommandMeta meta,
                                                         Principal principal, WorkspaceSnapshot snapshot, Target target, String draftId,
                                                         long expectedDraftRevision, long expectedArticleVersion) {
        return ownDraft(target, draftId, principal.subjectId()).flatMap(draft -> {
            var source = draft.draft();
            if (source.baseArticleVersion() != expectedArticleVersion) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
            return head(target).flatMap(head -> {
                if (head.version() != expectedArticleVersion) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                if (source.draftRevision() != expectedDraftRevision || !"EDITING".equals(source.state()))
                    return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
                nextDraftRevision(expectedDraftRevision);
                return revision(target, head.revision()).flatMap(previous -> {
                    var candidate = new RevisionChange(head.title(), previous.snapshot().metadata(), codec.validate(draft.document()),
                            "DRAFT_COMMIT", source.baseRevision());
                    return applyRevision(identity, digest, meta, principal, snapshot, target, head, previous, candidate, source)
                            .flatMap(receipt -> finishDraft(target, principal.subjectId(), draftId, expectedDraftRevision, "COMMITTED").thenReturn(receipt));
                });
            });
        });
    }

    private Mono<CommandReceipt<DraftReceipt>> writeDraft(Authentication authentication, CommandMeta meta, Target target, String type,
                                                          List<String> fields, BiFunction<Principal, WorkspaceSnapshot, Mono<DraftReceipt>> change) {
        var digestFields = new ArrayList<String>();
        digestFields.add(target.articleId());
        digestFields.addAll(fields);
        String digest = DefaultCommandExecutor.digest(digestFields);
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
            var identity = new CommandIdentity(principal.subjectId(), scope, type, meta.operationKey());
            return access.requireReadAndEdit(principal, target).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(stored -> replayDraft(stored, digest, meta, target, principal.subjectId()))
                    .switchIfEmpty(Mono.defer(() -> {
                        String operation = ids.nextId();
                        Instant accepted = PlatformTimes.businessNow(clock);
                        return change.apply(principal, snapshot).flatMap(receipt ->
                                save(identity, digest, meta, operation, accepted, DRAFT_RESULT_SCHEMA, receipt, receipt.draftRevision()));
                    })));
        }));
    }

    private Mono<CommandReceipt<DraftReceipt>> replayDraft(StoredCommandReceipt stored, String digest, CommandMeta meta, Target target, String subject) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!DRAFT_RESULT_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof DraftReceipt value) || !target.articleId().equals(value.articleId())
                || value.draftRevision() != receipt.resultVersion())
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        return ownDraft(target, value.draftId(), subject).then(replayed(stored, value));
    }

    Mono<Void> requireRead(Principal principal, Target target) {
        return access.requireRead(principal, target).onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND));
    }

    Mono<Personal> personal(Target target, String subject, boolean current) {
        return scoped(target, """
                        SELECT read_at, favorite_at FROM arte_article_personal
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND subject_id = :subject
                        """ + (current ? " FOR UPDATE" : "")).bind("subject", subject).map((row, metadata) ->
                        new Personal(target.articleId(), row.get("read_at", Instant.class), row.get("favorite_at", Instant.class)))
                .one().defaultIfEmpty(new Personal(target.articleId(), null, null));
    }

    @Override
    public Mono<CommandReceipt<Personal>> updatePersonal(Authentication authentication, CommandMeta meta, Target target, Boolean favorite) {
        String kind = favorite == null ? "article:reading" : "article:favorite";
        String digest = DefaultCommandExecutor.digest(List.of(target.articleId(), Objects.toString(favorite, "")));
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
            var identity = new CommandIdentity(principal.subjectId(), scope, kind, meta.operationKey());
            return access.requireRead(principal, target).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayPersonal(stored, digest, meta, target))
                    .switchIfEmpty(Mono.defer(() -> personal(target, principal.subjectId(), true).flatMap(previous -> {
                        var accepted = PlatformTimes.businessNow(clock);
                        var next = previous.change(favorite, accepted);
                        var write = next.equals(previous) ? Mono.<Void>empty() : savePersonal(target, principal.subjectId(), next);
                        String operation = ids.nextId();
                        return write.then(head(target)).flatMap(head ->
                                save(identity, digest, meta, operation, accepted, PERSONAL_RESULT, next, head.version()));
                    })));
        }));
    }

    private Mono<Void> savePersonal(Target target, String subject, Personal value) {
        var write = scoped(target, """
                        INSERT INTO arte_article_personal (tenant_id, workspace_id, article_id, subject_id, read_at, favorite_at)
                        VALUES (:tenant, :space, :article, :subject, :read, :favorite)
                        ON DUPLICATE KEY UPDATE read_at = :read, favorite_at = :favorite
                        """).bind("subject", subject);
        write = value.readAt() == null ? write.bindNull("read", Instant.class) : write.bind("read", value.readAt());
        return (value.favoriteAt() == null ? write.bindNull("favorite", Instant.class) : write.bind("favorite", value.favoriteAt())).then();
    }

    private static Mono<CommandReceipt<Personal>> replayPersonal(StoredCommandReceipt stored, String digest, CommandMeta meta, Target target) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!PERSONAL_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Personal value) || !target.articleId().equals(value.articleId())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, value);
    }

    @Override
    public Mono<CommandReceipt<Rebuild>> manageProjection(Authentication auth, CommandMeta meta, Scope scope, String action,
                                                         long expected, boolean indexAvailable) {
        if (!indexAvailable) return Mono.error(new ArticleFailure(INDEX_NOT_READY));
        boolean activeRequired = switch (action) {
            case "start", "resume" -> true;
            case "pause", "cancel" -> false;
            default -> throw new IllegalArgumentException("unknown rebuild action");
        };
        String type = "article:search:rebuild:" + action;
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected)));
        var actor = identities.requireCurrentActor(auth);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    type, meta.operationKey());
            return access.requireWorkspaceAction(principal, scope, WORKSPACE_RESOURCE_GOVERN)
                    .flatMap(snapshot -> receipts.findCurrent(identity)
                            .flatMap(stored -> replayRebuild(stored, digest, meta, scope, identity))
                            .switchIfEmpty(Mono.defer(() -> {
                                if (activeRequired && snapshot.workspace().state() != WorkspaceStateEnum.ACTIVE) {
                                    return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                                }
                                Instant now = PlatformTimes.businessNow(clock);
                                String operation = ids.nextId();
                                String generation = "start".equals(action) ? ids.nextId() : null;
                                return projections.manage(scope, action, generation, expected, now).flatMap(rebuild ->
                                        emitChange(scope, scope.workspaceId(), identity, meta, type, operation, rebuild.version(), now)
                                                .then(Mono.defer(() -> save(identity, digest, meta, operation, now, REBUILD_RESULT,
                                                        rebuild, rebuild.version()))));
                            })));
        }));
    }

    private static Mono<CommandReceipt<Rebuild>> replayRebuild(StoredCommandReceipt stored, String digest, CommandMeta meta,
                                                               Scope scope, CommandIdentity identity) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!stored.identity().equals(identity) || !REBUILD_RESULT.equals(stored.resultSchema())
                || receipt.status() != CommandStatusEnum.APPLIED || !(receipt.value() instanceof Rebuild value) || !scope.equals(value.scope())
                || receipt.resultVersion() != value.version()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return replayed(stored, value);
    }

    @Override
    public Mono<CommandReceipt<LifecycleBatch>> trashArticles(Authentication auth, CommandMeta meta, Scope scope, List<TrashItem> items) {
        var requested = List.copyOf(items);
        var idsInOrder = requested.stream().map(TrashItem::articleId).toList();
        if (requested.isEmpty() || requested.size() > 50 || new HashSet<>(idsInOrder).size() != requested.size()) {
            return Mono.error(new IllegalArgumentException("invalid trash selection"));
        }
        var digest = DefaultCommandExecutor.digest(requested.stream()
                .flatMap(item -> java.util.stream.Stream.of(item.articleId(), Long.toString(item.expectedVersion()))).toList());
        var actor = identities.requireCurrentActor(auth);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    TRASH_ARTICLES, meta.operationKey());
            return access.folderOptionsWorkspace(principal, scope, false).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(stored -> replayArticleTrash(stored, principal, snapshot, identity, meta, digest, idsInOrder))
                    .switchIfEmpty(Mono.defer(() -> {
                        var accepted = PlatformTimes.businessNow(clock);
                        String operation = ids.nextId();
                        return Flux.fromIterable(requested)
                                .concatMap(item -> access.folderOptionsWorkspace(principal, scope, false)
                                        .flatMap(currentWorkspace -> trashArticle(new Target(scope, item.articleId()), item.expectedVersion(),
                                                currentWorkspace, identity, meta, operation)), 1)
                                .collectList().flatMap(applied -> save(identity, digest, meta, operation, accepted,
                                        TRASH_BATCH_RESULT, new LifecycleBatch(applied), 0));
                    })));
        }));
    }

    private Mono<CommandReceipt<LifecycleBatch>> replayArticleTrash(StoredCommandReceipt stored, Principal principal, WorkspaceSnapshot snapshot,
                                                                    CommandIdentity identity, CommandMeta meta, String digest, List<String> ids) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!stored.identity().equals(identity) || !TRASH_BATCH_RESULT.equals(stored.resultSchema())
                || receipt.status() != CommandStatusEnum.APPLIED || receipt.resultVersion() != 0
                || !(receipt.value() instanceof LifecycleBatch saved)
                || !ids.equals(saved.articles().stream().map(item -> item.target().articleId()).toList())
                || saved.articles().stream().anyMatch(item -> !"TRASHED".equals(item.state()) || !snapshot.workspace().scope().equals(item.target().scope()))) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Flux.fromIterable(saved.articles())
                .concatMap(item -> requireRestorableArticle(principal, snapshot, item.target()), 1)
                .then(replayed(stored, saved));
    }

    private Mono<Lifecycle> trashArticle(Target target, long expected, WorkspaceSnapshot snapshot, CommandIdentity identity,
                                         CommandMeta meta, String operation) {
        var principal = snapshot.tenant().principal();
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        var request = new AccessRequest(target.scope(), ref, ARTICLE_DELETE, "article-organization");
        return access.require(principal, snapshot, request).then(Mono.defer(() -> {
            long version = Math.incrementExact(expected);
            ArticleContracts.version(version);
            var now = PlatformTimes.businessNow(clock);
            return changeArticleState(target, true, expected, principal.subjectId(), now)
                    .then(projections.lifecycle(target, version, now))
                    .then(projections.revokeArticleDelivery(target, now))
                    .then(Mono.defer(() -> resourceSourceChanged(target, ref, identity, meta, snapshot, operation, now)))
                    .then(Mono.defer(() -> emitContainer(target, identity, meta, "article:trashed", operation, version, now)))
                    .thenReturn(new Lifecycle(target, "TRASHED", version));
        }));
    }

    @Override
    public Mono<CommandReceipt<Lifecycle>> restoreArticle(Authentication auth, CommandMeta meta, Target target, long expected, String folder) {
        ArticleContracts.version(expected);
        if (folder != null) ArticleContracts.resourceId(folder);
        String digest = DefaultCommandExecutor.digest(Arrays.asList(target.articleId(), Long.toString(expected), folder));
        var scope = target.scope();
        var actor = identities.requireCurrentActor(auth);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    RESTORE_ARTICLE, meta.operationKey());
            return access.folderOptionsWorkspace(principal, scope, false).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(stored -> replayArticleRestore(stored, principal, snapshot, target, identity, meta, digest))
                    .switchIfEmpty(Mono.defer(() -> applyArticleRestore(target, expected, folder, snapshot, identity, meta, digest))));
        }));
    }

    private Mono<CommandReceipt<Lifecycle>> replayArticleRestore(StoredCommandReceipt stored, Principal principal, WorkspaceSnapshot snapshot,
                                                                 Target target, CommandIdentity identity, CommandMeta meta, String digest) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!stored.identity().equals(identity) || !TRASH_RESULT.equals(stored.resultSchema())
                || receipt.status() != CommandStatusEnum.APPLIED || !(receipt.value() instanceof Lifecycle saved) || !target.equals(saved.target())
                || !saved.state().equals("ACTIVE") || receipt.resultVersion() != saved.articleVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return access.requireRead(principal, target, snapshot).then(replayed(stored, saved));
    }

    private Mono<CommandReceipt<Lifecycle>> applyArticleRestore(Target target, long expected, String folder, WorkspaceSnapshot snapshot,
                                                                 CommandIdentity identity, CommandMeta meta, String digest) {
        var principal = snapshot.tenant().principal();
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        var destination = folder == null ? Mono.<Void>empty() : access.requireEditableFolder(principal, new Target(target.scope(), folder), snapshot);
        return requireRestorableArticle(principal, snapshot, target).then(destination).then(Mono.defer(() -> {
            long version = Math.incrementExact(expected);
            ArticleContracts.version(version);
            var now = PlatformTimes.businessNow(clock);
            var operation = ids.nextId();
            return changeArticleState(target, false, expected, principal.subjectId(), now)
                    .then(projections.lifecycle(target, version, now))
                    .then(restoreArticlePosition(target, folder, now, meta))
                    .then(Mono.defer(() -> resourceSourceChanged(target, ref, identity, meta, snapshot, operation, now)))
                    .then(Mono.defer(() -> emitContainer(target, identity, meta, "article:restored", operation, version, now)))
                    .then(Mono.defer(() -> save(identity, digest, meta, operation, now, TRASH_RESULT,
                            new Lifecycle(target, "ACTIVE", version), version)));
        }));
    }

    private Mono<Void> changeArticleState(Target target, boolean trash, long expected, String subject, Instant now) {
        var statement = scoped(target, """
                UPDATE arte_article_document SET state = :state, deleted_at = :deleted, version = :next,
                    updated_by = :subject, updated_at = :now
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = :previousState AND version = :expected
                """).bind("state", trash ? "TRASHED" : "ACTIVE").bind("previousState", trash ? "ACTIVE" : "TRASHED")
                .bind("now", now).bind("next", expected + 1).bind("subject", subject).bind("expected", expected);
        return changedOne(trash ? statement.bind("deleted", now) : statement.bindNull("deleted", Instant.class));
    }

    private Mono<Void> restoreArticlePosition(Target target, String folder, Instant now, CommandMeta meta) {
        return scoped(target, """
                        SELECT folder_id, sort_rank, version FROM arte_article_location
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article FOR UPDATE
                        """).map((row, metadata) -> new Position(target.articleId(), row.get("folder_id", String.class),
                        row.get("sort_rank", Long.class), row.get("version", Long.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(previous -> {
                    if (Objects.equals(folder, previous.folderId())) return Mono.empty();
                    var statement = scoped(target, """
                            UPDATE arte_article_location SET folder_id = :folder, sort_rank = 0, version = :next, updated_at = :now
                            WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND version = :expected
                            """).bind("next", Math.incrementExact(previous.version())).bind("expected", previous.version()).bind("now", now);
                    return changedOne(folder == null ? statement.bindNull("folder", String.class) : statement.bind("folder", folder))
                            .then(advanceFolderGeneration(target, meta))
                            .then(Mono.defer(() -> previous.folderId() == null ? Mono.empty() : sharing.advanceFolder(target.scope(), previous.folderId())))
                            .then(Mono.defer(() -> folder == null ? Mono.empty() : sharing.advanceFolder(target.scope(), folder)));
                });
    }

    @Override
    public Mono<CommandReceipt<ThreadView>> createThread(Authentication auth, CommandMeta meta, Target target, Anchor anchor, String body) {
        String text = ArticleCollaborationService.commentBody(body);
        var fields = new ArrayList<>(List.of(target.articleId(), text));
        fields.addAll(ArticleCollaborationService.anchorFields(anchor));
        return discussionCommand(auth, meta, target, "article:comment:create", THREAD_RESULT, ThreadView.class, fields, true,
                (snapshot, saved) -> discussionThread(target, saved.id()).then(),
                (snapshot, operation) -> validateDiscussionAnchor(target, anchor).flatMap(valid -> {
                    String subject = snapshot.tenant().principal().subjectId();
                    Instant now = PlatformTimes.businessNow(clock);
                    var thread = new ThreadView(ids.nextId(), target, valid, subject, "OPEN", false, 0, now);
                    var comment = new Comment(ids.nextId(), thread.id(), subject, text, "ACTIVE", 0, now, now);
                    return changedOne(scoped(target, """
                            INSERT INTO arte_article_comment_thread (id, tenant_id, workspace_id, article_id, anchor_json, creator, state, version, created_at)
                            VALUES (:thread, :tenant, :space, :article, :anchor, :subject, 'OPEN', 0, :now)
                            """).bind("thread", thread.id()).bind("anchor", json.write(valid)).bind("subject", subject).bind("now", now))
                            .then(insertDiscussionComment(target, comment))
                            .then(postDiscussionNotices(target, comment, null, operation))
                            .thenReturn(new DiscussionChange<>(thread, 0, "article:comment:created", 0));
                }));
    }

    @Override
    public Mono<CommandReceipt<Comment>> replyToThread(Authentication auth, CommandMeta meta, Target target, String threadId,
                                                        long expected, String body) {
        String text = ArticleCollaborationService.commentBody(body);
        ArticleContracts.version(expected);
        ArticleContracts.resourceId(threadId);
        return discussionCommand(auth, meta, target, "article:comment:reply", COMMENT_RESULT, Comment.class,
                List.of(target.articleId(), threadId, Long.toString(expected), text), true,
                (snapshot, saved) -> discussionThread(target, threadId).then(),
                (snapshot, operation) -> discussionThread(target, threadId).flatMap(old -> {
                    if (old.version() != expected || !"OPEN".equals(old.state())) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    String subject = snapshot.tenant().principal().subjectId();
                    Instant now = PlatformTimes.businessNow(clock);
                    var reply = new Comment(ids.nextId(), threadId, subject, text, "ACTIVE", 0, now, now);
                    return insertDiscussionComment(target, reply).then(postDiscussionNotices(target, reply, old.creator(), operation))
                            .then(Mono.defer(() -> bumpDiscussionThread(old, old.anchor(), old.state())))
                            .map(next -> new DiscussionChange<>(reply, 0, "article:comment:replied", next.version()));
                }));
    }

    private Mono<Void> insertDiscussionComment(Target target, Comment comment) {
        return changedOne(scoped(target, """
                INSERT INTO arte_article_comment (id, tenant_id, workspace_id, article_id, thread_id, author_id, body, state,
                    version, created_at, updated_at)
                VALUES (:comment, :tenant, :space, :article, :thread, :author, :body, 'ACTIVE', 0, :now, :now)
                """).bind("comment", comment.id()).bind("thread", comment.threadId()).bind("author", comment.author())
                .bind("body", comment.body()).bind("now", comment.createdAt()));
    }

    private Mono<Void> postDiscussionNotices(Target target, Comment comment, String replyTo, String operation) {
        if (!governanceEnabled) return Mono.empty();
        var reply = Mono.justOrEmpty(replyTo).filter(subject -> !subject.equals(comment.author()))
                .flatMap(subject -> sendDiscussionNotice(target, comment, subject, NoticeKind.COMMENT_REPLY, operation));
        return reply.thenMany(Flux.fromIterable(ArticleGovernanceService.mentions(comment.body()))
                .filter(subject -> !subject.equals(comment.author()))
                .concatMap(subject -> sendDiscussionNotice(target, comment, subject, NoticeKind.MENTION, operation))).then();
    }

    private Mono<Void> sendDiscussionNotice(Target target, Comment comment, String recipient, NoticeKind kind, String operation) {
        var scope = target.scope();
        return identities.displayName(recipient)
                .flatMap(ignored -> access.recipientMayRead(new Principal(recipient, PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE), target))
                .filter(Boolean::booleanValue).flatMap(ignored -> database.sql("""
                        SELECT profile_json FROM arte_article_writing_profile WHERE id = :id
                        """).bind("id", ArticleGovernanceStore.profileId(scope, recipient)).mapValue(String.class).one()
                        .map(saved -> ArticleGovernanceStore.readProfile(saved, Profile.class).muted()).defaultIfEmpty(false))
                .filter(muted -> !muted).flatMap(ignored -> {
                    String id = ContentDigests.key(scope.tenantId(), scope.workspaceId(), target.articleId(), recipient, kind.name(), operation);
                    return scoped(target, """
                            INSERT INTO arte_article_inbox (id, tenant_id, workspace_id, article_id, recipient, kind, reference_id, created_at)
                            VALUES (:id, :tenant, :space, :article, :recipient, :kind, :reference, :now)
                            """).bind("id", id).bind("recipient", recipient).bind("kind", kind.name())
                            .bind("reference", comment.threadId()).bind("now", PlatformTimes.businessNow(clock))
                            .then().onErrorResume(org.springframework.dao.DuplicateKeyException.class, duplicate -> Mono.empty());
                });
    }

    @Override
    public Mono<CommandReceipt<Comment>> editComment(Authentication auth, CommandMeta meta, Target target, String threadId,
                                                      String commentId, long expected, String body, boolean delete) {
        String text = delete ? "" : ArticleCollaborationService.commentBody(body);
        ArticleContracts.version(expected);
        ArticleContracts.resourceId(commentId);
        ArticleContracts.resourceId(threadId);
        String action = delete ? "article:comment:delete" : "article:comment:edit";
        return discussionCommand(auth, meta, target, action, COMMENT_RESULT, Comment.class,
                List.of(target.articleId(), threadId, commentId, Long.toString(expected), text), false,
                (snapshot, old) -> discussionThread(target, threadId).then(discussionPermission(target, snapshot, old.author(), delete)),
                (snapshot, operation) -> discussionThread(target, threadId).then(discussionComment(target, threadId, commentId))
                        .flatMap(old -> discussionPermission(target, snapshot, old.author(), delete).then(Mono.defer(() -> {
                            if (old.version() != expected || !"ACTIVE".equals(old.state())) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                            long version = expected + 1;
                            ArticleContracts.version(version);
                            var next = new Comment(old.id(), old.threadId(), old.author(), text, delete ? "DELETED" : "ACTIVE",
                                    version, old.createdAt(), PlatformTimes.businessNow(clock));
                            return changedOne(scoped(target, """
                                    UPDATE arte_article_comment SET body = :body, state = :state, version = :next, updated_at = :now
                                    WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                                      AND thread_id = :thread AND id = :comment AND state = 'ACTIVE' AND version = :expected
                                    """).bind("body", text).bind("state", next.state()).bind("next", version).bind("now", next.updatedAt())
                                    .bind("thread", threadId).bind("comment", commentId).bind("expected", expected))
                                    .thenReturn(new DiscussionChange<>(next, version, action, version));
                        }))));
    }

    @Override
    public Mono<CommandReceipt<ThreadView>> changeThread(Authentication auth, CommandMeta meta, Target target, String threadId,
                                                        long expected, String operation, Anchor anchor) {
        ArticleContracts.version(expected);
        ArticleContracts.resourceId(threadId);
        String state = switch (operation) {
            case "resolve" -> "RESOLVED";
            case "reopen" -> "OPEN";
            case "reanchor" -> null;
            case "deleteThread" -> "DELETED";
            default -> throw new IllegalArgumentException("unknown thread operation");
        };
        var fields = new ArrayList<>(List.of(target.articleId(), threadId, Long.toString(expected)));
        if (anchor != null) fields.addAll(ArticleCollaborationService.anchorFields(anchor));
        String action = "article:thread:" + ("deleteThread".equals(operation) ? "delete" : operation);
        return discussionCommand(auth, meta, target, action, THREAD_RESULT, ThreadView.class, fields, false,
                (snapshot, old) -> ("DELETED".equals(state) ? Mono.<Void>empty() : discussionThread(target, threadId).then())
                        .then(discussionPermission(target, snapshot, old.creator(), true)),
                (snapshot, operationId) -> discussionThread(target, threadId).flatMap(old ->
                        discussionPermission(target, snapshot, old.creator(), true).then(Mono.defer(() -> {
                            if (old.version() != expected) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                            var nextAnchor = state == null ? validateDiscussionAnchor(target, Objects.requireNonNull(anchor, "anchor"))
                                    : Mono.just(old.anchor());
                            return nextAnchor.flatMap(value -> bumpDiscussionThread(old, value, state == null ? old.state() : state))
                                    .map(next -> new DiscussionChange<>(next, next.version(), action, next.version()));
                        }))));
    }

    private <T> Mono<CommandReceipt<T>> discussionCommand(Authentication auth, CommandMeta meta, Target target, String action,
                                                          String schema, Class<T> type, List<String> fields, boolean requiresComment,
                                                          BiFunction<WorkspaceSnapshot, T, Mono<Void>> authorizeReplay,
                                                          BiFunction<WorkspaceSnapshot, String, Mono<DiscussionChange<T>>> write) {
        var actor = identities.requireCurrentActor(auth);
        String digest = DefaultCommandExecutor.digest(fields);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var range = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
            var identity = new CommandIdentity(principal.subjectId(), range, action, meta.operationKey());
            return access.readSnapshot(principal, target).flatMap(snapshot -> {
                var permission = requiresComment ? discussionPermission(target, snapshot, principal.subjectId(), false) : Mono.<Void>empty();
                return permission.then(receipts.findCurrent(identity)).flatMap(stored -> {
                    if (!stored.requestDigest().equals(digest)) {
                        return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                    }
                    if (!stored.identity().equals(identity) || !stored.resultSchema().equals(schema)
                            || stored.receipt().status() != CommandStatusEnum.APPLIED || !type.isInstance(stored.receipt().value())) {
                        return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
                    }
                    T value = type.cast(stored.receipt().value());
                    return authorizeReplay.apply(snapshot, value).then(replayed(stored, value));
                }).switchIfEmpty(Mono.defer(() -> {
                    Instant accepted = PlatformTimes.businessNow(clock);
                    String operation = ids.nextId();
                    return write.apply(snapshot, operation).flatMap(result -> {
                        Instant updated = PlatformTimes.businessNow(clock);
                        return projections.notice(target, "COMMENT", updated)
                                .then(emitContainer(target, identity, meta, result.eventType(), operation, result.eventVersion(), updated))
                                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, schema, result.value(), result.version())));
                    });
                }));
            });
        }));
    }

    /**
     * 批注写操作的回执结果和变更事件版本。回复回执使用评论版本，事件使用线程版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/20 11:39 ✾
     */
    private record DiscussionChange<T>(T value, long version, String eventType, long eventVersion) {
    }

    private Mono<Void> discussionPermission(Target target, WorkspaceSnapshot snapshot, String author, boolean permitModerator) {
        var principal = snapshot.tenant().principal();
        boolean own = author.equals(principal.subjectId());
        if (!own && !permitModerator) return Mono.error(new ArticleFailure(ACCESS_DENIED));
        var ref = new ResourceRef(target.scope().tenantId(), ARTICLE, target.articleId());
        return access.require(principal, snapshot, new AccessRequest(target.scope(), ref, own ? ARTICLE_COMMENT : ARTICLE_EDIT, "article-organization"));
    }

    private Mono<Anchor> validateDiscussionAnchor(Target target, Anchor anchor) {
        return head(target).flatMap(head -> {
            if (head.revision() != anchor.revisionNo()) return Mono.error(new ArticleFailure(STALE_ANCHOR));
            return revision(target, anchor.revisionNo()).publishOn(Schedulers.parallel())
                    .filter(revision -> ArticleAnchors.matches(anchor, revision.content().json()))
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(STALE_ANCHOR))).thenReturn(anchor);
        });
    }

    private Mono<ThreadView> bumpDiscussionThread(ThreadView old, Anchor anchor, String state) {
        long version = old.version() + 1;
        ArticleContracts.version(version);
        var next = new ThreadView(old.id(), old.target(), anchor, old.creator(), state, false, version, old.createdAt());
        return changedOne(scoped(old.target(), """
                UPDATE arte_article_comment_thread SET state = :state, anchor_json = :anchor, version = :next
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :thread AND version = :expected
                """).bind("state", state).bind("anchor", json.write(anchor)).bind("next", version).bind("thread", old.id())
                .bind("expected", old.version())).thenReturn(next);
    }

    private Mono<ThreadView> discussionThread(Target target, String threadId) {
        return scoped(target, """
                        SELECT id, anchor_json, creator, state, version, created_at FROM arte_article_comment_thread
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :thread
                          AND state <> 'DELETED' FOR UPDATE
                        """).bind("thread", threadId).map((row, metadata) -> R2dbcArticleWritingQueries.threadRow(target, row, json)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Comment> discussionComment(Target target, String thread, String comment) {
        return scoped(target, """
                        SELECT id, thread_id, author_id, body, state, version, created_at, updated_at FROM arte_article_comment
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND thread_id = :thread
                          AND id = :comment FOR UPDATE
                        """).bind("thread", thread).bind("comment", comment)
                .map((row, metadata) -> R2dbcArticleWritingQueries.comment(row)).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private static Mono<Void> changedOne(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT))).then();
    }

    Mono<Set<Action>> readableActions(Principal principal, Target target, List<Action> actions) {
        return access.readableActions(principal, target, actions).onErrorMap(PlatformException.class, ignored -> new ArticleFailure(NOT_FOUND));
    }

    Mono<Draft> ownDraft(Target target, String draftId, String subject) {
        return ownDraft(target, draftId, subject, true);
    }

    private Mono<Draft> ownDraft(Target target, String draftId, String subject, boolean lock) {
        ArticleContracts.resourceId(draftId);
        return scoped(target, """
                        SELECT draft_revision, base_article_version, base_revision, state, editor_instance, document_schema, canonical_json
                        FROM arte_article_draft
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                        """ + (lock ? " FOR UPDATE" : "")).bind("id", draftId).bind("subject", subject)
                .map((row, metadata) -> new Draft(new DraftReceipt(target.articleId(), draftId, row.get("draft_revision", Long.class),
                        row.get("base_article_version", Long.class), row.get("base_revision", Long.class), row.get("state", String.class)),
                        row.get("editor_instance", String.class), new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class))))
                .one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> saveDraft(Target target, String subject, String draft, String editor, long expected, Document content) {
        return changeDraft(scoped(target, """
                        UPDATE arte_article_draft SET canonical_json = :json, digest = :digest, document_schema = :schema,
                            draft_revision = draft_revision + 1, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                          AND editor_instance = :editor AND draft_revision = :expected AND state = 'EDITING'
                        """).bind("id", draft).bind("subject", subject).bind("editor", editor).bind("expected", expected)
                .bind("json", content.json()).bind("digest", content.digest()).bind("schema", content.schemaVersion())
                .bind("now", PlatformTimes.businessNow(clock)));
    }

    private Mono<Void> finishDraft(Target target, String subject, String draft, long expected, String state) {
        return changeDraft(scoped(target, """
                        UPDATE arte_article_draft SET state = :state, draft_revision = draft_revision + 1, updated_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND id = :id AND subject_id = :subject
                          AND draft_revision = :expected AND state = 'EDITING'
                        """).bind("id", draft).bind("subject", subject).bind("expected", expected).bind("state", state)
                .bind("now", PlatformTimes.businessNow(clock)));
    }

    private static Mono<Void> changeDraft(DatabaseClient.GenericExecuteSpec update) {
        return update.fetch().rowsUpdated().filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> new ArticleFailure(DRAFT_CONFLICT))).then();
    }

    private static long nextDraftRevision(long expected) {
        long next = Math.incrementExact(expected);
        ArticleContracts.version(next);
        return next;
    }

    @Override
    public Mono<Void> validateCanvasSource(Authentication authentication, Target target, ArticleCanvas.Branch branch, ArticleCanvas.Source source) {
        if (!canvasSourceEnabled(source)) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return readableActions(principal, target, List.of(ARTICLE_EDIT)).flatMap(actions -> actions.contains(ARTICLE_EDIT)
                    ? editableBranch(target, branch, principal.subjectId()).then() : Mono.error(new ArticleFailure(ACCESS_DENIED)));
        })).then(Mono.<Void>fromRunnable(() -> ArticleCanvasService.validateDraftSource(source)).subscribeOn(Schedulers.parallel()));
    }

    private boolean canvasSourceEnabled(ArticleCanvas.Source source) {
        return canvasEnabled && (!"whiteboard".equals(source.canvasType()) || handwritingEnabled);
    }

    @Override
    public Mono<Void> putCanvasPreview(Authentication authentication, ArticleCanvas.Location location, String canvasId, String versionId,
                                       int page, String size, byte[] supplied) {
        if (!canvasEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        var actor = identities.requireCurrentActor(authentication);
        var target = location.target();
        var normalized = supplied.length == 0 ? Mono.just(supplied)
                : Mono.fromCallable(() -> ArticleCanvasService.previewPng(supplied, size)).subscribeOn(Schedulers.parallel());
        return transactions.required(() -> actor.flatMap(current -> readableActions(current.actor().principal(), target, List.of(ARTICLE_EDIT)))
                        .filter(actions -> actions.contains(ARTICLE_EDIT))
                        .switchIfEmpty(Mono.error(() -> new ArticleFailure(ACCESS_DENIED))).then())
                .then(normalized)
                .flatMap(png -> transactions.required(() -> actor.flatMap(current -> {
                    var principal = current.actor().principal();
                    return access.requireReadAndEdit(principal, target)
                            .then(exactCanvasVersion(location, canvasId, versionId, principal.subjectId(), false))
                            .flatMap(version -> {
                                ArticleCanvasService.checkPreview(version.view(), page, size);
                                return canvasStore.savePreview(versionId, page, size, png, PlatformTimes.businessNow(clock));
                            });
                })));
    }

    Mono<ArticleCanvasStore.Version> exactCanvasVersion(ArticleCanvas.Location location, String canvasId, String versionId,
                                                       String subject, boolean includeSource) {
        var target = location.target();
        var branch = location.branch();
        return editableBranch(target, branch, subject)
                .filter(draft -> draft.isEmpty() || draft.get().draft().draftRevision() == branch.revisionNo())
                .flatMap(ignored -> canvasStore.linked(target, branch, location.nodeId(), versionId))
                .filter(Boolean::booleanValue).flatMap(ignored -> canvasStore.version(target, versionId, includeSource))
                .filter(version -> version.view().canvasId().equals(canvasId))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    Mono<R2dbcWhiteboardAssets.Download> linkedCanvasAsset(Target target, ArticleWhiteboardSource.Asset asset, String kind,
                                                          String reference, long version) {
        return attachmentsEnabled ? whiteboardAssets.linkedDownload(target, asset, kind, reference, version)
                : Mono.error(new ArticleFailure(NOT_FOUND));
    }

    Mono<Binary> downloadCanvasAsset(R2dbcWhiteboardAssets.Download download) {
        return whiteboardAssets.download(download);
    }

    @Override
    public Mono<CommandReceipt<ArticleCanvas.DraftReceipt>> saveCanvasDraft(Authentication authentication, CommandMeta meta,
                                                                           ArticleCanvas.SaveDraft original) {
        boolean whiteboard = "whiteboard".equals(original.data().canvasType());
        if (!canvasSourceEnabled(original.data())) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        var input = ArticleCanvasService.canonicalDraft(original);
        var pages = ArticleCanvasService.validateDraftSource(input.data());
        var assets = whiteboard ? ArticleWhiteboardSource.validate(input.data().source()) : List.<ArticleWhiteboardSource.Asset>of();
        String canonical = input.data().source().equals(original.data().source()) ? null : input.data().source();
        String digest = DefaultCommandExecutor.digest(ArticleCanvasService.draftDigestFields(input));
        var target = input.target();
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        if (assets.isEmpty()) return writeCanvasDraft(authentication, meta, input, pages, digest, scope, canonical, List.of());
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, ArticleCanvasService.SAVE_DRAFT, meta.operationKey());
            return access.requireReadAndEdit(principal, target).flatMap(workspace -> receipts.findCurrent(identity).singleOptional()
                    .flatMap(stored -> editableBranch(target, input.branch(), principal.subjectId()).then(Mono.defer(() -> {
                        if (stored.isPresent()) return replayCanvasDraft(stored.orElseThrow(), digest, meta)
                                .map(saved -> new CanvasDraftPreparation(saved, List.of()));
                        var needsProofs = input.canvasDraftId() == null ? Mono.just(true)
                                : canvasStore.draft(target, principal.subjectId(), input.branch(), input.canvasDraftId(), DRAFT_CONFLICT).map(draft -> {
                                    checkCanvasDraft(input, draft);
                                    return !draft.source().equals(input.data());
                                });
                        return needsProofs.flatMap(needed -> needed ? whiteboardAssets.prepare(principal, workspace, target, target, assets)
                                        : Mono.just(List.<R2dbcWhiteboardAssets.Snapshot>of()))
                                .map(snapshots -> new CanvasDraftPreparation(null, snapshots));
                    }))));
        })).flatMap(prepared -> prepared.saved() != null ? Mono.just(prepared.saved()) : verifyCanvasAssets(prepared.assets())
                .flatMap(proofs -> writeCanvasDraft(authentication, meta, input, pages, digest, scope, canonical, proofs)));
    }

    private Mono<CommandReceipt<ArticleCanvas.DraftReceipt>> writeCanvasDraft(Authentication authentication, CommandMeta meta,
            ArticleCanvas.SaveDraft input, List<String> pages, String digest, CommandScope scope, String canonical, List<R2dbcWhiteboardAssets.Proof> proofs) {
        var target = input.target();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return access.requireReadAndEdit(principal, target).flatMap(snapshot ->
                    writeCanvasDraftInTransaction(principal, snapshot, meta, input, pages, digest, scope, canonical, proofs));
        }));
    }

    Mono<CommandReceipt<ArticleCanvas.DraftReceipt>> createAiCanvasDraftInTransaction(Principal principal, WorkspaceSnapshot snapshot,
                                                                                      CommandMeta meta, ArticleCanvas.SaveDraft original) {
        if (!canvasSourceEnabled(original.data())) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        if (original.canvasDraftId() != null || original.canvasDraftVersion() != 0 || "whiteboard".equals(original.data().canvasType())) {
            return Mono.error(new IllegalArgumentException("Expected a new AI canvas draft"));
        }
        return transactions.requireWritable()
                .then(Mono.fromCallable(() -> ArticleCanvasService.canonicalDraft(original)).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(input -> {
                    var pages = ArticleCanvasService.validateDraftSource(input.data());
                    String canonical = input.data().source().equals(original.data().source()) ? null : input.data().source();
                    String digest = DefaultCommandExecutor.digest(ArticleCanvasService.draftDigestFields(input));
                    var scope = new CommandScope(input.scope().tenantId(), input.scope().workspaceId());
                    return writeCanvasDraftInTransaction(principal, snapshot, meta, input, pages, digest, scope, canonical, List.of());
                });
    }

    private Mono<CommandReceipt<ArticleCanvas.DraftReceipt>> writeCanvasDraftInTransaction(Principal principal, WorkspaceSnapshot snapshot,
            CommandMeta meta, ArticleCanvas.SaveDraft input, List<String> pages, String digest, CommandScope scope, String canonical,
            List<R2dbcWhiteboardAssets.Proof> proofs) {
        var target = input.target();
        var identity = new CommandIdentity(principal.subjectId(), scope, ArticleCanvasService.SAVE_DRAFT, meta.operationKey());
        return receipts.findCurrent(identity)
                .flatMap(stored -> replayCanvasDraft(stored, digest, meta)
                        .flatMap(value -> editableBranch(target, input.branch(), principal.subjectId()).thenReturn(value)))
                .switchIfEmpty(Mono.defer(() -> editableBranch(target, input.branch(), principal.subjectId()).flatMap(branch ->
                        applyCanvasDraft(target, input, principal, snapshot, pages, branch, identity, digest, meta, canonical, proofs))));
    }

    Mono<java.util.Optional<Draft>> editableBranch(Target target, ArticleCanvas.Branch branch, String subject) {
        if (branch.draftId() == null) return Mono.just(java.util.Optional.empty());
        return ownDraft(target, branch.draftId(), subject).filter(draft -> "EDITING".equals(draft.draft().state()))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).singleOptional();
    }

    private Mono<CommandReceipt<ArticleCanvas.DraftReceipt>> applyCanvasDraft(Target target, ArticleCanvas.SaveDraft input,
            Principal principal, WorkspaceSnapshot snapshot, List<String> pages, java.util.Optional<Draft> branch, CommandIdentity identity,
            String digest, CommandMeta meta, String canonical, List<R2dbcWhiteboardAssets.Proof> proofs) {
        String subject = principal.subjectId();
        String operation = ids.nextId();
        Instant now = PlatformTimes.businessNow(clock);
        long expected = input.canvasDraftVersion();
        var source = input.data();
        Mono<ArticleCanvas.DraftReceipt> change;
        if (input.canvasDraftId() == null) {
            if (expected != 0) return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
            Mono<DocumentInput> document;
            if (branch.isPresent()) {
                var draft = branch.orElseThrow();
                if (draft.draft().draftRevision() != input.branch().revisionNo()) return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
                document = Mono.just(draft.document());
            } else {
                document = revision(target, input.branch().revisionNo()).map(row -> new DocumentInput(row.content().schemaVersion(), row.content().json()));
            }
            change = document.flatMap(contents -> {
                String path = ArticleCanvasDocument.positionPathDigest(contents, input.targetNode());
                return written(scoped(target, """
                                INSERT INTO arte_article_canvas_draft
                                (id, tenant_id, workspace_id, article_id, subject_id, branch_id, editor_instance, target_node,
                                 target_path_digest, base_revision, draft_version, canvas_type, title, source_data, source_digest, pages, cover_page, updated_at)
                                VALUES (:id, :tenant, :space, :article, :subject, :branch, :editor, :position,
                                        :path, :base, 1, :type, :title, :source, :digest, :pages, :cover, :now)
                                """).bind("id", operation).bind("subject", subject).bind("branch", input.branch().key())
                        .bind("editor", input.editorInstance()).bind("position", json.write(input.targetNode())).bind("path", path)
                        .bind("base", input.branch().revisionNo()).bind("type", source.canvasType()).bind("title", source.title())
                        .bind("source", source.source()).bind("digest", source.sourceDigest()).bind("pages", json.write(pages))
                        .bind("cover", source.coverPage()).bind("now", now), meta)
                        .then(Mono.defer(() -> bindCanvasDraftAssets(principal, snapshot, target, source, operation, 1, proofs)))
                        .thenReturn(new ArticleCanvas.DraftReceipt(operation, 1, source.sourceDigest(), now, canonical));
            });
        } else {
            String id = input.canvasDraftId();
            change = canvasStore.draft(target, subject, input.branch(), input.canvasDraftId(), DRAFT_CONFLICT).flatMap(draft -> {
                checkCanvasDraft(input, draft);
                if (branch.isPresent() && !ArticleCanvasDocument.positionPathDigest(branch.orElseThrow().document(), input.targetNode()).equals(draft.path()))
                    return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
                if (draft.source().equals(source)) return Mono.just(new ArticleCanvas.DraftReceipt(id, expected, source.sourceDigest(), now, canonical));
                long next = nextDraftRevision(expected);
                return canvasStore.replaceDraft(target, subject, id, expected, source, pages, now)
                        .then(Mono.defer(() -> bindCanvasDraftAssets(principal, snapshot, target, source, id, next, proofs)))
                        .thenReturn(new ArticleCanvas.DraftReceipt(id, next, source.sourceDigest(), now, canonical));
            });
        }
        return change.flatMap(value -> save(identity, digest, meta, operation, now, ArticleCanvas.DRAFT_RESULT, value, value.canvasDraftVersion()));
    }

    private static void checkCanvasDraft(ArticleCanvas.SaveDraft input, R2dbcArticleCanvasWriteStore.CanvasDraft draft) {
        if (draft.version() != input.canvasDraftVersion() || draft.baseRevision() != input.branch().revisionNo()
                || !draft.editor().equals(input.editorInstance()) || !draft.position().equals(input.targetNode())
                || !draft.source().canvasType().equals(input.data().canvasType())) throw new ArticleFailure(DRAFT_CONFLICT);
    }

    private Mono<Void> bindCanvasDraftAssets(Principal principal, WorkspaceSnapshot snapshot, Target target, ArticleCanvas.Source source,
                                            String draft, long version, List<R2dbcWhiteboardAssets.Proof> proofs) {
        if (!"whiteboard".equals(source.canvasType())) return Mono.empty();
        if (!ArticleWhiteboardSource.validate(source.source()).equals(proofs.stream().map(R2dbcWhiteboardAssets.Proof::asset).toList()))
            return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
        return whiteboardAssets.bind(principal, snapshot, target, target, "CANVAS_DRAFT", draft, version, proofs);
    }

    /**
     * 已定位的回执或可在事务外校验的白板素材。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:18 ✾
     */
    private record CanvasDraftPreparation(CommandReceipt<ArticleCanvas.DraftReceipt> saved, List<R2dbcWhiteboardAssets.Snapshot> assets) {
    }

    private static Mono<CommandReceipt<ArticleCanvas.DraftReceipt>> replayCanvasDraft(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!ArticleCanvas.DRAFT_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ArticleCanvas.DraftReceipt value) || value.canvasDraftVersion() != receipt.resultVersion())
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        return replayed(stored, value);
    }

    @Override
    public Mono<CommandReceipt<ArticleCanvas.CommitReceipt>> commitCanvas(Authentication authentication, CommandMeta meta, ArticleCanvas.Commit input) {
        if (!canvasEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        String digest = DefaultCommandExecutor.digest(ArticleCanvasService.commitDigestFields(input));
        return performCanvasWrite(proofs -> commitCanvasAttempt(authentication, meta, input, digest, proofs));
    }

    private Mono<CanvasWritePreparation> commitCanvasAttempt(Authentication authentication, CommandMeta meta, ArticleCanvas.Commit input,
            String digest, Optional<List<R2dbcWhiteboardAssets.Proof>> proofs) {
        var target = input.target();
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, ArticleCanvasService.COMMIT, meta.operationKey());
            return access.requireReadAndEdit(principal, target).flatMap(snapshot -> receipts.findCurrent(identity).singleOptional()
                    .flatMap(stored -> editableBranch(target, input.branch(), principal.subjectId()).flatMap(branch -> {
                        if (stored.isPresent()) return replayCanvasCommit(stored.orElseThrow(), digest, meta, target, input.branch())
                                .map(result -> new CanvasWritePreparation(result, List.of()));
                        return canvasStore.draft(target, principal.subjectId(), input.branch(), input.canvasDraftId(), NOT_FOUND)
                                .flatMap(draft -> {
                                    if (draft.version() != input.canvasDraftVersion() || draft.baseRevision() != input.branch().revisionNo()
                                            || !draft.position().equals(input.targetNode())) return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
                                    return prepareCanvasWrite(principal, snapshot, target, target, input.targetNode(), draft.source(), proofs,
                                            available -> applyCanvasCommit(input, identity, digest, meta, principal, snapshot, branch.orElse(null), draft, available));
                                });
                    })));
        }));
    }

    private Mono<CommandReceipt<ArticleCanvas.CommitReceipt>> applyCanvasCommit(ArticleCanvas.Commit input, CommandIdentity identity,
            String digest, CommandMeta meta, Principal principal, WorkspaceSnapshot snapshot, Draft branch,
            R2dbcArticleCanvasWriteStore.CanvasDraft draft, List<R2dbcWhiteboardAssets.Proof> assets) {
        var target = input.target();
        String operation = ids.nextId();
        Instant now = PlatformTimes.businessNow(clock);
        var placement = new CanvasPlacement(target, input.branch(), input.targetNode(), draft.source(), draft.pages(), draft.path(), target, assets);
        return applyCanvasPlacement(placement, principal, snapshot, branch, input.expectedArticleVersion(), input.expectedDraftRevision(),
                operation, now, meta)
                .flatMap(value -> canvasStore.deleteDraft(target, input.canvasDraftId(), principal.subjectId(), draft.version(), attachmentsEnabled)
                        .then(Mono.defer(() -> save(identity, digest, meta, operation, now, ArticleCanvas.COMMIT_RESULT, value,
                                canvasResultVersion(value)))));
    }

    @Override
    public Mono<CommandReceipt<ArticleCanvas.CommitReceipt>> copyCanvas(Authentication authentication, CommandMeta meta, ArticleCanvas.Copy input) {
        var target = input.target();
        var source = input.source().target();
        if (!canvasEnabled || !target.scope().equals(source.scope())) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        String digest = DefaultCommandExecutor.digest(ArticleCanvasService.copyDigestFields(input));
        return performCanvasWrite(proofs -> copyCanvasAttempt(authentication, meta, input, digest, proofs));
    }

    private Mono<CanvasWritePreparation> copyCanvasAttempt(Authentication authentication, CommandMeta meta, ArticleCanvas.Copy input,
            String digest, Optional<List<R2dbcWhiteboardAssets.Proof>> proofs) {
        var target = input.target();
        var source = input.source().target();
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, ArticleCanvasService.COPY, meta.operationKey());
            return access.requireReadAndEdit(principal, target).flatMap(snapshot -> access.requireRead(principal, source, snapshot)
                    .then(receipts.findCurrent(identity).singleOptional()).flatMap(stored ->
                            editableBranch(target, input.branch(), principal.subjectId()).flatMap(targetBranch ->
                                    editableBranch(source, input.source().branch(), principal.subjectId()).flatMap(sourceBranch -> {
                                        if (stored.isPresent()) return replayCanvasCommit(stored.orElseThrow(), digest, meta, target, input.branch())
                                                .map(result -> new CanvasWritePreparation(result, List.of()));
                                        return lockCopySource(input.source(), sourceBranch.orElse(null))
                                                .flatMap(version -> applyCopy(input, identity, digest, meta, principal, snapshot, targetBranch.orElse(null), version, proofs));
                                    }))));
        }));
    }

    private Mono<com.arte.article.infrastructure.ArticleCanvasStore.Version> lockCopySource(ArticleCanvas.Location location, Draft branch) {
        var target = location.target();
        return branchDocument(target, location.branch(), branch).flatMap(document -> {
            var ref = ArticleCanvasDocument.referenceAt(document, location.nodeId());
            if (ref == null) return Mono.error(new ArticleFailure(NOT_FOUND));
            return canvasStore.linked(target, location.branch(), ref.nodeId(), ref.version()).filter(Boolean::booleanValue)
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                    .then(canvasStore.version(target, ref.version())).filter(value -> value.view().canvasId().equals(ref.canvasId()))
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
        });
    }

    private Mono<CanvasWritePreparation> applyCopy(ArticleCanvas.Copy input, CommandIdentity identity, String digest,
            CommandMeta meta, Principal principal, WorkspaceSnapshot snapshot, Draft branch,
            com.arte.article.infrastructure.ArticleCanvasStore.Version version, Optional<List<R2dbcWhiteboardAssets.Proof>> proofs) {
        var target = input.target();
        var view = version.view();
        var source = new ArticleCanvas.Source(view.canvasType(), view.title(), version.source(), view.sourceDigest(), view.coverPage());
        return prepareCanvasWrite(principal, snapshot, target, input.source().target(), input.targetNode(), source, proofs,
                available -> branchDocument(target, input.branch(), branch).flatMap(contents -> {
                    String path = ArticleCanvasDocument.positionPathDigest(contents, input.targetNode());
                    var placement = new CanvasPlacement(target, input.branch(), input.targetNode(), source, view.pages(), path, input.source().target(), available);
                    String operation = ids.nextId();
                    Instant accepted = PlatformTimes.businessNow(clock);
                    return applyCanvasPlacement(placement, principal, snapshot, branch, null, null, operation, accepted, meta)
                            .flatMap(value -> save(identity, digest, meta, operation, accepted, ArticleCanvas.COMMIT_RESULT, value, canvasResultVersion(value)));
                }));
    }

    private Mono<CommandReceipt<ArticleCanvas.CommitReceipt>> performCanvasWrite(
            Function<Optional<List<R2dbcWhiteboardAssets.Proof>>, Mono<CanvasWritePreparation>> attempt) {
        return attempt.apply(Optional.empty()).flatMap(prepared -> prepared.receipt() != null ? Mono.just(prepared.receipt())
                : verifyCanvasAssets(prepared.snapshots()).flatMap(proofs -> attempt.apply(Optional.of(proofs))
                        .map(result -> Objects.requireNonNull(result.receipt()))));
    }

    private Mono<CanvasWritePreparation> prepareCanvasWrite(Principal principal, WorkspaceSnapshot snapshot, Target target, Target inherited,
            ArticleCanvas.Position position, ArticleCanvas.Source source, Optional<List<R2dbcWhiteboardAssets.Proof>> proofs,
            Function<List<R2dbcWhiteboardAssets.Proof>, Mono<CommandReceipt<ArticleCanvas.CommitReceipt>>> write) {
        boolean whiteboard = "whiteboard".equals(source.canvasType());
        if (whiteboard && !handwritingEnabled) return Mono.error(new ArticleFailure(CAPABILITY_NOT_READY));
        var assets = whiteboard ? ArticleWhiteboardSource.validate(source.source()) : List.<ArticleWhiteboardSource.Asset>of();
        if (proofs.isPresent() || assets.isEmpty())
            return write.apply(proofs.orElseGet(List::of)).map(receipt -> new CanvasWritePreparation(receipt, List.of()));
        var unchanged = position.previousCanvasVersionId() == null ? Mono.just(false) : canvasStore.version(target, position.previousCanvasVersionId())
                .map(previous -> sameCanvasContent(previous.view(), source));
        return unchanged.flatMap(same -> same ? write.apply(List.of()).map(receipt -> new CanvasWritePreparation(receipt, List.of()))
                : whiteboardAssets.prepare(principal, snapshot, target, inherited, assets).map(prepared -> new CanvasWritePreparation(null, prepared)));
    }

    private Mono<List<R2dbcWhiteboardAssets.Proof>> verifyCanvasAssets(List<R2dbcWhiteboardAssets.Snapshot> prepared) {
        return transactions.isTransactionActive().flatMap(active -> {
            if (active && prepared.stream().anyMatch(R2dbcWhiteboardAssets.Snapshot::usesObjectStore))
                return Mono.error(new ArticleFailure(com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE));
            return whiteboardAssets.verify(prepared);
        });
    }

    private static boolean sameCanvasContent(ArticleCanvas.VersionView view, ArticleCanvas.Source source) {
        return view.canvasType().equals(source.canvasType()) && view.sourceDigest().equals(source.sourceDigest())
                && view.title().equals(source.title()) && view.coverPage() == source.coverPage();
    }

    private Mono<DocumentInput> branchDocument(Target target, ArticleCanvas.Branch branch, Draft draft) {
        if (draft == null) return revision(target, branch.revisionNo())
                .map(row -> new DocumentInput(row.content().schemaVersion(), row.content().json()));
        if (draft.draft().draftRevision() != branch.revisionNo()) return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
        return Mono.just(draft.document());
    }

    private Mono<ArticleCanvas.CommitReceipt> applyCanvasPlacement(CanvasPlacement placement, Principal principal, WorkspaceSnapshot snapshot,
            Draft branch, Long expectedArticle, Long expectedDraft, String operation, Instant now, CommandMeta meta) {
        var target = placement.target();
        return head(target).flatMap(head -> {
            long currentRevision = branch == null ? head.revision() : branch.draft().draftRevision();
            if (expectedArticle != null && expectedArticle > head.version()) return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
            if (branch != null && (placement.branch().revisionNo() > currentRevision || expectedDraft != null && expectedDraft > currentRevision))
                return Mono.error(new ArticleFailure(DRAFT_CONFLICT));
            var previous = branch == null ? revision(target, currentRevision).singleOptional() : Mono.<java.util.Optional<Revision>>just(java.util.Optional.empty());
            return previous.flatMap(formal -> {
                var contents = formal.map(value -> new DocumentInput(value.content().schemaVersion(), value.content().json()))
                        .orElseGet(() -> branch.document());
                if (!ArticleCanvasDocument.positionPathDigest(contents, placement.position()).equals(placement.path()))
                    return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
                return writeCanvasVersion(placement, contents, principal, snapshot, head, formal.orElse(null), branch,
                        currentRevision, operation, now, meta);
            });
        });
    }

    private Mono<ArticleCanvas.CommitReceipt> writeCanvasVersion(CanvasPlacement placement,
            DocumentInput contents, Principal principal, WorkspaceSnapshot snapshot, Head head, Revision formal, Draft branch,
            long currentRevision, String operation, Instant now, CommandMeta meta) {
        var target = placement.target();
        var position = placement.position();
        var source = placement.source();
        String parent = position.previousCanvasVersionId();
        String canvas = position.canvasId() == null ? ids.nextId() : position.canvasId();
        String node = "REPLACE".equals(position.kind()) ? position.nodeId() : ids.nextId();
        var previous = parent == null ? Mono.<ArticleCanvas.VersionView>empty()
                : canvasStore.version(target, parent).map(com.arte.article.infrastructure.ArticleCanvasStore.Version::view);
        return previous.singleOptional().flatMap(saved -> {
            if (saved.isPresent()) {
                var view = saved.orElseThrow();
                if (!view.canvasType().equals(source.canvasType()) || !view.canvasId().equals(canvas))
                    return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
                if (sameCanvasContent(view, source))
                    return Mono.just(new ArticleCanvas.CommitReceipt(target.articleId(), head.version(), head.revision(), placement.branch().draftId(),
                            branch == null ? null : currentRevision, node, view, true));
            }
            String version = ids.nextId();
            long next = nextDraftRevision(currentRevision);
            var view = new ArticleCanvas.VersionView(canvas, version, source.canvasType(), source.title(), source.sourceDigest(), placement.pages(), source.coverPage());
            var document = codec.validate(ArticleCanvasDocument.patch(contents, position, node, view));
            Mono<Long> number = parent == null ? canvasStore.insertCanvas(target, canvas, source.canvasType(), principal.subjectId(), now).thenReturn(1L)
                    : canvasStore.nextVersion(target, canvas);
            return number.flatMap(sequence -> canvasStore.insertVersion(version, canvas, sequence, parent, source, placement.pages(), now)
                            .then(Mono.defer(() -> bindCanvasVersionAssets(principal, snapshot, placement, version, sequence)))
                            .then(canvasStore.link(target, placement.branch(), next, node, version))
                            .then(Mono.defer(() -> queueCanvasPreview(target, principal.subjectId(), operation, version, sequence, now, meta))))
                    .then(Mono.defer(() -> {
                        if (branch == null) {
                            var change = new RevisionChange(head.title(), formal.snapshot().metadata(), document, "CANVAS_SAVE", null);
                            return persistRevision(principal, snapshot, target, head, formal, change, null, operation, meta)
                                    .map(result -> new ArticleCanvas.CommitReceipt(target.articleId(), result.articleVersion(), result.revisionNo(),
                                            null, null, node, view, false));
                        }
                        var articleDraft = branch.draft();
                        return saveDraft(target, principal.subjectId(), articleDraft.draftId(), branch.editorInstance(), currentRevision, document)
                                .then(bindings.bindDraft(principal, snapshot, target, document, articleDraft.draftId(), next, articleDraft.baseRevision(), currentRevision))
                                .thenReturn(new ArticleCanvas.CommitReceipt(target.articleId(), head.version(), head.revision(),
                                        articleDraft.draftId(), next, node, view, false));
                    }));
        });
    }

    private Mono<Void> bindCanvasVersionAssets(Principal principal, WorkspaceSnapshot snapshot, CanvasPlacement placement, String version, long sequence) {
        if (!"whiteboard".equals(placement.source().canvasType())) return Mono.empty();
        if (!ArticleWhiteboardSource.validate(placement.source().source()).equals(placement.assets().stream().map(R2dbcWhiteboardAssets.Proof::asset).toList()))
            return Mono.error(new ArticleFailure(CANVAS_CONFLICT));
        return whiteboardAssets.bind(principal, snapshot, placement.target(), placement.inherited(), "CANVAS_VERSION", version, sequence, placement.assets());
    }

    private Mono<Void> queueCanvasPreview(Target target, String actor, String operation, String version, long number, Instant now, CommandMeta meta) {
        String action = "article:canvas:preview:queued";
        return audit(target, actor, action, operation, version, now, meta).then(outbox.append(new PublicEvent(ids.nextId(),
                new CommandScope(target.scope().tenantId(), target.scope().workspaceId()), action, 1, number, now, Map.of("resourceId", version))));
    }

    private static Mono<CommandReceipt<ArticleCanvas.CommitReceipt>> replayCanvasCommit(StoredCommandReceipt stored, String digest, CommandMeta meta,
                                                                                       Target target, ArticleCanvas.Branch branch) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!ArticleCanvas.COMMIT_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ArticleCanvas.CommitReceipt value) || canvasResultVersion(value) != receipt.resultVersion()
                || !target.articleId().equals(value.articleId()) || !Objects.equals(branch.draftId(), value.draftId()))
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        return replayed(stored, value);
    }

    private static long canvasResultVersion(ArticleCanvas.CommitReceipt receipt) {
        return receipt.draftRevision() == null ? receipt.articleVersion() : receipt.draftRevision();
    }

    /**
     * 已校验来源的画布内容及其目标锚点。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:12 ✾
     */
    private record CanvasPlacement(Target target, ArticleCanvas.Branch branch, ArticleCanvas.Position position,
                                   ArticleCanvas.Source source, List<String> pages, String path, Target inherited, List<R2dbcWhiteboardAssets.Proof> assets) {
    }

    /**
     * 画布提交或复制的回执，或等待事务外验证的素材快照。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 21:23 ✾
     */
    private record CanvasWritePreparation(CommandReceipt<ArticleCanvas.CommitReceipt> receipt, List<R2dbcWhiteboardAssets.Snapshot> snapshots) {
    }

    private Mono<CommandReceipt<SaveReceipt>> revise(Authentication authentication, CommandMeta meta, Target target,
                                                     String type, long expected, List<String> fields,
                                                     BiFunction<Head, Revision, Mono<RevisionChange>> change) {
        var actor = identities.requireCurrentActor(authentication);
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        var digestFields = new ArrayList<String>();
        digestFields.add(target.articleId());
        digestFields.addAll(fields);
        String digest = DefaultCommandExecutor.digest(digestFields);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, type, meta.operationKey());
            return access.requireReadAndEdit(principal, target).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(saved -> replaySave(saved, digest, meta, target))
                    .switchIfEmpty(Mono.defer(() -> head(target).flatMap(head -> {
                        if (head.version() != expected) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                        return revision(target, head.revision()).flatMap(previous -> change.apply(head, previous).flatMap(candidate ->
                                applyRevision(identity, digest, meta, principal, snapshot, target, head, previous, candidate, null)));
                    }))));
        }));
    }

    private Mono<CommandReceipt<SaveReceipt>> applyRevision(CommandIdentity identity, String digest, CommandMeta meta, Principal principal,
                                                            WorkspaceSnapshot snapshot, Target target, Head head, Revision previous,
                                                            RevisionChange candidate, DraftReceipt sourceDraft) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return persistRevision(principal, snapshot, target, head, previous, candidate, sourceDraft, operation, meta)
                .flatMap(result -> save(identity, digest, meta, operation, accepted, SAVE_RESULT_SCHEMA, result, result.articleVersion()));
    }

    private Mono<SaveReceipt> persistRevision(Principal principal, WorkspaceSnapshot snapshot, Target target, Head head, Revision previous,
                                              RevisionChange candidate, DraftReceipt sourceDraft, String operation, CommandMeta meta) {
        String contentDigest = candidate.content().digest();
        if (!"RESTORE".equals(candidate.origin()) && previous.content().digest().equals(contentDigest) && head.title().equals(candidate.title())
                && previous.snapshot().metadata().equals(candidate.metadata())) {
            return Mono.just(new SaveReceipt(target.articleId(), head.version(), head.revision(), contentDigest, true));
        }
        long version = Math.incrementExact(head.version());
        long revision = Math.incrementExact(head.revision());
        ArticleContracts.version(version);
        ArticleContracts.version(revision);
        var now = PlatformTimes.notBefore(clock, head.updatedAt());
        var update = scoped(target, """
                UPDATE arte_article_document SET current_revision = :revision, title = :title, updated_by = :subject, updated_at = :now, version = version + 1
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'ACTIVE' AND version = :expected
                """).bind("revision", revision).bind("title", candidate.title()).bind("subject", principal.subjectId())
                .bind("now", now).bind("expected", head.version());
        long inherited = "RESTORE".equals(candidate.origin()) && candidate.sourceRevision() != null ? candidate.sourceRevision() : head.revision();
        return update.fetch().rowsUpdated().filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .then(insertRevision(target, candidate, revision, principal.subjectId(), now, meta))
                .then(projections.search(target, version, now))
                .then(bindings.bind(principal, snapshot, target, candidate.content(), candidate.metadata(), revision, inherited, sourceDraft))
                .then(emitRevision(target, principal.subjectId(), "article:save", operation, version, revision, now, meta))
                .thenReturn(new SaveReceipt(target.articleId(), version, revision, contentDigest, false));
    }

    private Mono<Void> emitRevision(Target target, String subject, String action, String operation, long version, long revision, Instant now, CommandMeta meta) {
        return projections.delivery(target, revision, now).then(Mono.defer(() ->
                        outbox.append(new ArticleRevisionCommitted(target.scope(), target.articleId(), version, revision).toPublicEvent(ids.nextId(), now))))
                .then(Mono.defer(() -> audit(target, subject, action, operation, now, meta)));
    }

    private Mono<Head> head(Target target) {
        return head(target, true);
    }

    private Mono<Head> head(Target target, boolean lock) {
        return scoped(target, """
                SELECT current_revision, title, version, updated_at FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article
                """ + (lock ? " FOR UPDATE" : "")).map((row, metadata) -> new Head(row.get("current_revision", Long.class), row.get("title", String.class),
                row.get("version", Long.class), row.get("updated_at", Instant.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Revision> revision(Target target, long revision) {
        return revision(target, revision, true);
    }

    private Mono<Revision> revision(Target target, long revision, boolean lock) {
        return scoped(target, """
                SELECT document_schema, canonical_json, content_digest, plain_text, metadata_snapshot
                FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision
                """ + (lock ? " FOR UPDATE" : "")).bind("revision", revision).map((row, metadata) -> {
            var document = new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class));
            return new Revision(ArticleJdbcStore.readRevisionMetadata(row.get("metadata_snapshot", String.class)), new Document(document.canonicalJson(),
                    row.get("content_digest", String.class), row.get("plain_text", String.class), document.schemaVersion()));
        }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> insertRevision(Target target, RevisionChange candidate, long revision, String author, Instant now, CommandMeta meta) {
        var content = candidate.content();
        var insert = scoped(target, """
                INSERT INTO arte_article_revision (tenant_id, workspace_id, article_id, revision_no, document_schema, digest_version,
                    converter_version, canonical_json, plain_text, content_digest, metadata_snapshot, origin_kind, origin_ref, created_by, created_at)
                VALUES (:tenant, :space, :article, :revision, :schema, :digestVersion, :converterVersion,
                    :json, :text, :digest, :metadata, :kind, :source, :subject, :now)
                """).bind("revision", revision).bind("schema", content.schemaVersion()).bind("digestVersion", ArticleDocumentCodec.DIGEST_VERSION)
                .bind("converterVersion", ArticleDocumentCodec.CONVERTER_VERSION).bind("json", content.json())
                .bind("digest", content.digest()).bind("metadata", ArticleJdbcStore.writeRevisionMetadata(candidate.title(), candidate.metadata()))
                .bind("kind", candidate.origin()).bind("subject", author).bind("now", now);
        insert = content.plainText() == null ? insert.bindNull("text", String.class) : insert.bind("text", content.plainText());
        if (candidate.sourceRevision() == null) {
            insert = insert.bindNull("source", String.class);
        } else {
            var origin = candidate.sourceArticleId() == null ? Map.of("revisionNo", candidate.sourceRevision())
                    : Map.of("articleId", candidate.sourceArticleId(), "revisionNo", candidate.sourceRevision());
            insert = insert.bind("source", json.write(origin));
        }
        return written(insert, meta);
    }

    private Mono<CommandReceipt<Checkpoint>> apply(CommandIdentity identity, String digest, CommandMeta meta, Target target, long revision, String name) {
        return scoped(target, """
                SELECT revision_no FROM arte_article_revision
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision FOR UPDATE
                """).bind("revision", revision).mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(current -> {
                    var accepted = PlatformTimes.businessNow(clock);
                    String operation = ids.nextId();
                    String checkpointId = ids.nextId();
                    String subject = identity.actorSubjectId();
                    var insert = scoped(target, """
                            INSERT INTO arte_article_revision_checkpoint
                                (id, tenant_id, workspace_id, article_id, revision_no, name, created_by, version, created_at, updated_at)
                            VALUES (:id, :tenant, :space, :article, :revision, :name, :subject, 0, :now, :now)
                            """).bind("id", checkpointId).bind("revision", revision).bind("name", name).bind("subject", subject).bind("now", accepted);
                    return written(insert, meta).then(audit(target, subject, CHECKPOINT, operation, accepted, meta))
                            .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, CHECKPOINT_RESULT_SCHEMA,
                                    new Checkpoint(target.articleId(), checkpointId, revision, name), 0)));
                });
    }

    private Mono<Void> audit(Target target, String subject, String action, String operation, Instant now, CommandMeta meta) {
        return audit(target, subject, action, operation, "", now, meta);
    }

    private Mono<Void> audit(Target target, String subject, String action, String operation, String reason, Instant now, CommandMeta meta) {
        return audit(target.scope(), subject, action, operation, reason, now, meta);
    }

    private Mono<Void> audit(Scope scope, String subject, String action, String operation, String reason, Instant now, CommandMeta meta) {
        return written(database.sql("""
                INSERT INTO arte_platform_audit
                    (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                VALUES (:id, :actor, :tenant, :space, :action, :operation, :reason, :sec, :nano)
                """).bind("id", ids.nextId()).bind("actor", subject).bind("tenant", scope.tenantId())
                .bind("space", scope.workspaceId()).bind("action", action).bind("operation", operation).bind("reason", reason)
                .bind("sec", now.getEpochSecond()).bind("nano", now.getNano()), meta);
    }

    private <T> Mono<CommandReceipt<T>> save(CommandIdentity identity, String digest, CommandMeta meta, String operation,
                                             Instant accepted, String schema, T value, long version) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                value, version, accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, receipt, 0)).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                .thenReturn(receipt);
    }

    private static Mono<CommandReceipt<SaveReceipt>> replaySave(StoredCommandReceipt stored, String digest, CommandMeta meta, Target target) {
        var value = savedSave(stored, digest, meta);
        return target.articleId().equals(value.articleId()) ? replayed(stored, value)
                : Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
    }

    private static SaveReceipt savedSave(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!stored.requestDigest().equals(digest)) throw new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId());
        var receipt = stored.receipt();
        if (!SAVE_RESULT_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof SaveReceipt value) || value.articleVersion() != receipt.resultVersion()) {
            throw new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId());
        }
        return value;
    }

    private static <T> Mono<CommandReceipt<T>> replayed(StoredCommandReceipt stored, T value) {
        var receipt = stored.receipt();
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private static Mono<CommandReceipt<Checkpoint>> replay(StoredCommandReceipt stored, String digest, CommandMeta meta, Target target) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!CHECKPOINT_RESULT_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.resultVersion() != 0
                || !(receipt.value() instanceof Checkpoint value) || !target.articleId().equals(value.articleId())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    private static Mono<Void> written(DatabaseClient.GenericExecuteSpec spec, CommandMeta meta) {
        return spec.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()))).then();
    }

    /**
     * 正式文章当前头部和比较用的乐观锁版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    private record Head(long revision, String title, long version, Instant updatedAt) {
    }

    /**
     * 已持久化的正式修订正文和同期元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    private record Revision(MetadataSnapshot snapshot, Document content) {
    }

    /**
     * 新修订内容及继承附件和画布时使用的源修订。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    private record RevisionChange(String title, Metadata metadata, Document content, String origin, Long sourceRevision, String sourceArticleId) {
        private RevisionChange(String title, Metadata metadata, Document content, String origin, Long sourceRevision) {
            this(title, metadata, content, origin, sourceRevision, null);
        }
    }
}
