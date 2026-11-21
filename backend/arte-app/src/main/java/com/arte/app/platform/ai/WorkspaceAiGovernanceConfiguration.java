package com.arte.app.platform.ai;

import com.arte.ainew.infrastructure.http.GenerationException;
import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.pojo.control.AiEntitlement;
import com.arte.ainew.pojo.model.ModelAccessCandidate;
import com.arte.ainew.spi.model.ModelAclAccess;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.List;
import java.util.Map;

/**
 * 装配 DATABASE 模式下的空间 AI 治理和模型出口策略。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/03 15:30 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public class WorkspaceAiGovernanceConfiguration {

    @Bean
    @ConditionalOnBean(R2dbcAiAdmissionPreparation.class)
    @ConditionalOnMissingBean(ModelAclAccess.class)
    ModelAclAccess reactiveModelAclAccess(ObjectProvider<R2dbcModelDispatchEligibility> eligibility) {
        return new ModelAclAccess() {
            @Override
            public Mono<Decision> check(ExecutionContext context, AiEntitlement.Source source, List<ModelAccessCandidate> candidates) {
                return Mono.defer(() -> {
                    if (source != AiEntitlement.Source.DATABASE) return Mono.error(unavailable());
                    var current = eligibility.getIfAvailable();
                    return current == null ? Mono.just(new Decision(true, Map.of())) : current.checkCandidates(context, List.copyOf(candidates));
                });
            }

            @Override
            public Decision checkCurrent(ExecutionContext context, AiEntitlement.Source source, List<ModelAccessCandidate> candidates) {
                throw unavailable();
            }

            private PlatformException unavailable() {
                return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "model-execution");
            }
        };
    }

    @Bean("newAiModelEgressPolicy")
    HttpEgressPolicy modelEgressPolicy(DatabaseClient database, PlatformJson json) {
        return new HttpEgressPolicy(
                () -> { throw GenerationException.transientBeforeSend("EGRESS_POLICY_UNAVAILABLE"); },
                () -> { throw GenerationException.transientBeforeSend("EGRESS_POLICY_UNAVAILABLE"); },
                () -> R2dbcModelDispatchEligibility.egress(database, json, false)
                        .map(policy -> new HttpEgressPolicy.Snapshot(policy.version(), policy.origins().stream().map(URI::create).toList()))
                        .onErrorMap(failure -> GenerationException.transientBeforeSend("EGRESS_POLICY_UNAVAILABLE")));
    }
}
