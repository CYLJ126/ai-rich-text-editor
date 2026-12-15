package com.arte.ai.web;

import com.arte.ai.api.entry.ActionMessageTemplate.Validation;
import com.arte.ai.application.entry.ActionTemplateRenderer.InvalidTemplate;
import com.arte.ai.application.execution.DispatchSchedulingException;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.web.controller.*;
import com.arte.core.diagnostics.SafeExceptionDiagnostics;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.IResult;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import io.r2dbc.spi.R2dbcException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.server.ServerWebExchange;

import java.util.Locale;

/**
 * 同步参数错误和 Mono 异步错误统一包装，分页失败保持 PageView 的响应结构。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/7 15:38 ✾
 */
@RestControllerAdvice(assignableTypes = {AiConversationController.class, AiChatController.class, AiActionConfigurationController.class,
        AiActionTemplateTrialController.class,
        com.arte.ai.web.controller.AiChatCommandController.class, AiInvocationController.class, AiToolInvocationController.class, AiToolChatController.class, com.arte.ai.web.controller.AiToolChatCommandController.class, AiConversationSearchController.class, AiBudgetController.class, AiReconciliationController.class, AiConfigurationController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class ConversationExceptionHandler {

    @ExceptionHandler(Exception.class)
    public ResponseEntity<IResult> handle(Exception exception, ServerWebExchange request, Locale locale) {
        return handleAiFailure(exception, request, locale);
    }

    public static ResponseEntity<IResult> handleAiFailure(Exception exception, ServerWebExchange request, Locale locale) {
        if (exception instanceof InvalidTemplate invalid) {
            return ResponseEntity.status(422).contentType(MediaType.APPLICATION_JSON)
                    .body(ResultContext.<Validation>fail(invalid.getResultCode(), locale)
                    .setData(new Validation(invalid.issues())));
        }
        if (exception instanceof DispatchSchedulingException scheduling) {
            boolean full = scheduling.reason() == DispatchSchedulingException.Reason.QUEUE_FULL;
            var code = full ? ResultCodeEnum.AI_DISPATCH_QUEUE_FULL : ResultCodeEnum.AI_DISPATCH_UNAVAILABLE;
            var response = ResponseEntity.status(full ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.SERVICE_UNAVAILABLE);
            if (full) response.header("Retry-After", "5");
            log.warn("AI HTTP rejected, method={}, path={}, status={}, code={}, reason={}",
                    request.getRequest().getMethod(), request.getRequest().getPath().value(), full ? 429 : 503, code.getCode(), scheduling.reason());
            return response.contentType(MediaType.APPLICATION_JSON).body(ResultContext.fail(code, locale));
        }
        var status = HttpStatus.INTERNAL_SERVER_ERROR;
        ResultCodeEnum code = null;
        if (exception instanceof com.arte.ai.common.search.SearchFailure search) {
            status = switch (search.code()) {
                case SEARCH_EXPIRED -> HttpStatus.GONE;
                case SEARCH_LIMIT_REACHED -> HttpStatus.TOO_MANY_REQUESTS;
                case SEARCH_BUSY -> HttpStatus.CONFLICT;
                case INVALID_CURSOR, GROUP_FILTER_NOT_AVAILABLE -> HttpStatus.BAD_REQUEST;
                default -> HttpStatus.SERVICE_UNAVAILABLE;
            };
            code = switch (search.code()) {
                case SEARCH_EXPIRED -> ResultCodeEnum.AI_SEARCH_EXPIRED;
                case SEARCH_LIMIT_REACHED -> ResultCodeEnum.AI_SEARCH_LIMIT_REACHED;
                case SEARCH_BUSY -> ResultCodeEnum.AI_SEARCH_BUSY;
                case INVALID_CURSOR -> ResultCodeEnum.AI_SEARCH_INVALID_CURSOR;
                case GROUP_FILTER_NOT_AVAILABLE -> ResultCodeEnum.AI_SEARCH_GROUP_NOT_AVAILABLE;
                default -> ResultCodeEnum.AI_SEARCH_UNAVAILABLE;
            };
            var body = ResultContext.fail(code, locale);
            log.warn("AI HTTP rejected, method={}, path={}, status={}, code={}, reason={}",
                    request.getRequest().getMethod(), request.getRequest().getPath().value(), status.value(), code.getCode(), search.code());
            return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
        }
        String path = request.getRequest().getPath().value();
        if (path.endsWith("/getInvocationStatus") && (exception instanceof DataAccessResourceFailureException
                || exception instanceof CannotCreateTransactionException)) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
            code = ResultCodeEnum.SYSTEM_EXCEPTION;
        } else if (exception instanceof java.util.concurrent.TimeoutException
                || exception instanceof AsyncRequestTimeoutException) {
            status = HttpStatus.GATEWAY_TIMEOUT;
            code = ResultCodeEnum.AI_DEADLINE_EXCEEDED;
        } else if (exception instanceof AuthenticationException) {
            status = HttpStatus.UNAUTHORIZED;
            code = ResultCodeEnum.FAIL;
        } else if (exception instanceof AccessDeniedException) {
            status = HttpStatus.FORBIDDEN;
            code = ResultCodeEnum.FAIL;
        } else if (exception instanceof MethodArgumentNotValidException || exception instanceof HttpMessageNotReadableException
                || exception instanceof org.springframework.web.server.ServerWebInputException || exception instanceof IllegalArgumentException) {
            status = HttpStatus.BAD_REQUEST;
            code = ResultCodeEnum.FAIL;
        } else if (exception instanceof PlatformException platform) {
            code = ResultCodeEnum.FAIL;
            status = platform.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                    ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.FORBIDDEN;
        } else if (exception instanceof AdmissionException admission) {
            code = admission.getResultCode();
            status = switch (code) {
                case AI_CONVERSATION_NOT_FOUND, AI_TURN_NOT_FOUND, AI_NOT_FOUND, AI_BUDGET_NOT_AVAILABLE,
                     AI_ACTION_NOT_FOUND ->
                        HttpStatus.NOT_FOUND;
                case AI_PIN_LIMIT_REACHED, AI_VERSION_CONFLICT, AI_IDEMPOTENCY_CONFLICT, AI_CONVERSATION_BUSY,
                     AI_RESULT_NOT_AVAILABLE -> HttpStatus.CONFLICT;
                case AI_CONVERSATION_CONFIGURATION_NOT_SUPPORTED -> HttpStatus.CONFLICT;
                case AI_CURSOR_EXPIRED, AI_ARTICLE_TRIAL_EXPIRED -> HttpStatus.GONE;
                case AI_ARTICLE_TRIAL_RATE_LIMIT -> HttpStatus.TOO_MANY_REQUESTS;
                case AI_DEADLINE_EXCEEDED -> HttpStatus.GATEWAY_TIMEOUT;
                case AI_ARTICLE_INDEX_NOT_READY, AI_ARTICLE_RETRIEVAL_FAILED -> HttpStatus.SERVICE_UNAVAILABLE;
                default -> HttpStatus.BAD_REQUEST;
            };
        }
        boolean paged = path.endsWith("/listConversations") || path.endsWith("/queryTurnsOfConversation");
        IResult body = paged ? (code == null ? PageView.exception(exception, locale) : PageView.fail(code, locale))
                : (code == null ? ResultContext.exception(exception, locale) : ResultContext.fail(code, locale));
        if (status == HttpStatus.INTERNAL_SERVER_ERROR) {
            var root = NestedExceptionUtils.getMostSpecificCause(exception);
            var sql = root instanceof R2dbcException failure ? failure : null;
            // 保留类型与 cause/堆栈；异常消息可能含 SQL 参数或正文，不直接交给日志框架。
            log.error("AI HTTP failure, method={}, path={}, status={}, context={}, type={}, rootType={}, sqlState={}, vendorCode={}",
                    request.getRequest().getMethod(), path, status.value(), request.getAttribute(ConversationRequestDiagnostics.ATTRIBUTE),
                    exception.getClass().getName(), root.getClass().getName(), sql == null ? null : sql.getSqlState(),
                    sql == null ? null : sql.getErrorCode(), SafeExceptionDiagnostics.forLogging(exception));
        } else {
            // 可预期拒绝保留标识／分页诊断，不写请求正文、异常原文或认证头。
            log.warn("AI HTTP rejected, method={}, path={}, status={}, code={}, context={}, type={}",
                    request.getRequest().getMethod(), path, status.value(), code.getCode(), request.getAttribute(ConversationRequestDiagnostics.ATTRIBUTE), exception.getClass().getName());
        }
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
