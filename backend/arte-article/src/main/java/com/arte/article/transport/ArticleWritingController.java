package com.arte.article.transport;

import com.arte.article.application.ArticleWritingService;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.*;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

@RestController
@RequestMapping(ArticleContracts.HTTP_PREFIX)
@PreAuthorize("isAuthenticated()")
public class ArticleWritingController {

    private final ArticleWritingService service;
    private final ArticleActorResolver actors;
    private final PublicTransactionRunner tx;
    private final JsonMapper json = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(256).maxNumberLength(128).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    public ArticleWritingController(ArticleWritingService service, ArticleActorResolver actors, PublicTransactionRunner tx) {
        this.service = service;
        this.actors = actors;
        this.tx = tx;
    }

    @GetMapping("/session")
    public ResultContext<?> session() {
        return ResultContext.success(new Session(actors.currentActor().principal().subjectId()));
    }

    @PostMapping("/articles/list")
    public ResultContext<?> list(@RequestBody FeedInput body) {
        return ResultContext.success(service.list(actors.currentActor(), new HomeQuery(
                body.workspaceFilters() == null ? List.of() : body.workspaceFilters(),
                body.cursor(), body.limit() == null ? 20 : body.limit())));
    }

    @PostMapping("/articles/get")
    public ResultContext<?> get(@RequestBody Target target) {
        return ResultContext.success(service.get(actors.currentActor(), target));
    }

    @PostMapping("/articles/locate")
    public ResultContext<?> locate(@RequestBody LocateInput body) {
        return ResultContext.success(service.locate(actors.currentActor(), body.articleId()));
    }

    @PostMapping("/articles/create")
    public ResultContext<?> create(@RequestHeader("Idempotency-Key") String key, @RequestBody String raw) {
        var body = read(raw, CreateInput.class);
        var command = new Create(meta(key), body.scope(), body.folderId(), body.title(), document(body.document()),
                body.sharingConfirmation());
        return mutate(actor -> service.create(actor, command));
    }

    @PostMapping("/folders/creationOptions")
    public ResultContext<?> creationFolders(@RequestBody FolderOptionsInput body) {
        return ResultContext.success(service.creationFolders(actors.currentActor(), body.scope(), body.cursor()));
    }

    @PostMapping("/articles/save")
    public ResultContext<?> save(@RequestHeader("Idempotency-Key") String key, @RequestBody String raw) {
        var body = read(raw, SaveInput.class);
        var command = new Save(meta(key), body.scope(), body.articleId(), required(body.expectedVersion()),
                body.reason(), body.title(), document(body.document()));
        return mutate(actor -> service.save(actor, command));
    }

    @PostMapping("/articles/updateMetadata")
    public ResultContext<?> metadata(@RequestHeader("Idempotency-Key") String key, @RequestBody MetadataInput body) {
        var command = meta(key);
        return mutate(actor -> service.updateMetadata(actor, command, body.target(), required(body.expectedVersion()),
                body.title(), body.metadata()));
    }

    @PostMapping("/revisions/list")
    public ResultContext<?> history(@RequestBody HistoryInput body) {
        return ResultContext.success(service.history(actors.currentActor(), body.target(), body.before()));
    }

    @PostMapping("/revisions/get")
    public ResultContext<?> revision(@RequestBody RevisionInput body) {
        return ResultContext.success(service.revision(actors.currentActor(), body.target(), required(body.revisionNo())));
    }

    @PostMapping("/revisions/restore")
    public ResultContext<?> restore(@RequestHeader("Idempotency-Key") String key, @RequestBody RestoreInput body) {
        var command = meta(key);
        return mutate(actor -> service.restore(actor, command, body.target(), required(body.expectedVersion()),
                required(body.revisionNo())));
    }

    @PostMapping("/revisions/checkpoint")
    public ResultContext<?> checkpoint(@RequestHeader("Idempotency-Key") String key, @RequestBody CheckpointInput body) {
        var command = meta(key);
        return mutate(actor -> service.checkpoint(actor, command, body.target(), required(body.revisionNo()), body.name()));
    }

    @PostMapping("/drafts/create")
    public ResultContext<?> createDraft(@RequestHeader("Idempotency-Key") String key, @RequestBody String raw) {
        var body = read(raw, CreateDraftInput.class);
        var command = meta(key);
        var document = document(body.document());
        return mutate(actor -> service.createDraft(actor, command, body.target(), body.editorInstance(),
                required(body.baseArticleVersion()), required(body.baseRevision()), document));
    }

    @PostMapping("/drafts/get")
    public ResultContext<?> draft(@RequestBody DraftInput body) {
        return ResultContext.success(service.draft(actors.currentActor(), body.target(), body.draftId()));
    }

    @PostMapping("/drafts/list")
    public ResultContext<?> drafts(@RequestBody Target target) {
        return ResultContext.success(service.drafts(actors.currentActor(), target));
    }

    @PostMapping("/drafts/save")
    public ResultContext<?> saveDraft(@RequestHeader("Idempotency-Key") String key, @RequestBody String raw) {
        var body = read(raw, SaveDraftInput.class);
        var command = new SyncDraft(meta(key), body.target().scope(), body.target().articleId(), body.draftId(),
                body.editorInstance(), required(body.expectedDraftRevision()), required(body.baseArticleVersion()),
                required(body.baseRevision()), document(body.document()));
        return mutate(actor -> service.syncDraft(actor, command));
    }

    @PostMapping("/drafts/discard")
    public ResultContext<?> discard(@RequestHeader("Idempotency-Key") String key, @RequestBody FinishDraftInput body) {
        var command = meta(key);
        return mutate(actor -> service.discardDraft(actor, command, body.target(), body.draftId(),
                required(body.expectedDraftRevision())));
    }

    @PostMapping("/drafts/commit")
    public ResultContext<?> commit(@RequestHeader("Idempotency-Key") String key, @RequestBody FinishDraftInput body) {
        var command = meta(key);
        return mutate(actor -> service.commitDraft(actor, command, body.target(), body.draftId(),
                required(body.expectedDraftRevision()), required(body.expectedArticleVersion())));
    }

    @PostMapping("/operations/receipt")
    public ResultContext<?> receipt(@RequestBody ReceiptInput body) {
        return ResultContext.success(service.receipt(actors.currentActor(), body.scope(), body.type(), body.operationKey()));
    }

    private ResultContext<?> mutate(Function<TrustedActor, ?> work) {
        // Session and stable subject are revalidated inside the actual command transaction.
        return ResultContext.success(tx.required(() -> work.apply(actors.currentActorInTransaction())));
    }

    private <T> T read(String raw, Class<T> type) {
        if (raw.length() > 2 * 1024 * 1024 + 64 * 1024) throw new ArticleFailure(LIMIT_EXCEEDED);
        return json.readValue(raw, type);
    }

    private static DocumentInput document(DocumentBody body) {
        if (body == null || body.json() == null) throw new IllegalArgumentException("missing article document");
        return new DocumentInput(body.schemaVersion(), body.json().toString());
    }

    private static long required(Long value) {
        if (value == null) throw new IllegalArgumentException("missing version");
        return value;
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    public record Session(String subjectId) {
    }

    public record DocumentBody(String schemaVersion, JsonNode json) {
    }

    public record FeedInput(List<Scope> workspaceFilters, String cursor, Integer limit) {
    }

    public record LocateInput(String articleId) {
    }

    public record CreateInput(Scope scope, String folderId, String title, DocumentBody document,
                              String sharingConfirmation) {
    }

    public record SaveInput(Scope scope, String articleId, Long expectedVersion, SaveReason reason, String title,
                            DocumentBody document) {
    }

    public record MetadataInput(Target target, Long expectedVersion, String title, Metadata metadata) {
    }

    public record HistoryInput(Target target, Long before) {
    }

    public record RevisionInput(Target target, Long revisionNo) {
    }

    public record FolderOptionsInput(Scope scope, String cursor) {
    }

    public record RestoreInput(Target target, Long expectedVersion, Long revisionNo) {
    }

    public record CheckpointInput(Target target, Long revisionNo, String name) {
    }

    public record CreateDraftInput(Target target, String editorInstance, Long baseArticleVersion, Long baseRevision,
                                   DocumentBody document) {
    }

    public record DraftInput(Target target, String draftId) {
    }

    public record SaveDraftInput(Target target, String draftId, String editorInstance, Long expectedDraftRevision,
                                 Long baseArticleVersion, Long baseRevision, DocumentBody document) {
    }

    public record FinishDraftInput(Target target, String draftId, Long expectedDraftRevision,
                                   Long expectedArticleVersion) {
    }

    public record ReceiptInput(Scope scope, String type, String operationKey) {
    }
}
