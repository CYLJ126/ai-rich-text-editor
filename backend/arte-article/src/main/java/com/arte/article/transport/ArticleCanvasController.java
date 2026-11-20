package com.arte.article.transport;

import com.arte.article.application.ArticleCanvasService;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.contract.ArticleCanvas.*;
import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;

import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;
import static com.arte.article.contract.ArticleErrorCode.CANVAS_PREVIEW_FAILED;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 文章画布控制器
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 09:42 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/canvases")
@PreAuthorize("isAuthenticated()")
public class ArticleCanvasController {

    private static final int MAX_PREVIEW_BYTES = 8 * 1024 * 1024;
    private final ArticleCanvasService service;
    private final ArticleActorResolver actors;
    private final ArticleRevisionCommands revisions;
    private final ArticleWritingQueries queries;

    public ArticleCanvasController(ArticleCanvasService service, ArticleActorResolver actors, ArticleRevisionCommands revisions,
                                   ArticleWritingQueries queries) {
        this.service = service;
        this.actors = actors;
        this.revisions = revisions;
        this.queries = queries;
    }

    @PostMapping("/get")
    public Mono<ResultContext<Detail>> get(Authentication authentication, @RequestBody Location location) {
        return queries.canvasDetail(authentication, location).map(ResultContext::success);
    }

    @PostMapping("/drafts/save")
    public Mono<ResultContext<?>> saveDraft(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody SaveDraft input) {
        return revisions.saveCanvasDraft(authentication, meta(key), input).map(ResultContext::success);
    }

    public record SourceValidation(Scope scope, String articleId, Branch branch, Source data) {
    }

    @PostMapping("/source/validate")
    public Mono<ResultContext<?>> validateSource(Authentication authentication, @RequestBody SourceValidation input) {
        return revisions.validateCanvasSource(authentication, new Target(input.scope(), input.articleId()), input.branch(), input.data())
                .then(Mono.fromSupplier(ResultContext::success));
    }

    @PostMapping("/commit")
    public Mono<ResultContext<?>> commit(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody Commit input) {
        return revisions.commitCanvas(authentication, meta(key), input).map(ResultContext::success);
    }

    @PostMapping("/copy")
    public Mono<ResultContext<?>> copy(Authentication authentication, @RequestHeader("Idempotency-Key") String key, @RequestBody Copy input) {
        return revisions.copyCanvas(authentication, meta(key), input).map(ResultContext::success);
    }

    public record ReceiptRequest(Scope scope, String type, String key) {
    }

    @PostMapping("/receipts/get")
    public Mono<ResultContext<?>> receipt(Authentication authentication, @RequestBody ReceiptRequest input) {
        return queries.canvasReceipt(authentication, input.scope(), input.type(), input.key()).map(ResultContext::success);
    }

    @GetMapping("/source")
    public ResponseEntity<byte[]> source(@RequestParam String tenantId, @RequestParam String workspaceId,
                                         @RequestParam String articleId, @RequestParam long revisionNo,
                                         @RequestParam(required = false) String draftId, @RequestParam String nodeId,
                                         @RequestParam String canvasId, @RequestParam String canvasVersionId,
                                         @RequestParam(defaultValue = "canonical") String format) {
        if (!Set.of("canonical", "native").contains(format)) {
            throw new IllegalArgumentException("invalid canvas source format");
        }
        Location location = location(tenantId, workspaceId, articleId, revisionNo, draftId, nodeId);
        Source source = service.source(actors.currentActor(), location,
                canvasId, canvasVersionId);
        boolean diagram = "drawio".equals(source.canvasType());
        String name = source.title().replaceAll("[\\p{Cntrl}/\\\\]", "_").strip();
        boolean nativeWhiteboard = "whiteboard".equals(source.canvasType()) && "native".equals(format);
        return ArticleBinaryResponse.file(new Binary((name.isEmpty() ? "canvas" : name) + (diagram ? ".drawio" : nativeWhiteboard ? ".excalidraw" : ".json"),
                "application/octet-stream", "native".equals(format) ? service.nativeSource(actors.currentActor(), location, canvasId, canvasVersionId)
                : source.source().getBytes(StandardCharsets.UTF_8)), null, true);
    }

    @GetMapping("/asset")
    public ResponseEntity<byte[]> asset(@RequestParam String tenantId, @RequestParam String workspaceId,
                                        @RequestParam String articleId, @RequestParam long revisionNo,
                                        @RequestParam(required = false) String draftId, @RequestParam(required = false) String nodeId,
                                        @RequestParam(required = false) String canvasDraftId,
                                        @RequestParam(required = false) String canvasId, @RequestParam(required = false) String canvasVersionId, @RequestParam String fileId) {
        Location at = new Location(new Scope(tenantId, workspaceId), articleId,
                new Branch(draftId == null ? "FORMAL" : "DRAFT", revisionNo, draftId), nodeId, canvasDraftId);
        return ArticleBinaryResponse.file(service.asset(actors.currentActor(),
                at, canvasId, canvasVersionId, fileId), null, false);
    }

    @GetMapping("/preview")
    public Mono<ResponseEntity<byte[]>> preview(Authentication authentication, @RequestParam String tenantId, @RequestParam String workspaceId,
                                          @RequestParam String articleId, @RequestParam long revisionNo,
                                          @RequestParam(required = false) String draftId, @RequestParam String nodeId,
                                          @RequestParam String canvasId, @RequestParam String canvasVersionId,
                                          @RequestParam int page, @RequestParam String size) {
        return queries.canvasPreview(authentication, location(tenantId, workspaceId, articleId, revisionNo, draftId, nodeId),
                canvasId, canvasVersionId, page, size).map(preview -> {
            if ("FAILED".equals(preview.state())) throw new ArticleFailure(CANVAS_PREVIEW_FAILED);
            if (preview.png() == null)
                return ResponseEntity.accepted().header("Retry-After", "3").header("Cache-Control", "no-store").build();
            return ArticleBinaryResponse.file(new Binary("canvas.png", "image/png", preview.png()), null, false);
        });
    }

    @PostMapping(path = "/previews/retry", consumes = "application/octet-stream")
    public Mono<ResultContext<?>> preview(Authentication authentication, @RequestParam String tenantId, @RequestParam String workspaceId,
                                    @RequestParam String articleId, @RequestParam long revisionNo,
                                    @RequestParam(required = false) String draftId, @RequestParam String nodeId,
                                    @RequestParam String canvasId, @RequestParam String canvasVersionId,
                                    @RequestParam int page, @RequestParam String size, HttpServletRequest request) throws IOException {
        byte[] png = request.getInputStream().readNBytes(MAX_PREVIEW_BYTES + 1);
        if (png.length > MAX_PREVIEW_BYTES) throw new ArticleFailure(LIMIT_EXCEEDED);
        return revisions.putCanvasPreview(authentication, location(tenantId, workspaceId, articleId, revisionNo, draftId, nodeId),
                canvasId, canvasVersionId, page, size, png).then(Mono.fromSupplier(ResultContext::success));
    }

    private static Location location(String tenant, String workspace, String article, long revision, String draft, String node) {
        return new Location(new Scope(tenant, workspace), article, new Branch(draft == null ? "FORMAL" : "DRAFT", revision, draft), node, null);
    }

    private static CommandMeta meta(String key) {
        return new CommandMeta(key, UUID.randomUUID().toString());
    }
}
