package com.arte.ainew.application.entry;

import com.arte.ainew.api.conversation.ConversationService;
import com.arte.ainew.api.entry.ExecutionReceiptService;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.spi.persistence.ExecutionStore;
import com.arte.core.enums.ResultCodeEnum;
import reactor.core.publisher.Mono;

import java.util.Objects;

/**
 * 只读应用入口复用当前执行和会话资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class DefaultExecutionReceiptService implements ExecutionReceiptService {

    private final AdmissionAuthorization authorization;
    private final ConversationService conversations;
    private final ExecutionStore executions;

    public DefaultExecutionReceiptService(AdmissionAuthorization authorization, ConversationService conversations, ExecutionStore executions) {
        this.authorization = authorization;
        this.conversations = conversations;
        this.executions = executions;
    }

    @Override
    public Mono<AcceptedExecution> find(Query query, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(current ->
                executions.findAccepted(ExecutionOwners.from(current), query.capability().id(), query.operationKey())
                        .filter(record -> record.request().capability().equals(query.capability())
                                && record.request().input() instanceof GenerationRequest input
                                && Objects.equals(input.action(), query.action())
                                && Objects.equals(record.conversation() == null ? null : record.conversation().conversationId(), query.conversationId()))
                        .flatMap(record -> {
                            Mono<Void> visible = query.conversationId() == null ? Mono.empty()
                                    : conversations.find(query.conversationId(), current).then();
                            return visible.then(authorization.readInvocation(record, current)).map(allowed -> {
                                if (!allowed.requestDigest().equals(query.requestDigest())) {
                                    throw new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT);
                                }
                                return new AcceptedExecution(allowed.request().context().executionId(), AcceptedExecution.Kind.INVOCATION, allowed.acceptedAt());
                            });
                        }));
    }
}
