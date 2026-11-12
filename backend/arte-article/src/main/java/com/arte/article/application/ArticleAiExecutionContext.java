package com.arte.article.application;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.context.ExecutionContextFactory;
import com.arte.ainew.context.ExecutionContextRequest;
import com.arte.article.contract.ArticleWriting.Target;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.function.Function;

/**
 * 从文章实际归属准备 ainew 当前身份、控制配置及场景所需权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class ArticleAiExecutionContext {

    public enum Operation {
        ACTION(Set.of(AdmissionAuthorization.INVOKE)),
        AUTOMATION(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ)),
        CHAT(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ)),
        ACTION_RECEIPT(Set.of(AdmissionAuthorization.READ)),
        CHAT_RECEIPT(Set.of(AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ));

        private final Set<String> scopes;

        Operation(Set<String> scopes) {
            this.scopes = scopes;
        }
    }

    private final ExecutionContextFactory factory;

    public ArticleAiExecutionContext(ExecutionContextFactory factory) {
        this.factory = factory;
    }

    /**
     * actual 来自经授权的文章服务读取。authentication 在可信入口捕获。
     */
    public <T> Mono<T> prepare(Authentication authentication, Target actual, Operation operation, Duration timeout,
                               String budgetRef, String releaseRef, String operationKey, Function<ExecutionContext, Mono<T>> work) {
        return prepare(authentication, actual, operation, timeout, budgetRef, releaseRef, operationKey, null, work);
    }

    public <T> Mono<T> prepare(Authentication authentication, Target actual, Operation operation, Duration timeout,
                               String budgetRef, String releaseRef, String operationKey, Instant deadline,
                               Function<ExecutionContext, Mono<T>> work) {
        ExecutionContextRequest request = new ExecutionContextRequest(actual.scope().tenantId(), actual.scope().workspaceId(),
                operation.scopes, timeout, null, budgetRef, releaseRef, operationKey);
        return switch (operation) {
            case ACTION, CHAT, AUTOMATION -> factory.prepare(authentication, request, deadline, work);
            case ACTION_RECEIPT, CHAT_RECEIPT -> factory.read(authentication, request, false, work);
        };
    }
}
