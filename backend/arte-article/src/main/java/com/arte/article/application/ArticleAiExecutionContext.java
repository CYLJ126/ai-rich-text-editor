package com.arte.article.application;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.context.ExecutionContextRequest;
import com.arte.article.contract.ArticleWriting.Target;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.function.Function;

/**
 * 按文章所属空间准备 AI 操作的身份与权限。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class ArticleAiExecutionContext {

    /**
     * 文章 AI 操作及其所需的权限范围。
     */
    public enum Operation {
        // 发起单次写作动作
        ACTION(Set.of(AdmissionAuthorization.INVOKE)),
        PREPARED_ACTION_SUBMIT(Set.of(AdmissionAuthorization.INVOKE)),
        CANVAS_ACTION(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ)),
        CANVAS_RECOVERY(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ)),
        CANVAS_READ(Set.of(AdmissionAuthorization.READ)),
        // 取消需在独立边界重新核验写资格，不携带展示读取快照。
        CANVAS_CONTROL(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ)),
        // 登记或推进文章自动化任务
        AUTOMATION(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.READ)),
        // 发起或继续文章 AI 对话
        CHAT(Set.of(AdmissionAuthorization.INVOKE, AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ)),
        // 采纳已有结果时创建目标会话，无需取得模型调用权限。
        CHAT_COPY(Set.of(AdmissionAuthorization.CONVERSATION, AdmissionAuthorization.READ)),
        // 查询单次写作动作的原回执
        ACTION_RECEIPT(Set.of(AdmissionAuthorization.READ)),
        // 核对已准备的原操作，AI 受理回执按当前执行资格读取
        PREPARED_ACTION_RECEIPT(Set.of(AdmissionAuthorization.INVOKE)),
        // 查询文章对话的原回执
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
            case CANVAS_CONTROL, CHAT_COPY -> factory.create(authentication, request).flatMap(work).timeout(timeout);
            case ACTION, CANVAS_ACTION, CHAT, AUTOMATION -> factory.prepare(authentication, request, deadline, work);
            case PREPARED_ACTION_SUBMIT -> factory.create(authentication, request, deadline).flatMap(work).timeout(timeout);
            case ACTION_RECEIPT, CANVAS_READ, CANVAS_RECOVERY, CHAT_RECEIPT, PREPARED_ACTION_RECEIPT ->
                    factory.read(authentication, request, false, work);
        };
    }
}
