package com.arte.article.transport;

import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.ResultContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import static com.arte.article.contract.ArticleErrorCode.*;

@RestControllerAdvice(assignableTypes = {ArticleWritingController.class, ArticleOrganizationController.class, ArticleCollaborationController.class, ArticleSearchController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ArticleWritingErrors {

    @ExceptionHandler(ArticleFailure.class)
    public ResponseEntity<?> failure(ArticleFailure error) {
        return response(error.code());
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

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<?> unavailable() {
        return response(AUTHORITY_UNAVAILABLE);
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class,
            ServletRequestBindingException.class, tools.jackson.core.JacksonException.class})
    public ResponseEntity<?> badRequest() {
        return ResponseEntity.badRequest().body(ResultContext.fail("文章请求无效").setCode("INVALID_ARGUMENT"));
    }

    private static ResponseEntity<?> response(ArticleErrorCode code) {
        return ResponseEntity.status(code.httpStatus()).body(ResultContext.fail(code.getDescription()).setCode(code.getValue()));
    }
}
