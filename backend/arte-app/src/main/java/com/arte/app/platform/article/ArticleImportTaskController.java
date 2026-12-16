package com.arte.app.platform.article;

import com.arte.article.application.ArticleMarkdownArchive.IssueKind;
import com.arte.article.application.ArticleMarkdownArchive;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.transport.ArticleWritingErrors;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import com.arte.core.pojo.platform.Scope;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;

import static com.arte.app.platform.article.ArticleImportTask.*;
import static com.arte.article.contract.ArticleContracts.HTTP_PREFIX;
import static com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED;

/**
 * 提供批量 Markdown 导入任务的上传、查询、预览、确认和取消接口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
@RestController
@RequestMapping(HTTP_PREFIX + "/imports/markdown-archive/tasks")
@PreAuthorize("isAuthenticated()")
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.distributed-import.enabled"}, havingValue = "true")
public class ArticleImportTaskController {
    private final R2dbcArticleImportTasks tasks;
    private final ArticleWritingErrors errors = new ArticleWritingErrors();

    ArticleImportTaskController(R2dbcArticleImportTasks tasks) {
        this.tasks = tasks;
    }

    @PostMapping
    public Mono<ResponseEntity<ResultContext<View>>> create(Authentication auth, @RequestHeader("Idempotency-Key") String key,
                                                             @RequestBody Create body) {
        return tasks.create(auth, body, key).map(created -> ResponseEntity.status(created.replay() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(ResultContext.success(created.task())));
    }

    @GetMapping
    public Mono<ResultContext<Page>> list(Authentication auth, @RequestParam String tenantId, @RequestParam String workspaceId,
                                          @RequestParam(required = false) String cursor, @RequestParam(required = false) State state,
                                          @RequestParam(defaultValue = "10") int size) {
        return tasks.list(auth, new Scope(tenantId, workspaceId), cursor, state, size).map(ResultContext::success);
    }

    @GetMapping("/{id}")
    public Mono<ResultContext<View>> get(Authentication auth, @PathVariable String id) {
        return tasks.get(auth, id).map(ResultContext::success);
    }

    @PutMapping(path = "/{id}/source", consumes = "application/octet-stream")
    public Mono<ResponseEntity<ResultContext<View>>> upload(Authentication auth, @PathVariable String id, ServerHttpRequest request) {
        long size = request.getHeaders().getContentLength();
        if (size == 0 || size > ArticleMarkdownArchive.MAX_UPLOAD_BYTES) {
            return Mono.just(ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(ResultContext.<View>fail("导入文件大小必须在 1 字节至 256 MiB 之间。").setCode(LIMIT_EXCEEDED.getValue())));
        }
        return Mono.using(() -> DataBufferUtils.subscriberInputStream(request.getBody(), 1),
                body -> tasks.upload(auth, id, body, size), ArticleImportTaskController::close)
                .map(value -> ResponseEntity.accepted().body(ResultContext.success(value)));
    }

    @GetMapping("/{id}/review")
    public Mono<ResultContext<Review>> review(Authentication auth, @PathVariable String id,
                                               @RequestParam(defaultValue = "0") int offset,
                                               @RequestParam(defaultValue = "5") int size,
                                               @RequestParam(required = false) IssueKind kind) {
        return tasks.review(auth, id, offset, size, kind).map(ResultContext::success);
    }

    @PostMapping("/{id}/confirm")
    public Mono<ResponseEntity<ResultContext<View>>> confirm(Authentication auth, @PathVariable String id, @RequestBody Confirm body) {
        return tasks.confirm(auth, id, body).map(value -> ResponseEntity.accepted().body(ResultContext.success(value)));
    }

    @PostMapping("/{id}/cancel")
    public Mono<ResultContext<View>> cancel(Authentication auth, @PathVariable String id) {
        return tasks.cancel(auth, id).map(ResultContext::success);
    }

    @ExceptionHandler(ArticleFailure.class)
    public ResponseEntity<?> articleFailure(ArticleFailure failure) {
        if (failure.code() == LIMIT_EXCEEDED) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(ResultContext.fail(failure.getMessage()).setCode(LIMIT_EXCEEDED.getValue()));
        }
        return errors.failure(failure);
    }

    @ExceptionHandler(PlatformException.class)
    public ResponseEntity<?> platformFailure(PlatformException failure) {
        return errors.platform(failure);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    public ResponseEntity<?> databaseFailure() {
        return errors.unavailable();
    }

    @ExceptionHandler({IllegalArgumentException.class, ServerWebInputException.class})
    public ResponseEntity<?> invalidRequest() {
        return errors.badRequest();
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<?> forbidden() {
        return errors.forbidden();
    }

    private static void close(InputStream input) {
        try {
            input.close();
        } catch (IOException ignored) {
            // The request has ended.
        }
    }
}
