package com.arte.ainew.web;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.web.request.ConversationRequests;
import org.springframework.security.core.Authentication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Set;

/**
 * 从 HTTP 入口接收 Authentication，创建会话操作所需的执行上下文。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/7 15:38 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class ConversationHttpContext {

    private final NewAiHttpContext httpContext;
    private final NewAiProperties properties;

    public ConversationHttpContext(NewAiHttpContext httpContext, NewAiProperties properties) {
        this.httpContext = httpContext;
        this.properties = properties;
    }

    public <T> Mono<T> read(Authentication authentication, ConversationRequests.Scope scope, java.util.function.Function<ExecutionContext, Mono<T>> work) {
        var timeout = Duration.ofSeconds(30).compareTo(properties.limits().maximumTimeout()) <= 0
                ? Duration.ofSeconds(30) : properties.limits().maximumTimeout();
        return httpContext.read(authentication, scope, Set.of(AdmissionAuthorization.CONVERSATION), timeout, false, work);
    }

    public Mono<ExecutionContext> create(Authentication authentication, ConversationRequests.Scope scope, String idempotencyKey) {
        var timeout = Duration.ofSeconds(30).compareTo(properties.limits().maximumTimeout()) <= 0
                ? Duration.ofSeconds(30) : properties.limits().maximumTimeout();
        return httpContext.create(authentication, scope, Set.of(AdmissionAuthorization.CONVERSATION), timeout, null, idempotencyKey);
    }
}
