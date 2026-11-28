package com.arte.ai.application.execution;

import com.arte.ai.api.execution.ExecutionControl;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.pojo.execution.ControlReceipt;
import com.arte.ai.pojo.execution.ExecutionControlRequest;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.core.enums.ResultCodeEnum;
import reactor.core.publisher.Mono;

/**
 * 当前权限下读取 Invocation 权威；控制委托协调器，未启用的控制明确拒绝。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 16:14 ✾
 */
public final class DefaultExecutionControl implements ExecutionControl {

    private final AdmissionAuthorization admissionAuthorization;
    private final ExecutionLookupStore executionStore;
    private final InvocationCoordinator invocationCoordinator;

    public DefaultExecutionControl(AdmissionAuthorization admissionAuthorization, ExecutionLookupStore executionStore, InvocationCoordinator invocationCoordinator) {
        this.admissionAuthorization = admissionAuthorization;
        this.executionStore = executionStore;
        this.invocationCoordinator = invocationCoordinator;
    }

    @Override
    public Mono<Invocation> status(String invocationId, ExecutionContext context) {
        return admissionAuthorization.require(context, AdmissionAuthorization.READ)
                .flatMap(current -> executionStore.find(ExecutionOwners.from(current), invocationId)
                        .flatMap(invocation -> admissionAuthorization.readInvocation(invocation, current)))
                .switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    @Override
    public Mono<ControlReceipt> request(ExecutionControlRequest request, ExecutionContext context) {
        return invocationCoordinator.control(request, context);
    }
}
