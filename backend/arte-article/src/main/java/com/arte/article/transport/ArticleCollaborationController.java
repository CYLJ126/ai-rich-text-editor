package com.arte.article.transport;

import com.arte.article.application.*;
import com.arte.article.application.ArticleCollaborationService.TrashItem;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleRemoteImages.Image;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleDeliveryPolicy.LinkRules;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.PublicTransactionRunner;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static com.arte.article.contract.ArticleCollaboration.*;
import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;
import static com.arte.article.contract.ArticleErrorCode.INVALID_DOCUMENT;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 文章集合接口 Controller
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX)
@PreAuthorize("isAuthenticated()")
public class ArticleCollaborationController {

    private final ArticleCollaborationService collaboration;
    private final ArticleAttachmentService attachments;
    private final ArticleDeliveryService deliveries;
    private final ArticleFileExchangeService files;
    private final ArticleRemoteImageService remote;
    private final ArticleActorResolver actors;
    private final PublicTransactionRunner tx;

    public ArticleCollaborationController(ArticleCollaborationService collaboration, ArticleAttachmentService attachments,
                                          ArticleDeliveryService deliveries, ArticleFileExchangeService files, ArticleRemoteImageService remote,
                                          ArticleActorResolver actors, PublicTransactionRunner tx) {
        this.collaboration = collaboration;
        this.attachments = attachments;
        this.deliveries = deliveries;
        this.files = files;
        this.remote = remote;
        this.actors = actors;
        this.tx = tx;
    }

    public record DiscussionPage(Target target, String threadId, PageQuery page) {
    }

    public record CommentCommand(Target target, String threadId, String commentId, long expectedVersion, Anchor anchor,
                                 String body) {
    }

    public record TrashCommand(Scope scope, List<TrashItem> items) {
    }

    public record RestoreCommand(Target target, long expectedVersion, String folderId) {
    }

    public record ScopedPage(Scope scope, PageQuery page) {
    }

    public record UploadTicket(Scope scope, String name, String mediaType, long size, String digest) {
    }

    public record RemoteImage(Scope scope, String url) {
    }

    public record ScopedId(Scope scope, String id) {
    }

    public record RetireAttachment(Scope scope, String id, long expectedVersion) {
    }

    public record ExportCommand(Target target, long revisionNo, ExportFormat format) {
    }

    public record DeliveryRequest(Container source, DeliveryMode mode, Instant expiresAt, List<ItemSelection> items,
                                  String label) {
    }

    public record DeliveryChange(Container source, String id, long expectedVersion, DeliveryMode mode,
                                 List<ItemSelection> items,
                                 String itemId) {
    }

    public record PolicyCommand(Scope scope, boolean tenant, long expectedVersion, boolean publicPublication,
                                boolean publicFollowLatest, LinkRules shareLinks, Set<String> remoteImageHosts) {
    }

    @PostMapping("/comments/listThreads")
    public ResultContext<?> threads(@RequestBody DiscussionPage body) {
        return ResultContext.success(collaboration.threads(actors.currentActor(), body.target(), page(body.page())));
    }

    @PostMapping("/comments/listReplies")
    public ResultContext<?> replies(@RequestBody DiscussionPage body) {
        return ResultContext.success(collaboration.replies(actors.currentActor(), body.target(), body.threadId(), page(body.page())));
    }

    @PostMapping("/comments/createThread")
    public ResultContext<?> createThread(@RequestHeader("Idempotency-Key") String key, @RequestBody CommentCommand body) {
        return mutate(actor -> collaboration.create(actor, body.target(), meta(key), body.anchor(), body.body()));
    }

    @PostMapping("/comments/reply")
    public ResultContext<?> reply(@RequestHeader("Idempotency-Key") String key, @RequestBody CommentCommand body) {
        return mutate(actor -> collaboration.reply(actor, body.target(), meta(key), body.threadId(), body.expectedVersion(), body.body()));
    }

    @PostMapping("/comments/{operation:edit|delete}")
    public ResultContext<?> edit(@RequestHeader("Idempotency-Key") String key, @PathVariable String operation,
                                 @RequestBody CommentCommand body) {
        return mutate(actor -> collaboration.edit(actor, body.target(), meta(key), body.threadId(), body.commentId(),
                body.expectedVersion(), body.body(), operation.equals("delete")));
    }

    @PostMapping("/comments/{operation:resolve|reopen|reanchor}")
    public ResultContext<?> transition(@RequestHeader("Idempotency-Key") String key, @PathVariable String operation,
                                       @RequestBody CommentCommand body) {
        return mutate(actor -> collaboration.transition(actor, body.target(), meta(key), body.threadId(), body.expectedVersion(),
                operation, body.anchor()));
    }

    @PostMapping("/articles/{operation:trash|batchTrash}")
    public ResultContext<?> trash(@RequestHeader("Idempotency-Key") String key, @RequestBody TrashCommand body) {
        return mutate(actor -> collaboration.trash(actor, body.scope(), meta(key), list(body.items())));
    }

    @PostMapping("/articles/trashed")
    public ResultContext<?> trashed(@RequestBody ScopedPage body) {
        return ResultContext.success(collaboration.trash(actors.currentActor(), body.scope(), page(body.page())));
    }

    @PostMapping("/articles/restore")
    public ResultContext<?> restore(@RequestHeader("Idempotency-Key") String key, @RequestBody RestoreCommand body) {
        return mutate(actor -> collaboration.restore(actor, body.target(), meta(key), body.expectedVersion(), body.folderId()));
    }

    @PostMapping("/attachments/createUpload")
    public ResultContext<?> uploadTicket(@RequestHeader("Idempotency-Key") String key, @RequestBody UploadTicket body) {
        return mutate(actor -> attachments.ticket(actor, body.scope(), meta(key), body.name(), body.mediaType(), body.size(), body.digest()));
    }

    @PostMapping(path = "/attachments/completeUpload", consumes = "application/octet-stream")
    public ResultContext<?> completeUpload(@RequestHeader("Idempotency-Key") String key, @RequestParam String tenantId,
                                           @RequestParam String workspaceId, @RequestParam String id, HttpServletRequest request) {
        byte[] bytes = read(request, ArticleAttachmentService.MAX_BYTES);
        return mutate(actor -> attachments.complete(actor, new Scope(tenantId, workspaceId), meta(key), id, bytes));
    }

    @PostMapping("/attachments/importRemoteImage")
    public ResultContext<?> remoteImage(@RequestHeader("Idempotency-Key") String key, @RequestBody RemoteImage body) {
        CommandMeta command = meta(key);
        Image image = remote.fetch(actors.currentActor(), body.scope(), body.url());
        return mutate(actor -> remote.accept(actor, body.scope(), command, body.url(), image));
    }

    @PostMapping("/attachments/retire")
    public ResultContext<?> retire(@RequestHeader("Idempotency-Key") String key, @RequestBody RetireAttachment body) {
        return mutate(actor -> attachments.retire(actor, body.scope(), meta(key), body.id(), body.expectedVersion()));
    }

    @GetMapping("/attachments/read")
    public ResponseEntity<byte[]> attachment(@RequestParam String tenantId, @RequestParam String workspaceId, @RequestParam String id,
                                             @RequestParam(required = false) String articleId, @RequestParam(required = false) Long revision,
                                             @RequestParam(required = false) String draftId, @RequestHeader(name = "Range", required = false) String range) {
        Scope scope = new Scope(tenantId, workspaceId);
        TrustedActor actor = actors.currentActor();
        Binary binary;
        if (articleId == null && revision == null && draftId == null) {
            binary = attachments.independent(actor, scope, id);
        } else {
            if (articleId == null || revision == null) {
                throw new IllegalArgumentException("attachment reference required");
            }
            binary = attachments.referenced(actor, new Target(scope, articleId), id, revision, draftId);
        }
        return ArticleBinaryResponse.file(binary, range, false);
    }

    @PostMapping(path = "/imports/preview", consumes = "application/octet-stream")
    public ResultContext<?> importPreview(@RequestParam String tenantId, @RequestParam String workspaceId,
                                          @RequestParam ExportFormat format, HttpServletRequest request) {
        return ResultContext.success(files.preview(actors.currentActor(), new Scope(tenantId, workspaceId),
                format, read(request, ArticleFileExchangeService.MAX_BYTES)));
    }

    @PostMapping(path = "/imports/commit", consumes = "application/octet-stream")
    public ResultContext<?> importCommit(@RequestHeader("Idempotency-Key") String key, @RequestParam String tenantId,
                                         @RequestParam String workspaceId, @RequestParam ExportFormat format, @RequestParam String digest,
                                         @RequestHeader("Article-Title") String encodedTitle, @RequestParam(required = false) String folderId,
                                         @RequestParam(required = false) String sharingConfirmation, HttpServletRequest request) {
        byte[] bytes = read(request, ArticleFileExchangeService.MAX_BYTES);
        String title = java.net.URLDecoder.decode(encodedTitle, java.nio.charset.StandardCharsets.UTF_8);
        return mutate(actor -> files.commit(actor, new Scope(tenantId, workspaceId), meta(key), format, bytes,
                digest, title, folderId, sharingConfirmation));
    }

    @PostMapping("/exports/create")
    public ResultContext<?> export(@RequestHeader("Idempotency-Key") String key, @RequestBody ExportCommand body) {
        return mutate(actor -> files.create(actor, body.target(), meta(key), body.revisionNo(), body.format()));
    }

    @PostMapping("/exports/status")
    public ResultContext<?> exportStatus(@RequestBody ScopedId body) {
        return ResultContext.success(files.status(actors.currentActor(), body.scope(), body.id()));
    }

    @GetMapping("/exports/download")
    public ResponseEntity<byte[]> download(@RequestParam String tenantId, @RequestParam String workspaceId, @RequestParam String id) {
        return ArticleBinaryResponse.file(files.download(actors.currentActor(), new Scope(tenantId, workspaceId), id), null, true);
    }

    @PostMapping({"/{channel:publication}/preview", "/sharing/{channel:links}/preview"})
    public ResultContext<?> preview(@PathVariable String channel, @RequestBody DeliveryRequest body) {
        return ResultContext.success(deliveries.preview(actors.currentActor(), body.source(), kind(channel), body.mode(),
                body.expiresAt(), list(body.items())));
    }

    @PostMapping({"/{channel:publication}/list", "/sharing/{channel:links}/list"})
    public ResultContext<?> list(@PathVariable String channel, @RequestBody Container source) {
        return ResultContext.success(deliveries.list(actors.currentActor(), source, kind(channel)));
    }

    @PostMapping({"/{channel:publication}/options", "/sharing/{channel:links}/options"})
    public ResultContext<?> deliveryOptions(@PathVariable String channel, @RequestBody Container source) {
        return ResultContext.success(deliveries.options(actors.currentActor(), source, kind(channel)));
    }

    @PostMapping({"/{channel:publication}/publish", "/sharing/{channel:links}/create"})
    public ResponseEntity<ResultContext<?>> createDelivery(@PathVariable String channel, @RequestHeader("Idempotency-Key") String key,
                                                           @RequestBody DeliveryRequest body) {
        ResultContext<?> result = mutate(actor -> deliveries.create(actor, meta(key), body.source(), kind(channel), body.mode(),
                body.expiresAt(), body.label(), list(body.items())));
        return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(result);
    }

    @PostMapping({"/{channel:publication}/{operation:update|setMode|withdraw|revokeItem}",
            "/sharing/{channel:links}/{operation:update|setMode|rotate|revoke|revokeItem}"})
    public ResponseEntity<ResultContext<?>> changeDelivery(@PathVariable String channel, @PathVariable String operation,
                                                           @RequestHeader("Idempotency-Key") String key, @RequestBody DeliveryChange body) {
        ResultContext<?> result = mutate(actor -> deliveries.change(actor, meta(key), body.source(), kind(channel), body.id(),
                body.expectedVersion(), operation.equals("withdraw") ? "revoke" : operation, body.mode(), list(body.items()), body.itemId()));
        return ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(result);
    }

    @PostMapping("/delivery/policy/get")
    public ResultContext<?> policy(@RequestBody Scope scope) {
        return ResultContext.success(deliveries.policy(actors.currentActor(), scope));
    }

    @PostMapping("/delivery/policy/update")
    public ResultContext<?> changePolicy(@RequestHeader("Idempotency-Key") String key, @RequestBody PolicyCommand body) {
        return mutate(actor -> deliveries.changePolicy(actor, body.scope(), meta(key), body.tenant(), body.expectedVersion(),
                body.publicPublication(), body.publicFollowLatest(), body.shareLinks(),
                body.remoteImageHosts() == null ? Set.of() : body.remoteImageHosts()));
    }

    private ResultContext<?> mutate(Function<TrustedActor, ?> command) {
        return ResultContext.success(tx.required(() -> command.apply(actors.currentActorInTransaction())));
    }

    private static DeliveryKind kind(String channel) {
        return channel.equals("publication") ? DeliveryKind.PUBLICATION : DeliveryKind.LINK;
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }

    private static PageQuery page(PageQuery page) {
        return page == null ? new PageQuery(1, 20) : page;
    }

    private static <T> List<T> list(List<T> items) {
        return items == null ? List.of() : items;
    }

    private static byte[] read(HttpServletRequest request, int limit) {
        if (request.getContentLengthLong() > limit) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        try {
            byte[] bytes = request.getInputStream().readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new ArticleFailure(LIMIT_EXCEEDED);
            }
            return bytes;
        } catch (IOException exception) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }
}
