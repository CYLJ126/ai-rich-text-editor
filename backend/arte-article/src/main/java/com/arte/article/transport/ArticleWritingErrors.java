package com.arte.article.transport;

import com.arte.ainew.api.entry.ActionMessageTemplate.Validation;
import com.arte.ainew.application.entry.ActionTemplateRenderer.InvalidTemplate;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * 将文章接口异常转换为客户端可处理的错误响应。
 */
@RestControllerAdvice(assignableTypes = {ArticleWritingController.class, ArticleOrganizationController.class, ArticleCollaborationController.class,
        ArticleSearchController.class, ArticleAiController.class, ArticleKnowledgeController.class, ArticleGovernanceController.class,
        ArticleAutomationController.class, ArticleCanvasController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ArticleWritingErrors {

    @ExceptionHandler(ArticleFailure.class)
    public ResponseEntity<?> failure(ArticleFailure error) {
        if (error.documentIssue() != null) {
            return ResponseEntity.status(error.code().httpStatus())
                    .body(ResultContext.fail(error.getMessage()).setCode(error.code().getValue()).setData(error.documentIssue()));
        }
        return response(error.code());
    }

    @ExceptionHandler(InvalidTemplate.class)
    public ResponseEntity<?> invalidTemplate(InvalidTemplate invalid, java.util.Locale locale) {
        return ResponseEntity.status(422).body(ResultContext.<Validation>fail(invalid.getResultCode(), locale)
                .setData(new Validation(invalid.issues())));
    }

    @ExceptionHandler(AdmissionException.class)
    public ResponseEntity<?> ai(AdmissionException error) {
        ResultCodeEnum code = error.getResultCode();
        int status = switch (code) {
            case AI_NOT_FOUND, AI_CONVERSATION_NOT_FOUND, AI_CONTEXT_NOT_FOUND -> 404;
            case AI_IDEMPOTENCY_CONFLICT, AI_VERSION_CONFLICT, AI_CONVERSATION_BUSY, AI_CONTEXT_EXPIRED_OR_INVALID ->
                    409;
            case AI_DEADLINE_EXCEEDED -> 408;
            default -> 422;
        };
        return ResponseEntity.status(status).body(ResultContext.fail(code.getDesc()).setCode(code.getCode()));
    }

    @ExceptionHandler(PlatformException.class)
    public ResponseEntity<?> platform(PlatformException error) {
        return switch (error.getCode()) {
            case UNAUTHENTICATED ->
                    ResponseEntity.status(401).body(ResultContext.fail("登录已失效").setCode("UNAUTHENTICATED"));
            case NOT_FOUND -> response(NOT_FOUND);
            case VERSION_CONFLICT -> response(VERSION_CONFLICT);
            case IDEMPOTENCY_CONFLICT -> response(IDEMPOTENCY_CONFLICT);
            case CAPABILITY_NOT_ENABLED -> response(CAPABILITY_NOT_READY);
            case AUTHORITY_UNAVAILABLE -> response(AUTHORITY_UNAVAILABLE);
            case INVALID_ARGUMENT, UNKNOWN_ACTION -> badRequest();
            default -> response(ACCESS_DENIED);
        };
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<?> forbidden() {
        return response(ACCESS_DENIED);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    public ResponseEntity<?> unavailable() {
        return response(AUTHORITY_UNAVAILABLE);
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class,
            ServerWebInputException.class, tools.jackson.core.JacksonException.class})
    public ResponseEntity<?> badRequest() {
        return ResponseEntity.badRequest().body(ResultContext.fail("文章请求无效").setCode("INVALID_ARGUMENT"));
    }

    private static ResponseEntity<?> response(ArticleErrorCode code) {
        return ResponseEntity.status(code.httpStatus()).body(ResultContext.fail(code.getDescription()).setCode(code.getValue()));
    }
}
