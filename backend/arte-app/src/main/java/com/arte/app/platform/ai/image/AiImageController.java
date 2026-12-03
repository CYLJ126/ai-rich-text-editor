package com.arte.app.platform.ai.image;

import com.arte.ai.api.conversation.ConversationService;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.AiProperties;
import com.arte.ai.web.AiHttpContext;
import com.arte.ai.web.ConversationExceptionHandler;
import com.arte.ai.web.request.ConversationRequests.Scope;
import com.arte.article.application.ArticleAiService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.ExecutionOwner;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.PartEvent;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import static com.arte.ai.application.auth.AdmissionAuthorization.CONVERSATION;
import static com.arte.ai.application.auth.AdmissionAuthorization.INVOKE;

/**
 * AI 聊天附件的登记、上传、状态、取消和受权读取。两处聊天复用同一入口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
@RestController
@RequestMapping({"/ai/images", "/ai/attachments"})
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public class AiImageController {
    private static final String UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private final AiHttpContext contexts;
    private final AiImageUploads uploads;
    private final ConversationService conversations;
    private final AdmissionAuthorization authorization;
    private final ArticleActorResolver actors;
    private final ObjectProvider<ArticleAiService.ReactiveOperations> articles;
    private final DatabaseClient database;
    private final Duration timeout;

    public AiImageController(AiHttpContext contexts, AiImageUploads uploads, ConversationService conversations,
                             AdmissionAuthorization authorization, ArticleActorResolver actors,
                             ObjectProvider<ArticleAiService.ReactiveOperations> articles, DatabaseClient database,
                             AiProperties properties) {
        this.contexts = contexts;
        this.uploads = uploads;
        this.conversations = conversations;
        this.authorization = authorization;
        this.actors = actors;
        this.articles = articles;
        this.database = database;
        Duration max = properties.limits().maximumTimeout();
        this.timeout = max.compareTo(Duration.ofSeconds(120)) < 0 ? max : Duration.ofSeconds(120);
    }

    @PostMapping("/uploads")
    public Mono<ResultContext<Draft>> create(Authentication auth, @Valid @RequestBody Create request,
                                             @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 256) String key, Locale locale) {
        return access(auth, request.scope, request.conversationId, key, true,
                owner -> uploads.create(owner, request.conversationId, request.name, request.mediaType, request.size, key))
                .flatMap(row -> draft(row, true).map(value -> success(value, locale)));
    }

    @PostMapping(path = "/uploads/{id}/content", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Mono<ResponseEntity<ResultContext<Draft>>> upload(Authentication auth, @PathVariable @Pattern(regexp = UUID) String id,
                                                             @RequestParam @NotBlank @Size(max = 256) String tenantId,
                                                             @RequestParam @NotBlank @Size(max = 256) String workspaceId,
                                                             @RequestParam @NotBlank @Size(max = 256) String conversationId,
                                                             @RequestHeader("Upload-Ticket") @Pattern(regexp = UUID) String ticket,
                                                             @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 256) String key,
                                                             @RequestBody Flux<PartEvent> parts, Locale locale) {
        Scope scope = new Scope(tenantId, workspaceId);
        return access(auth, scope, conversationId, key, true, owner -> uploads.upload(owner, conversationId, id, ticket,
                        key, parts, () -> access(auth, scope, conversationId, key, true, ignored -> Mono.empty())))
                .flatMap(row -> draft(row, false).map(value -> ResponseEntity
                        .status(row.state().equals("PROCESSING") || row.state().equals("UPLOADING") ? 202 : 200)
                        .body(success(value, locale))));
    }

    @PostMapping("/uploads/status")
    public Mono<ResultContext<Draft>> status(Authentication auth, @Valid @RequestBody Status request, Locale locale) {
        return access(auth, request.scope, request.conversationId, null, false,
                owner -> uploads.status(owner, request.conversationId, request.draftId))
                .flatMap(row -> draft(row, false).map(value -> success(value, locale)));
    }

    @PostMapping("/uploads/{id}/remove")
    public Mono<ResultContext<Draft>> remove(Authentication auth, @PathVariable @Pattern(regexp = UUID) String id,
                                             @Valid @RequestBody Remove request,
                                             @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 256) String key, Locale locale) {
        return access(auth, request.scope, request.conversationId, key, false,
                owner -> uploads.remove(owner, request.conversationId, id, request.expectedVersion, key))
                .flatMap(row -> draft(row, false).map(value -> success(value, locale)));
    }

    @PostMapping("/{id}/retire")
    public Mono<ResultContext<Boolean>> retire(Authentication auth, @PathVariable @Pattern(regexp = UUID) String id,
                                               @Valid @RequestBody Retire request,
                                               @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 256) String key,
                                               Locale locale) {
        return access(auth, request.scope, request.conversationId, key, false,
                owner -> uploads.retire(owner, request.conversationId, id, request.contentVersion, request.turnId))
                .thenReturn(success(true, locale));
    }

    @PostMapping("/documents/history")
    public Mono<ResultContext<List<R2dbcAiImages.DocumentLink>>> documents(Authentication auth, @Valid @RequestBody History request,
                                                                          Locale locale) {
        return access(auth, request.scope, request.conversationId, null, false,
                owner -> uploads.documents(owner, request.conversationId, request.turnIds).collectList())
                .map(rows -> success(rows, locale));
    }

    @GetMapping("/{id}/content")
    public Mono<ResponseEntity<Flux<org.springframework.core.io.buffer.DataBuffer>>> preview(
            Authentication auth, @PathVariable @Pattern(regexp = UUID) String id,
            @RequestParam @NotBlank @Size(max = 256) String tenantId,
            @RequestParam @NotBlank @Size(max = 256) String workspaceId,
            @RequestParam @NotBlank @Size(max = 256) String conversationId,
            @RequestParam @Positive long version, ServerWebExchange exchange) {
        Scope scope = new Scope(tenantId, workspaceId);
        return access(auth, scope, conversationId, null, false, owner -> uploads.preview(owner, conversationId, id, version))
                .map(row -> {
                    ResponseEntity.BodyBuilder headers = ResponseEntity.ok().contentType(MediaType.parseMediaType(row.type())).contentLength(row.size())
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                        .header("X-Content-Type-Options", "nosniff")
                        .header("Cross-Origin-Resource-Policy", "same-origin")
                        .header("Content-Security-Policy", "default-src 'none'; sandbox");
                    if (AiDocumentText.supported(row.type())) {
                        headers.header(HttpHeaders.CONTENT_DISPOSITION,
                                ContentDisposition.attachment().filename(row.name(), StandardCharsets.UTF_8).build().toString());
                    }
                    return headers.body(uploads.previewBytes(row, () -> access(auth, scope, conversationId, null, false,
                                        owner -> uploads.preview(owner, conversationId, id, version)).then())
                                .map(exchange.getResponse().bufferFactory()::wrap));
                });
    }

    @ExceptionHandler(Exception.class)
    public Mono<ResponseEntity<?>> handle(Exception error, ServerWebExchange exchange, Locale locale) {
        if (error instanceof AiUploadFailure failure) {
            return Mono.just(ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
                    .body(ResultContext.fail(failure.result, locale).setCode(failure.code)));
        }
        if (error instanceof org.springframework.web.method.annotation.HandlerMethodValidationException
                || error instanceof org.springframework.web.server.ServerWebInputException) {
            return Mono.just(ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                    .body(ResultContext.fail(ResultCodeEnum.FAIL, locale)));
        }
        if (error instanceof ArticleFailure) {
            return Mono.just(ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON)
                    .body(ResultContext.fail(ResultCodeEnum.AI_NOT_FOUND, locale)));
        }
        return Mono.just(ConversationExceptionHandler.handleAiFailure(error, exchange, locale));
    }

    private <T> Mono<T> access(Authentication auth, Scope scope, String chat, String operation,
                               boolean upload, Function<ExecutionOwner, Mono<T>> work) {
        Set<String> scopes = upload ? Set.of(CONVERSATION, INVOKE) : Set.of(CONVERSATION);
        return contexts.create(auth, scope, scopes, timeout, null, operation).flatMap(context -> {
            Mono<ExecutionContext> current = operation != null ? authorization.requireWrite(context, CONVERSATION)
                    : authorization.requireFreshRead(context, CONVERSATION);
            if (upload) {
                current = current.flatMap(value -> authorization.requireWrite(value, INVOKE));
            }
            return current.flatMap(value -> conversations.find(chat, value))
                    .filter(conversation -> conversation.state() == com.arte.ai.pojo.conversation.Conversation.State.ACTIVE)
                    .switchIfEmpty(Mono.error(AiUploadFailure.notFound()))
                    .flatMap(conversation -> articleAccess(auth, conversation.owner(), chat)
                            .then(Mono.defer(() -> work.apply(ExecutionOwners.from(context)))));
        });
    }

    private Mono<Void> articleAccess(Authentication auth, ExecutionOwner owner, String chat) {
        com.arte.core.pojo.platform.Scope scope = new com.arte.core.pojo.platform.Scope(owner.tenantId(), owner.workspaceId());
        ArticleAiService.ReactiveOperations article = articles.getIfAvailable();
        if (article != null) {
            return actors.resolve(auth).flatMap(actor -> article.linkedArticle(actor, scope, chat)
                    .flatMap(articleId -> article.requireRead(actor, new Target(scope, articleId))));
        }
        // 文章功能关闭时，已有关联的会话仍须通过文章访问条件。
        return database.sql("""
                SELECT 1 FROM arte_article_ai_conversation WHERE tenant_id = :tenant AND workspace_id = :space
                    AND subject_id = :owner AND conversation_id = :chat LIMIT 1
                """).bind("tenant", owner.tenantId()).bind("space", owner.workspaceId())
                .bind("owner", owner.subjectId()).bind("chat", chat).mapValue(Integer.class).one()
                .flatMap(ignored -> Mono.error(AiUploadFailure.notFound()));
    }

    private Mono<Draft> draft(R2dbcAiImages.Image row, boolean ticket) {
        String phase = switch (row.state()) {
            case "UPLOADING" -> row.attempt() == null ? "WAITING_FOR_FILE" : "STAGING";
            case "PROCESSING" -> "VALIDATING";
            default -> null;
        };
        boolean ready = row.state().equals("READY");
        return uploads.visionFrames(row).map(visionFrames -> new Draft(row.id(), row.state(), phase, row.version(), Instant.ofEpochMilli(row.expires()),
                ticket ? row.ticket() : null, row.name(), row.type(), row.size(), ready ? row.contentVersion() : null,
                row.width(), row.height(), row.frames(), ready && row.frames() != null ? visionFrames : null,
                row.failure(), row.state().equals("UPLOADING") && row.attempt() == null
                || row.state().equals("FAILED") && row.attempt() == null
                && (AiUploadFailure.INTERRUPTED.equals(row.failure()) || AiUploadFailure.STORAGE.equals(row.failure()))));
    }

    private static <T> ResultContext<T> success(T data, Locale locale) {
        return ResultContext.success(data, ResultCodeEnum.SUCCESS, locale);
    }

    /**
     * 退役某一历史轮次对指定附件版本的引用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 19:15 ✾
     */
    public record Retire(@Valid @NotNull Scope scope, @NotBlank @Size(max = 256) String conversationId,
                         @NotBlank @Size(max = 256) String turnId, @Positive long contentVersion) {}

    /**
     * 登记会话内附件草稿时使用的原文件声明。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    public record Create(@Valid @NotNull Scope scope, @NotBlank @Size(max = 256) String conversationId,
                         @NotBlank @Size(max = 200) String name, @NotBlank @Size(max = 128) String mediaType,
                         @Positive long size) {}

    /**
     * 查询草稿时声明的会话范围。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    public record Status(@Valid @NotNull Scope scope, @NotBlank @Size(max = 256) String conversationId,
                         @NotBlank @Pattern(regexp = UUID) String draftId) {}

    /**
     * 按当前可见的会话历史页批量读取文档引用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 17:40 ✾
     */
    public record History(@Valid @NotNull Scope scope, @NotBlank @Size(max = 256) String conversationId,
                          @NotNull @Size(min = 1, max = 100) List<@NotBlank @Size(max = 256) String> turnIds) {}

    /**
     * 带行版本的草稿移除请求。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    public record Remove(@Valid @NotNull Scope scope, @NotBlank @Size(max = 256) String conversationId,
                         @Positive long expectedVersion) {}

    /**
     * 当前草稿状态。登记响应附上传票据，可预览时才返回不可变内容版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:00 ✾
     */
    public record Draft(String draftId, String state, String phase, long version, Instant expiresAt, String uploadTicket,
                        String name, String mediaType, long size, Long contentVersion, Integer width, Integer height,
                        Integer frames, Integer visionFrames, String failureCode, boolean canUpload) {}
}
