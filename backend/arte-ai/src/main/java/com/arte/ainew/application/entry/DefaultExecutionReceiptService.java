package com.arte.ainew.application.entry;

import com.arte.ainew.api.conversation.ConversationService;
import com.arte.ainew.api.entry.ExecutionReceiptService;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.spi.persistence.ExecutionStore;
import com.arte.ainew.spi.persistence.GenerationAdmissionStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.Objects;
import java.util.function.BiFunction;

/**
 * 只读应用入口复用当前执行和会话资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public final class DefaultExecutionReceiptService implements ExecutionReceiptService {

    private final AdmissionAuthorization authorization;
    private final ConversationService conversations;
    private final BiFunction<ExecutionOwner, Query, Mono<Invocation>> accepted;

    public DefaultExecutionReceiptService(AdmissionAuthorization authorization, ConversationService conversations, ExecutionStore executions) {
        this(authorization, conversations, (owner, query) -> executions.findAccepted(owner, query.capability().id(), query.operationKey()));
    }

    public DefaultExecutionReceiptService(AdmissionAuthorization authorization, ConversationService conversations, GenerationAdmissionStore admissions) {
        this(authorization, conversations, (owner, query) -> admissions.findAccepted(owner, query.capability().id(), query.operationKey()));
    }

    private DefaultExecutionReceiptService(AdmissionAuthorization authorization, ConversationService conversations,
                                           BiFunction<ExecutionOwner, Query, Mono<Invocation>> accepted) {
        this.authorization = authorization;
        this.conversations = conversations;
        this.accepted = accepted;
    }

    @Override
    public Mono<AcceptedExecution> find(Query query, ExecutionContext context) {
        return authorization.require(context, AdmissionAuthorization.READ).flatMap(current ->
                accepted.apply(ExecutionOwners.from(current), query)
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
