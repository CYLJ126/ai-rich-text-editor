package com.arte.article.transport;

import com.arte.article.application.*;
import com.arte.article.application.ArticleCollaborationService.TrashItem;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Container;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleRemoteImages;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.spi.ArticleDeliveryPolicy.LinkRules;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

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
 * 提供文章批注、附件、回收站和发布管理接口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX)
@PreAuthorize("isAuthenticated()")
public class ArticleCollaborationController {

    private final ArticleFileExchangeService files;
    private final ArticleRemoteImages remote;
    private final ArticleActorResolver actors;
    private final JdbcTransactionRunner tx;
    private final ArticleWritingQueries queries;
    private final ArticleRevisionCommands revisions;

    public ArticleCollaborationController(ArticleFileExchangeService files, ArticleRemoteImages remote,
                                          ArticleActorResolver actors, JdbcTransactionRunner tx, ArticleWritingQueries queries,
                                          ArticleRevisionCommands revisions) {
        this.files = files;
        this.remote = remote;
        this.actors = actors;
        this.tx = tx;
        this.queries = queries;
        this.revisions = revisions;
    }

    /**
     * 查询批注线程或回复的分页条件。
     *
     * @param target   本次操作的目标文章或资源
     * @param threadId 批注线程标识
     * @param page     页码、页大小等分页条件
     */
    public record DiscussionPage(Target target, String threadId, PageQuery page) {
    }

    /**
     * 在正式修订的选区上创建批注线程的请求。
     *
     * @param target 本次操作的目标文章
     * @param anchor 批注所在的修订及选区
     * @param body   线程的首条评论
     */
    public record CreateThreadCommand(Target target, Anchor anchor, String body) {
    }

    /**
     * 回复或更新已有批注线程与评论的请求。
     *
     * @param target          本次操作的目标文章或资源
     * @param threadId        批注线程标识
     * @param commentId       评论标识
     * @param expectedVersion 调用方预期的资源版本
     * @param anchor          批注所在的修订及选区
     * @param body            提交或返回的正文、评论或通知内容
     */
    public record CommentCommand(Target target, String threadId, String commentId, long expectedVersion, Anchor anchor,
                                 String body) {
    }

    /**
     * 将一批文章移入回收站的请求。
     *
     * @param scope 所属租户和工作空间
     * @param items 本页或本次操作包含的条目
     */
    public record TrashCommand(Scope scope, List<TrashItem> items) {
    }

    /**
     * 恢复回收站文章的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param expectedVersion 调用方预期的资源版本
     * @param folderId 目录标识
     */
    public record RestoreCommand(Target target, long expectedVersion, String folderId) {
    }

    /**
     * 在指定空间内分页查询的条件。
     *
     * @param scope 所属租户和工作空间
     * @param page 页码、页大小等分页条件
     */
    public record ScopedPage(Scope scope, PageQuery page) {
    }

    /**
     * 申请私有附件上传凭据的请求。
     *
     * @param scope 所属租户和工作空间
     * @param name 用于显示的名称
     * @param mediaType 附件或导出产物的媒体类型
     * @param size 每页条数或文件字节大小
     * @param digest 内容或原操作的校验摘要
     */
    public record UploadTicket(Scope scope, String name, String mediaType, long size, String digest) {
    }

    /**
     * 从远程地址导入图片的请求。
     *
     * @param scope 所属租户和工作空间
     * @param url 待校验的远程图片地址
     */
    public record RemoteImage(Scope scope, String url) {
    }

    /**
     * 粘贴正文所需的源附件及目标文章。
     */
    public record PasteAttachments(Scope source, Target target, List<String> attachmentIds) {
    }

    /**
     * 在指定空间内定位记录的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     */
    public record ScopedId(Scope scope, String id) {
    }

    /**
     * 停用文章附件的请求。
     *
     * @param scope 所属租户和工作空间
     * @param id 当前记录的标识
     * @param expectedVersion 调用方预期的资源版本
     */
    public record RetireAttachment(Scope scope, String id, long expectedVersion) {
    }

    /**
     * 为固定修订登记导出任务的请求。
     *
     * @param target 本次操作的目标文章或资源
     * @param revisionNo 文章正文修订号
     * @param format 输入、输出或导出的格式
     */
    public record ExportCommand(Target target, long revisionNo, ExportFormat format) {
    }

    /**
     * 创建或预览交付的文章选择和范围。
     *
     * @param source 原始文章、引用资料或交付资源
     * @param mode 本次操作采用的处理方式
     * @param expiresAt 到期时间
     * @param items 本页或本次操作包含的条目
     * @param label 用于显示的标签
     */
    public record DeliveryRequest(Container source, DeliveryMode mode, Instant expiresAt, List<ItemSelection> items,
                                  String label, boolean allowCopy) {
    }

    /**
     * 更新交付模式、凭据或成员的请求。
     *
     * @param source 原始文章、引用资料或交付资源
     * @param id 当前记录的标识
     * @param expectedVersion 调用方预期的资源版本
     * @param mode 本次操作采用的处理方式
     * @param items 本页或本次操作包含的条目
     * @param itemId 当前处理的条目标识
     */
    public record DeliveryChange(Container source, String id, long expectedVersion, DeliveryMode mode,
                                 List<ItemSelection> items,
                                 String itemId, Boolean allowCopy) {
    }

    /**
     * 修改租户或空间交付规则的请求。
     *
     * @param scope 所属租户和工作空间
     * @param tenant 租户规则或是否操作租户层级
     * @param expectedVersion 调用方预期的资源版本
     * @param publicPublication 是否允许公开发布
     * @param publicFollowLatest 是否允许公开发布跟随最新修订
     * @param shareLinks 免登录分享链接规则
     * @param remoteImageHosts 允许导入图片的远程主机
     */
    public record PolicyCommand(Scope scope, boolean tenant, long expectedVersion, boolean publicPublication,
                                boolean publicFollowLatest, LinkRules shareLinks, Set<String> remoteImageHosts) {
    }

    /** 分页读取文章的批注线程。 */
    @PostMapping("/comments/listThreads")
    public Mono<ResultContext<?>> threads(Authentication authentication, @RequestBody DiscussionPage body) {
        return queries.threads(authentication, body.target(), page(body.page()), body.threadId()).map(ResultContext::success);
    }

    /** 分页读取指定线程中的评论。 */
    @PostMapping("/comments/listReplies")
    public Mono<ResultContext<?>> replies(Authentication authentication, @RequestBody DiscussionPage body) {
        return queries.replies(authentication, body.target(), page(body.page()), body.threadId()).map(ResultContext::success);
    }

    /** 在固定修订的选区创建批注。 */
    @PostMapping("/comments/createThread")
    public Mono<ResultContext<?>> createThread(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                               @RequestBody CreateThreadCommand body) {
        return revisions.createThread(authentication, meta(key), body.target(), body.anchor(), body.body()).map(ResultContext::success);
    }

    /** 向指定线程提交回复。 */
    @PostMapping("/comments/reply")
    public Mono<ResultContext<?>> reply(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                        @RequestBody CommentCommand body) {
        return revisions.replyToThread(authentication, meta(key), body.target(), body.threadId(), body.expectedVersion(), body.body())
                .map(ResultContext::success);
    }

    /** 修改或删除评论。 */
    @PostMapping("/comments/{operation:edit|delete}")
    public Mono<ResultContext<?>> edit(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                       @PathVariable String operation, @RequestBody CommentCommand body) {
        return revisions.editComment(authentication, meta(key), body.target(), body.threadId(), body.commentId(),
                body.expectedVersion(), body.body(), operation.equals("delete")).map(ResultContext::success);
    }

    /**
     * 解决、重开、重新定位或删除批注线程。
     */
    @PostMapping("/comments/{operation:resolve|reopen|reanchor|deleteThread}")
    public Mono<ResultContext<?>> transition(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                             @PathVariable String operation, @RequestBody CommentCommand body) {
        return revisions.changeThread(authentication, meta(key), body.target(), body.threadId(), body.expectedVersion(),
                operation, body.anchor()).map(ResultContext::success);
    }

    /** 将指定文章移入回收站。 */
    @PostMapping("/articles/{operation:trash|batchTrash}")
    public Mono<ResultContext<?>> trash(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody TrashCommand body) {
        return revisions.trashArticles(authentication, meta(key), body.scope(), list(body.items())).map(ResultContext::success);
    }

    /** 分页查询回收站中可管理的文章。 */
    @PostMapping("/articles/trashed")
    public Mono<ResultContext<?>> trashed(Authentication authentication, @RequestBody ScopedPage body) {
        return queries.trashed(authentication, body.scope(), page(body.page())).map(ResultContext::success);
    }

    /** 将指定文章恢复到正式列表。 */
    @PostMapping("/articles/restore")
    public Mono<ResultContext<?>> restore(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                          @RequestBody RestoreCommand body) {
        return revisions.restoreArticle(authentication, meta(key), body.target(), body.expectedVersion(), body.folderId())
                .map(ResultContext::success);
    }

    /** 申请私有附件上传凭据。 */
    @PostMapping("/attachments/createUpload")
    public Mono<ResultContext<?>> uploadTicket(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody UploadTicket body) {
        return revisions.createAttachmentTicket(authentication, meta(key), body.scope(), body.name(), body.mediaType(), body.size(), body.digest())
                .map(ResultContext::success);
    }

    /** 上传字节并确认附件元数据。 */
    @PostMapping(path = "/attachments/completeUpload", consumes = "application/octet-stream")
    public Mono<ResultContext<?>> completeUpload(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestParam String tenantId,
                                                 @RequestParam String workspaceId, @RequestParam String id, HttpServletRequest request) throws IOException {
        return revisions.completeAttachment(authentication, meta(key), new Scope(tenantId, workspaceId), id,
                request.getInputStream(), request.getContentLengthLong()).map(ResultContext::success);
    }

    /** 从经校验的远程地址导入图片。 */
    @PostMapping("/attachments/importRemoteImage")
    public Mono<ResultContext<?>> remoteImage(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                              @RequestBody RemoteImage body) {
        CommandMeta command = meta(key);
        return revisions.remoteImageHosts(authentication, body.scope())
                .flatMap(hosts -> Mono.fromCallable(() -> remote.fetch(body.url(), hosts)).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(image -> revisions.importRemoteImage(authentication, command, body.scope(), body.url(), image))
                .map(ResultContext::success);
    }

    /**
     * 校验附件引用权限，并将跨工作空间的附件复制到目标空间。
     */
    @PostMapping("/attachments/copyForPaste")
    public Mono<ResultContext<?>> copyForPaste(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                               @RequestBody PasteAttachments body) {
        return revisions.copyAttachmentsForPaste(authentication, meta(key), body.source(), body.target(), body.attachmentIds())
                .map(ResultContext::success);
    }

    /** 停用指定文章附件。 */
    @PostMapping("/attachments/retire")
    public Mono<ResultContext<?>> retire(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody RetireAttachment body) {
        return revisions.retireAttachment(authentication, meta(key), body.scope(), body.id(), body.expectedVersion()).map(ResultContext::success);
    }

    /** 按正文引用读取授权附件。 */
    @GetMapping("/attachments/read")
    public void attachment(Authentication authentication, @RequestParam String tenantId, @RequestParam String workspaceId, @RequestParam String id,
                           @RequestParam(required = false) String articleId, @RequestParam(required = false) Long revision,
                           @RequestParam(required = false) String draftId, @RequestHeader(name = "Range", required = false) String range,
                           HttpServletResponse response) throws IOException {
        Scope scope = new Scope(tenantId, workspaceId);
        var authorized = java.util.Objects.requireNonNull(
                queries.attachmentDownload(authentication, scope, id, articleId, revision, draftId).block());
        // 现有 Servlet 写出由连接线程消费数据库数据流，关闭流会取消未读分片。
        var file = new ArticleAttachmentService.Download(authorized.name(), authorized.mediaType(), authorized.size(), (offset, length, output) -> {
            try (var chunks = authorized.bytes().apply(offset, length).toStream(1)) {
                var iterator = chunks.iterator();
                while (iterator.hasNext()) {
                    output.write(iterator.next());
                    output.flush();
                }
            }
        });
        ArticleBinaryResponse.write(file, range, ArticleAttachmentService.DOWNLOAD_MEDIA_TYPE.equals(file.mediaType()), response);
    }

    /** 预览导入内容及格式提示。 */
    @PostMapping(path = "/imports/preview", consumes = "application/octet-stream")
    public Mono<ResultContext<?>> importPreview(Authentication authentication, @RequestParam String tenantId, @RequestParam String workspaceId,
                                                @RequestParam ExportFormat format, HttpServletRequest request) {
        return revisions.previewImport(authentication, new Scope(tenantId, workspaceId), format,
                read(request, ArticleFileExchangeService.MAX_BYTES)).map(ResultContext::success);
    }

    /** 核对预览摘要并将导入内容保存为文章。 */
    @PostMapping(path = "/imports/commit", consumes = "application/octet-stream")
    public Mono<ResultContext<?>> importCommit(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                         @RequestParam String tenantId,
                                         @RequestParam String workspaceId, @RequestParam ExportFormat format, @RequestParam String digest,
                                         @RequestHeader("Article-Title") String encodedTitle, @RequestParam(required = false) String folderId,
                                         @RequestParam(required = false) String sharingConfirmation, HttpServletRequest request) {
        byte[] bytes = read(request, ArticleFileExchangeService.MAX_BYTES);
        String title = java.net.URLDecoder.decode(encodedTitle, java.nio.charset.StandardCharsets.UTF_8);
        return revisions.importArticle(authentication, meta(key), new Scope(tenantId, workspaceId), format, bytes,
                digest, title, folderId, sharingConfirmation).map(ResultContext::success);
    }

    @PostMapping(path = "/imports/markdown-archive/preview", consumes = "application/octet-stream")
    public Mono<ResultContext<?>> previewMarkdownArchive(Authentication authentication, @RequestParam String tenantId,
                                                          @RequestParam String workspaceId, HttpServletRequest request) {
        return revisions.previewMarkdownArchive(authentication, new Scope(tenantId, workspaceId),
                read(request, ArticleFileExchangeService.MAX_BYTES)).map(ResultContext::success);
    }

    @PostMapping(path = "/imports/markdown-archive/commit", consumes = "application/octet-stream")
    public Mono<ResultContext<?>> importMarkdownArchive(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                                         @RequestParam String tenantId, @RequestParam String workspaceId,
                                                         @RequestParam String digest, HttpServletRequest request) {
        byte[] bytes = read(request, ArticleFileExchangeService.MAX_BYTES);
        return revisions.importMarkdownArchive(authentication, meta(key), new Scope(tenantId, workspaceId), bytes, digest)
                .map(ResultContext::success);
    }

    public record PublicationCopy(Scope scope, String publicationId, long generation, String articleId) {
    }

    @PostMapping("/publication/copy")
    public ResultContext<?> copyPublication(@RequestHeader("Idempotency-Key") String key, @RequestBody PublicationCopy body) {
        return mutate(actor -> files.copyPublication(actor, body.scope(), meta(key), body.publicationId(), body.generation(), body.articleId()));
    }

    public record BatchMarkdownExport(Scope scope, List<ArticleFileExchangeService.ExportSelection> items) {
    }

    @PostMapping("/exports/markdown-batch")
    public Mono<ResponseEntity<byte[]>> exportMarkdownBatch(Authentication authentication, @RequestBody BatchMarkdownExport body) {
        return queries.exportMarkdownBatch(authentication, body.scope(), list(body.items()))
                .map(file -> ArticleBinaryResponse.file(file, null, true));
    }

    /** 为固定修订登记导出任务。 */
    @PostMapping("/exports/create")
    public Mono<ResultContext<?>> export(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                         @RequestBody ExportCommand body) {
        return revisions.createExport(authentication, meta(key), body.target(), body.revisionNo(), body.format())
                .map(ResultContext::success);
    }

    /** 查询导出任务的生成状态。 */
    @PostMapping("/exports/status")
    public Mono<ResultContext<?>> exportStatus(Authentication authentication, @RequestBody ScopedId body) {
        return queries.exportStatus(authentication, body.scope(), body.id()).map(ResultContext::success);
    }

    /** 下载已生成的文章导出文件。 */
    @GetMapping("/exports/download")
    public Mono<ResponseEntity<byte[]>> download(Authentication authentication, @RequestParam String tenantId,
                                                 @RequestParam String workspaceId, @RequestParam String id) {
        return queries.exportDownload(authentication, new Scope(tenantId, workspaceId), id)
                .map(file -> ArticleBinaryResponse.file(file, null, true));
    }

    /** 预览发布或链接分享的实际内容。 */
    @PostMapping({"/{channel:publication}/preview", "/sharing/{channel:links}/preview"})
    public Mono<ResultContext<?>> preview(Authentication authentication, @PathVariable String channel, @RequestBody DeliveryRequest body) {
        return queries.deliveryPreview(authentication, body.source(), kind(channel), body.mode(), body.expiresAt(), list(body.items()))
                .map(ResultContext::success);
    }

    /** 列出容器已有的公开发布或分享链接。 */
    @PostMapping({"/{channel:publication}/list", "/sharing/{channel:links}/list"})
    public Mono<ResultContext<?>> list(Authentication authentication, @PathVariable String channel, @RequestBody Container source) {
        return queries.deliveries(authentication, source, kind(channel)).map(ResultContext::success);
    }

    /** 列出可用于交付的固定文章修订。 */
    @PostMapping({"/{channel:publication}/options", "/sharing/{channel:links}/options"})
    public Mono<ResultContext<?>> deliveryOptions(Authentication authentication, @PathVariable String channel,
                                                   @RequestBody Container source) {
        return queries.deliveryOptions(authentication, source, kind(channel)).map(ResultContext::success);
    }

    /** 创建公开发布或免登录分享。 */
    @PostMapping({"/{channel:publication}/publish", "/sharing/{channel:links}/create"})
    public Mono<ResponseEntity<ResultContext<?>>> createDelivery(Authentication authentication, @PathVariable String channel,
            @RequestHeader("Idempotency-Key") String key, @RequestBody DeliveryRequest body) {
        return revisions.createDelivery(authentication, meta(key), body.source(), kind(channel), body.mode(),
                        body.expiresAt(), body.label(), list(body.items()), body.allowCopy())
                .map(issued -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(issued)));
    }

    /** 以选定修订替换当前交付快照。 */
    @PostMapping({"/{channel:publication}/update", "/sharing/{channel:links}/update"})
    public Mono<ResponseEntity<ResultContext<?>>> updateDelivery(Authentication authentication, @PathVariable String channel,
            @RequestHeader("Idempotency-Key") String key, @RequestBody DeliveryChange body) {
        return revisions.updateDelivery(authentication, meta(key), body.source(), kind(channel), body.id(),
                        body.expectedVersion(), body.mode(), list(body.items()), body.itemId())
                .map(issued -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(issued)));
    }

    /** 更新跟随模式、分享凭据或公开发布的复制许可。 */
    @PostMapping({"/{channel:publication}/{operation:setCopy|setMode}", "/sharing/{channel:links}/{operation:rotate|setMode}"})
    public Mono<ResponseEntity<ResultContext<?>>> changeDeliverySettings(Authentication authentication, @PathVariable String channel,
            @PathVariable String operation, @RequestHeader("Idempotency-Key") String key, @RequestBody DeliveryChange body) {
        return revisions.changeDeliverySettings(authentication, meta(key), body.source(), kind(channel), body.id(),
                        body.expectedVersion(), operation, body.mode(), list(body.items()), body.itemId(), body.allowCopy())
                .map(issued -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(issued)));
    }

    /** 撤回交付或撤销交付中的一篇文章。 */
    @PostMapping({"/{channel:publication}/{operation:withdraw|revokeItem}",
            "/sharing/{channel:links}/{operation:revoke|revokeItem}"})
    public Mono<ResponseEntity<ResultContext<?>>> revokeDelivery(Authentication authentication, @PathVariable String channel,
            @PathVariable String operation, @RequestHeader("Idempotency-Key") String key, @RequestBody DeliveryChange body) {
        return revisions.revokeDelivery(authentication, meta(key), body.source(), kind(channel), body.id(),
                        body.expectedVersion(), "revokeItem".equals(operation), body.mode(), list(body.items()), body.itemId())
                .map(issued -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(ResultContext.success(issued)));
    }

    /** 查询当前租户及空间交付规则。 */
    @PostMapping("/delivery/policy/get")
    public Mono<ResultContext<?>> policy(Authentication authentication, @RequestBody Scope scope) {
        return queries.deliveryPolicy(authentication, scope).map(ResultContext::success);
    }

    /** 修改租户或空间的交付规则。 */
    @PostMapping("/delivery/policy/update")
    public Mono<ResultContext<?>> changePolicy(Authentication authentication, @RequestHeader("Idempotency-Key") String key,
                                               @RequestBody PolicyCommand body) {
        return revisions.changeDeliveryPolicy(authentication, meta(key), body.scope(), body.tenant(), body.expectedVersion(),
                body.publicPublication(), body.publicFollowLatest(), body.shareLinks(),
                body.remoteImageHosts() == null ? Set.of() : body.remoteImageHosts()).map(ResultContext::success);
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
