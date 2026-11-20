package com.arte.article.transport;

import com.arte.article.application.ArticleWritingService;
import com.arte.article.contract.ArticleOrganization.FeedView;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.*;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Detail;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.RevisionSummary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 提供文章编辑、修订历史和私有草稿接口。
 */
@RestController
@RequestMapping(ArticleContracts.HTTP_PREFIX)
@PreAuthorize("isAuthenticated()")
public class ArticleWritingController {

    private final ArticleWritingService service;
    private final ArticleActorResolver actors;
    private final ArticleRevisionCommands revisions;
    private final ArticleWritingQueries queries;
    private final JsonMapper json = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(256).maxNumberLength(128).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    public ArticleWritingController(ArticleWritingService service, ArticleActorResolver actors, ArticleRevisionCommands revisions) {
        this(service, actors, revisions, null);
    }

    public ArticleWritingController(ArticleWritingService service, ArticleActorResolver actors, ArticleRevisionCommands revisions, ArticleWritingQueries queries) {
        this.service = service;
        this.actors = actors;
        this.revisions = revisions;
        this.queries = queries;
    }

    /**
     * 返回当前文章写作用户标识。
     */
    @GetMapping("/session")
    public Mono<ResultContext<?>> session(Authentication authentication) {
        if (queries != null) return queries.session(authentication).map(view -> ResultContext.success(new Session(view.subjectId(), view.loginName())));
        String subjectId = actors.currentActor().principal().subjectId();
        return Mono.just(ResultContext.success(new Session(subjectId, actors.authorName(subjectId).orElse(null))));
    }

    /** 按空间和游标分页列出可读文章。 */
    @PostMapping("/articles/list")
    public Mono<ResultContext<?>> list(Authentication authentication, @RequestBody FeedInput body) {
        var query = new HomeQuery(
                body.workspaceFilters() == null ? List.of() : body.workspaceFilters(),
                body.cursor(), body.limit() == null ? 20 : body.limit());
        return queries == null ? Mono.just(ResultContext.success(service.list(actors.currentActor(), query)))
                : queries.feed(authentication, query, FeedView.ALL, null, null)
                        .map(ResultContext::success);
    }

    /** 读取指定文章的正文和元数据。 */
    @PostMapping("/articles/get")
    public Mono<ResultContext<?>> get(Authentication authentication, @RequestBody Target target) {
        return queries == null ? Mono.just(ResultContext.success(withLoginNames(service.get(actors.currentActor(), target))))
                : queries.get(authentication, target).map(ResultContext::success);
    }

    /** 通过文章标识定位当前可读的文章。 */
    @PostMapping("/articles/locate")
    public Mono<ResultContext<?>> locate(Authentication authentication, @RequestBody LocateInput body) {
        return queries == null ? Mono.just(ResultContext.success(withLoginNames(service.locate(actors.currentActor(), body.articleId()))))
                : queries.locate(authentication, body.articleId()).map(ResultContext::success);
    }

    private Detail withLoginNames(Detail detail) {
        String author = detail.article().author();
        String updatedBy = detail.article().updatedBy();
        String authorName = actors.authorName(author).orElse(null);
        String updatedByName = author.equals(updatedBy) ? authorName : actors.authorName(updatedBy).orElse(null);
        return detail.withLoginNames(authorName, updatedByName);
    }

    /** 新建文章并保存初始正文。 */
    @PostMapping("/articles/create")
    public Mono<ResultContext<?>> create(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody String raw) {
        CreateInput body = read(raw, CreateInput.class);
        Create command = new Create(meta(key), body.scope(), body.folderId(), body.title(), document(body.document()),
                body.sharingConfirmation());
        return revisions.create(authentication, command).map(ResultContext::success);
    }

    /** 分页列出可用于新建文章的目录。 */
    @PostMapping("/folders/creationOptions")
    public Mono<ResultContext<?>> creationFolders(Authentication authentication, @RequestBody FolderOptionsInput body) {
        return queries == null ? Mono.just(ResultContext.success(service.creationFolders(actors.currentActor(), body.scope(), body.cursor())))
                : queries.folderOptions(authentication, body.scope(), body.cursor(), true).map(ResultContext::success);
    }

    /** 按当前基准版本保存正式正文。 */
    @PostMapping("/articles/save")
    public Mono<ResultContext<?>> save(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody String raw) {
        SaveInput body = read(raw, SaveInput.class);
        Save command = new Save(meta(key), body.scope(), body.articleId(), required(body.expectedVersion()),
                body.reason(), body.title(), document(body.document()));
        return revisions.save(authentication, command).map(ResultContext::success);
    }

    /** 更新文章标题和元数据。 */
    @PostMapping("/articles/updateMetadata")
    public Mono<ResultContext<?>> metadata(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody MetadataInput body) {
        CommandMeta command = meta(key);
        return revisions.updateMetadata(authentication, command, body.target(), required(body.expectedVersion()),
                body.title(), body.metadata()).map(ResultContext::success);
    }

    /** 分页查询文章修订历史。 */
    @PostMapping("/revisions/list")
    public Mono<ResultContext<?>> history(Authentication authentication, @RequestBody HistoryInput body) {
        if (queries != null) return queries.history(authentication, body.target(), body.before()).map(history ->
                ResultContext.success(history.stream().map(item -> historyItem(item.revision(), item.authorName())).toList()));
        List<RevisionSummary> history = service.history(actors.currentActor(), body.target(), body.before());
        Map<String, Optional<String>> names = new HashMap<>();
        return Mono.just(ResultContext.success(history.stream().map(revision -> historyItem(revision,
                names.computeIfAbsent(revision.createdBy(), actors::authorName).orElse(null))).toList()));
    }

    private static HistoryItem historyItem(RevisionSummary revision, String authorName) {
        return new HistoryItem(revision.revisionNo(), revision.title(), revision.origin(), revision.createdBy(), authorName,
                revision.createdAt(), revision.checkpointNames());
    }

    private record HistoryItem(long revisionNo, String title, String origin, String createdBy,
                               String createdByLoginName,
                               Instant createdAt, List<String> checkpointNames) {
    }

    /** 读取一份固定的历史修订。 */
    @PostMapping("/revisions/get")
    public Mono<ResultContext<?>> revision(Authentication authentication, @RequestBody RevisionInput body) {
        long number = required(body.revisionNo());
        return queries == null ? Mono.just(ResultContext.success(service.revision(actors.currentActor(), body.target(), number)))
                : queries.revision(authentication, body.target(), number).map(ResultContext::success);
    }

    /** 将历史内容恢复为新的正式修订。 */
    @PostMapping("/revisions/restore")
    public Mono<ResultContext<?>> restore(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody RestoreInput body) {
        CommandMeta command = meta(key);
        return revisions.restore(authentication, command, body.target(), required(body.expectedVersion()),
                required(body.revisionNo())).map(ResultContext::success);
    }

    /** 为固定修订创建命名检查点。 */
    @PostMapping("/revisions/checkpoint")
    public Mono<ResultContext<?>> checkpoint(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                             @RequestBody CheckpointInput body) {
        return revisions.checkpoint(authentication, meta(key), body.target(), required(body.revisionNo()), body.name()).map(ResultContext::success);
    }

    /** 基于当前正式修订创建私有草稿。 */
    @PostMapping("/drafts/create")
    public Mono<ResultContext<?>> createDraft(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                               @RequestBody String raw) {
        CreateDraftInput body = read(raw, CreateDraftInput.class);
        CommandMeta command = meta(key);
        DocumentInput document = document(body.document());
        return revisions.createDraft(authentication, command, body.target(), body.editorInstance(),
                required(body.baseArticleVersion()), required(body.baseRevision()), document).map(ResultContext::success);
    }

    /** 读取本人指定的私有草稿。 */
    @PostMapping("/drafts/get")
    public Mono<ResultContext<?>> draft(Authentication authentication, @RequestBody DraftInput body) {
        return queries == null ? Mono.just(ResultContext.success(service.draft(actors.currentActor(), body.target(), body.draftId())))
                : queries.draft(authentication, body.target(), body.draftId()).map(ResultContext::success);
    }

    /** 列出本人在当前文章中的私有草稿。 */
    @PostMapping("/drafts/list")
    public Mono<ResultContext<?>> drafts(Authentication authentication, @RequestBody Target target) {
        return queries == null ? Mono.just(ResultContext.success(service.drafts(actors.currentActor(), target)))
                : queries.drafts(authentication, target).map(ResultContext::success);
    }

    /** 按草稿版本同步私有正文。 */
    @PostMapping("/drafts/save")
    public Mono<ResultContext<?>> saveDraft(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                             @RequestBody String raw) {
        SaveDraftInput body = read(raw, SaveDraftInput.class);
        SyncDraft command = new SyncDraft(meta(key), body.target().scope(), body.target().articleId(), body.draftId(),
                body.editorInstance(), required(body.expectedDraftRevision()), required(body.baseArticleVersion()),
                required(body.baseRevision()), document(body.document()));
        return revisions.syncDraft(authentication, command).map(ResultContext::success);
    }

    /** 放弃指定的私有草稿。 */
    @PostMapping("/drafts/discard")
    public Mono<ResultContext<?>> discard(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                            @RequestBody FinishDraftInput body) {
        CommandMeta command = meta(key);
        return revisions.discardDraft(authentication, command, body.target(), body.draftId(),
                required(body.expectedDraftRevision())).map(ResultContext::success);
    }

    /** 将私有草稿提交为正式正文。 */
    @PostMapping("/drafts/commit")
    public Mono<ResultContext<?>> commit(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                         @RequestBody FinishDraftInput body) {
        CommandMeta command = meta(key);
        return revisions.commitDraft(authentication, command, body.target(), body.draftId(),
                required(body.expectedDraftRevision()), required(body.expectedArticleVersion())).map(ResultContext::success);
    }

    /** 按原操作键核对写作回执。 */
    @PostMapping("/operations/receipt")
    public Mono<ResultContext<?>> receipt(Authentication authentication, @RequestBody ReceiptInput body) {
        return queries == null ? Mono.just(ResultContext.success(service.receipt(actors.currentActor(), body.scope(), body.type(), body.operationKey())))
                : queries.receipt(authentication, body.scope(), body.type(), body.operationKey()).map(ResultContext::success);
    }

    private <T> T read(String raw, Class<T> type) {
        if (raw.length() > 2 * 1024 * 1024 + 64 * 1024) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        return json.readValue(raw, type);
    }

    private static DocumentInput document(DocumentBody body) {
        if (body == null || body.json() == null) {
            throw new IllegalArgumentException("missing article document");
        }
        return new DocumentInput(body.schemaVersion(), body.json().toString());
    }

    private static long required(Long value) {
        if (value == null) {
            throw new IllegalArgumentException("missing version");
        }
        return value;
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    /**
     * 当前登录用户的文章写作身份。
     *
     * @param subjectId 稳定主体标识
     */
    public record Session(String subjectId, String loginName) {
    }

    /**
     * 提交给写作接口的正文和结构版本。
     *
     * @param schemaVersion 正文或协议采用的结构版本
     * @param json 客户端提交的正文 JSON 树
     */
    public record DocumentBody(String schemaVersion, JsonNode json) {
    }

    /**
     * 筛选和分页读取文章的请求。
     *
     * @param workspaceFilters 选定的工作空间范围
     * @param cursor 继续读取下一页使用的游标
     * @param limit 本次最多返回的条数
     */
    public record FeedInput(List<Scope> workspaceFilters, String cursor, Integer limit) {
    }

    /**
     * 凭文章标识查找可读文章的请求。
     *
     * @param articleId 文章标识
     */
    public record LocateInput(String articleId) {
    }

    /**
     * 创建文章并保存初始正文的请求。
     *
     * @param scope 所属租户和工作空间
     * @param folderId 目录标识
     * @param title 文章标题或目标副本标题
     * @param document 正文结构及其内容
     * @param sharingConfirmation 对目标位置共享影响的确认凭据
     */
    public record CreateInput(Scope scope, String folderId, String title, DocumentBody document,
                              String sharingConfirmation) {
    }

    /**
     * 基于已有版本保存正式正文的请求。
     *
     * @param scope 所属租户和工作空间
     * @param articleId 文章标识
     * @param expectedVersion 调用方预期的资源版本
     * @param reason 保存、状态变更或未处理的原因
     * @param title 文章标题或目标副本标题
     * @param document 正文结构及其内容
     */
    public record SaveInput(Scope scope, String articleId, Long expectedVersion, SaveReason reason, String title,
                            DocumentBody document) {
    }

    /**
     * 更新文章标题和元数据的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedVersion 调用方预期的资源版本
     * @param title 文章标题或目标副本标题
     * @param metadata 文章标题之外的元数据
     */
    public record MetadataInput(Target target, Long expectedVersion, String title, Metadata metadata) {
    }

    /**
     * 分页查询文章修订历史的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param before 向前分页的起始位置
     */
    public record HistoryInput(Target target, Long before) {
    }

    /**
     * 读取固定文章修订的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param revisionNo 文章正文修订号
     */
    public record RevisionInput(Target target, Long revisionNo) {
    }

    /**
     * 查询可用创建目录的请求。
     *
     * @param scope 所属租户和工作空间
     * @param cursor 继续读取下一页使用的游标
     */
    public record FolderOptionsInput(Scope scope, String cursor) {
    }

    /**
     * 将历史正文恢复成新正式修订的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedVersion 调用方预期的资源版本
     * @param revisionNo 文章正文修订号
     */
    public record RestoreInput(Target target, Long expectedVersion, Long revisionNo) {
    }

    /**
     * 为固定修订创建命名检查点的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param revisionNo 文章正文修订号
     * @param name 用于显示的名称
     */
    public record CheckpointInput(Target target, Long revisionNo, String name) {
    }

    /**
     * 基于正式修订建立私有草稿的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param editorInstance 编辑器实例标识
     * @param baseArticleVersion 草稿所依据的正式文章版本
     * @param baseRevision 草稿或编辑所依据的正式修订号
     * @param document 正文结构及其内容
     */
    public record CreateDraftInput(Target target, String editorInstance, Long baseArticleVersion, Long baseRevision,
                                   DocumentBody document) {
    }

    /**
     * 读取指定私有草稿的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param draftId 私有草稿标识
     */
    public record DraftInput(Target target, String draftId) {
    }

    /**
     * 同步私有草稿正文的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param draftId 私有草稿标识
     * @param editorInstance 编辑器实例标识
     * @param expectedDraftRevision 调用方预期的草稿修订号
     * @param baseArticleVersion 草稿所依据的正式文章版本
     * @param baseRevision 草稿或编辑所依据的正式修订号
     * @param document 正文结构及其内容
     */
    public record SaveDraftInput(Target target, String draftId, String editorInstance, Long expectedDraftRevision,
                                 Long baseArticleVersion, Long baseRevision, DocumentBody document) {
    }

    /**
     * 提交或放弃私有草稿的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param draftId 私有草稿标识
     * @param expectedDraftRevision 调用方预期的草稿修订号
     * @param expectedArticleVersion 调用方预期的正式文章版本
     */
    public record FinishDraftInput(Target target, String draftId, Long expectedDraftRevision,
                                   Long expectedArticleVersion) {
    }

    /**
     * 按原操作键查询写作回执的请求。
     *
     * @param scope 所属租户和工作空间
     * @param type 事件、资源或记录的类型
     * @param operationKey 用于重试和查回执的原操作键
     */
    public record ReceiptInput(Scope scope, String type, String operationKey) {
    }
}
