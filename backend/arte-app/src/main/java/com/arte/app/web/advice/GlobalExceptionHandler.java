package com.arte.app.web.advice;

import com.arte.core.exception.CommonException;
import com.arte.core.pojo.ResultContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.reactive.resource.NoResourceFoundException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;

/**
 * 全局异常处理：把未被 Controller 捕获的异常统一转换为 ResultContext 返回。
 *
 * <p>消息文案经 {@link com.arte.core.utils.ExceptionUtil#desensitize} 脱敏，
 * 并按当前请求语言（Accept-Language）翻译后返回前端。
 *
 * @author haiqingd
 * @since 2026/8/30
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 业务异常：预期内的业务分支失败，warn 级别记录
     */
    @ExceptionHandler(CommonException.class)
    public ResultContext<Void> handleCommonException(CommonException e, Locale locale) {
        log.warn("业务异常: {}", e.getMessage(), e);
        return ResultContext.exception(e, locale);
    }

    /**
     * 未匹配到控制器且静态资源不存在时，保留 HTTP 404。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Void> handleNoResourceFound() {
        return ResponseEntity.notFound().build();
    }

    /**
     * 兜底异常：未预期的系统错误，error 级别记录
     */
    @ExceptionHandler(Exception.class)
    public ResultContext<Void> handleException(Exception e, Locale locale) throws Exception {
        if (e instanceof org.springframework.security.core.AuthenticationException
                || e instanceof org.springframework.security.access.AccessDeniedException) throw e;
        if (e instanceof ResponseStatusException status && status.getStatusCode().equals(HttpStatus.NOT_FOUND)) {
            throw status;
        }
        log.error("系统异常: {}", e.getMessage(), e);
        return ResultContext.exception(e, locale);
    }
}
