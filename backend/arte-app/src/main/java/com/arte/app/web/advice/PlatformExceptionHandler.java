package com.arte.app.web.advice;

import com.arte.app.api.rbac.PasswordChangeUnavailable;
import com.arte.app.web.controller.platform.*;
import com.arte.app.web.controller.rbac.PasswordChangeController;
import com.arte.app.web.platform.PlatformHttpContext;
import com.arte.core.diagnostics.SafeExceptionDiagnostics;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.IResult;
import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import org.springframework.web.server.ServerWebExchange;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;

/**
 * 公共空间接口同步／异步错误处理
 * <p>
 * 保留分页结构，不影响旧 Controller。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 18:42 ✾
 */
@RestControllerAdvice(assignableTypes = {WorkspaceController.class, WorkspaceLifecycleController.class, TenantDirectoryController.class, WorkspaceAccessController.class, MembershipGovernanceController.class,
        WorkspaceAiConfigurationController.class, ResourceAccessController.class, ResourceTagController.class, ModelResourceController.class,
        ModelDraftController.class, ModelPublicationController.class, ReviewedModelPlanController.class, ModelSharingController.class,
        ModelUsagePreparationController.class, AssistantManagementController.class, AssistantTrialController.class, PasswordChangeController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class PlatformExceptionHandler {

    public record ErrorDetails(String traceId, boolean retryableWithSameKey) {
    }

    public record PasswordChangeErrorDetails(String traceId, boolean retryableWithSameKey, String commitStatus) {
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<IResult> handle(Exception exception, ServerWebExchange request, Locale locale) {
        if ((request.getRequest().getPath().value().endsWith("/trialAssistantDraft") || request.getRequest().getPath().value().endsWith("/getInvocationAssistant")
                || request.getRequest().getPath().value().endsWith("/listAssistantTrials") || request.getRequest().getPath().value().endsWith("/getConversationAssistant"))
                && (exception instanceof com.arte.ai.application.support.AdmissionException
                || exception instanceof com.arte.ai.application.execution.DispatchSchedulingException
                || exception instanceof java.util.concurrent.TimeoutException
                || exception instanceof org.springframework.web.context.request.async.AsyncRequestTimeoutException)) {
            return com.arte.ai.web.ConversationExceptionHandler.handleAiFailure(exception, request, locale);
        }
        PlatformErrorCodeEnum error = errorCode(exception);
        HttpStatus status = error == null ? HttpStatus.INTERNAL_SERVER_ERROR : status(error);
        String traceId = exception instanceof PlatformException platform
                ? platform.getTraceId() : PlatformHttpContext.traceId(request);
        String code = error == null ? "PLATFORM_INTERNAL_ERROR" : "PLATFORM_" + error.name();
        String description = error == null ? ResultCodeEnum.EXCEPTION.getDesc(locale) : error.getDescription();
        IResult body;
        if (request.getRequest().getPath().value().endsWith("/listAccessibleWorkspaces")) {
            body = PageView.fail(ResultCodeEnum.FAIL, description, locale).setCode(code);
        } else if (request.getRequest().getPath().pathWithinApplication().value().equals("/auth/changePassword")) {
            String commitStatus = exception instanceof PasswordChangeUnavailable unavailable ? unavailable.commitStatus() : null;
            body = ResultContext.<PasswordChangeErrorDetails>fail(ResultCodeEnum.FAIL, description, locale).setCode(code)
                    .setData(new PasswordChangeErrorDetails(traceId, false, commitStatus));
        } else {
            body = ResultContext.<ErrorDetails>fail(ResultCodeEnum.FAIL, description, locale).setCode(code)
                    .setData(new ErrorDetails(traceId, error == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        if (status.is5xxServerError()) {
            log.error("Platform HTTP failure, method={}, path={}, status={}, code={}, traceId={}, type={}",
                    request.getRequest().getMethod(), request.getRequest().getPath().value(), status.value(), code, traceId,
                    exception.getClass().getName(), SafeExceptionDiagnostics.forLogging(exception));
        } else {
            // 可预期拒绝不打印正文、异常消息或认证信息。
            log.warn("Platform HTTP rejected, method={}, path={}, status={}, code={}, traceId={}, type={}",
                    request.getRequest().getMethod(), request.getRequest().getPath().value(), status.value(), code, traceId, exception.getClass().getName());
        }
        return ResponseEntity.status(status).header("X-Trace-Id", traceId).body(body);
    }

    private static PlatformErrorCodeEnum errorCode(Exception exception) {
        if (exception instanceof PlatformException platform) return platform.getCode();
        if (exception instanceof PasswordChangeUnavailable) return PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
        if (exception instanceof AuthenticationException) return PlatformErrorCodeEnum.UNAUTHENTICATED;
        if (exception instanceof AccessDeniedException) return PlatformErrorCodeEnum.ACCESS_DENIED;
        if (exception instanceof MethodArgumentNotValidException || exception instanceof HttpMessageNotReadableException
                || exception instanceof org.springframework.web.server.ServerWebInputException || exception instanceof ConstraintViolationException
                || exception instanceof HandlerMethodValidationException || exception instanceof MethodArgumentTypeMismatchException
                || exception instanceof IllegalArgumentException || exception instanceof ArithmeticException) {
            return PlatformErrorCodeEnum.INVALID_ARGUMENT;
        }
        if (exception instanceof DataAccessException || exception instanceof RejectedExecutionException)
            return PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE;
        return null;
    }

    private static HttpStatus status(PlatformErrorCodeEnum code) {
        return switch (code) {
            case INVALID_ARGUMENT, UNKNOWN_ACTION -> HttpStatus.BAD_REQUEST;
            case UNAUTHENTICATED -> HttpStatus.UNAUTHORIZED;
            case ACCESS_DENIED, POLICY_DENIED -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CURSOR_EXPIRED -> HttpStatus.GONE;
            case VERSION_CONFLICT, MEMBER_ROLE_CONFLICT, OWNER_TRANSFER_REQUIRED, IDEMPOTENCY_CONFLICT,
                 SPACE_READ_ONLY, SPACE_CLOSING, CAPABILITY_NOT_ENABLED, IDENTITY_CONFLICT, TENANT_INACTIVE,
                 INVITATION_PENDING, ALREADY_MEMBER, TAG_NAME_CONFLICT, TAG_HAS_ACTIVE_CHILDREN, TAG_ARCHIVED ->
                    HttpStatus.CONFLICT;
            case TAG_INVALID_PARENT -> HttpStatus.BAD_REQUEST;
            case AUTHORITY_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }
}
