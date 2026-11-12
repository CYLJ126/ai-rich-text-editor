package com.arte.ainew.api.entry;

import com.arte.ainew.common.execution.AcceptedExecution;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

import java.util.Objects;

/**
 * 按原操作键查询已受理事实，不创建执行或调整费用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 15:38 ✾
 */
public interface ExecutionReceiptService {

    record Query(DefinitionRef capability, DefinitionRef action, String conversationId, String operationKey,
                 String requestDigest) {
        public Query {
            Objects.requireNonNull(capability).requireType("capability");
            if (action != null) {
                action.requireType("action");
            }
            ContractChecks.optionalId(conversationId, "conversationId");
            ContractChecks.require((action != null) != (conversationId != null), "Exactly one receipt target is required");
            ContractChecks.id(operationKey, "operationKey");
            ContractChecks.digest(requestDigest, "requestDigest");
        }
    }

    /**
     * 当前主体、执行空间、关联对象及请求摘要均须一致。未受理或关联对象不符返回空。
     */
    Mono<AcceptedExecution> find(Query query, ExecutionContext context);
}
