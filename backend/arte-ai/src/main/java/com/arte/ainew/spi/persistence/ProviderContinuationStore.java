package com.arte.ainew.spi.persistence;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ModelRouteKey;
import com.arte.ainew.pojo.execution.ExecutionCommands.Guard;
import com.arte.ainew.pojo.execution.GatewayCall;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.generation.GenerationRequest;
import com.arte.ainew.pojo.generation.ProviderContinuationMaterial;
import com.arte.ainew.pojo.generation.ProviderContinuationRef;
import com.arte.ainew.pojo.tool.ToolChatRunSnapshot;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 模型步骤的专用续传存储。调用方先核验当前授权，读取另外复核耐久来源和请求范围。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 17:13 ✾
 */
public interface ProviderContinuationStore {

    record Scope(ExecutionOwner owner, String runId, String invocationId, String attemptId, String workerId,
                 long fencingToken,
                 DefinitionRef binding, DefinitionRef capability,
                 DefinitionRef connection, ModelRouteKey route, String bindingDigest, String connectionDigest) {
        public static Scope from(GatewayCall<GenerationRequest> call, ConnectionDefinition connection) {
            var context = call.runtime().execution();
            if (context.parentExecutionId() == null || !context.parentExecutionId().equals(call.request().context().parentExecutionId())
                    || !call.binding().connection().equals(connection.definition())) {
                throw new IllegalArgumentException("Continuation requires a matching Run model call");
            }
            return new Scope(ExecutionOwners.from(context), context.parentExecutionId(), context.executionId(),
                    call.attempt().attemptId(), call.attempt().workerId(), call.attempt().fencingToken(),
                    call.binding().definition(), call.binding().capability().definition(), connection.definition(),
                    ModelRouteKey.forConnection(connection, call.binding().capability().kind()), CanonicalJson.digest(call.binding()),
                    CanonicalJson.digest(connection));
        }

        public static Scope forVerification(ToolChatRunSnapshot run, ConnectionDefinition connection) {
            var binding = run.model();
            if (!binding.connection().equals(connection.definition())) {
                throw new IllegalArgumentException("Continuation requires the fixed Run connection");
            }
            return new Scope(run.tools().owner(), run.context().executionId(), null, null, null, 0,
                    binding.definition(), binding.capability().definition(), connection.definition(),
                    ModelRouteKey.forConnection(connection, binding.capability().kind()), CanonicalJson.digest(binding),
                    CanonicalJson.digest(connection));
        }
    }

    Mono<StoreOutcome<ProviderContinuationRef>> save(Guard guard, Scope source, ProviderContinuationMaterial material);

    Mono<List<ProviderContinuationMaterial>> load(Scope target, List<ProviderContinuationRef> references);

    /**
     * 只核验耐久轮次及其原消息摘要，审批与工具派发路径不接触明文。
     */
    default Mono<Void> verify(ToolChatRunSnapshot run, ConnectionDefinition connection,
                              List<ProviderContinuationRef> references, List<String> messageDigests) {
        return Mono.error(new UnsupportedOperationException("Run continuation verification is unavailable"));
    }
}
