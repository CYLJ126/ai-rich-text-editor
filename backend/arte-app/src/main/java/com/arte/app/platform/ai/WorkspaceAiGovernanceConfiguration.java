package com.arte.app.platform.ai;

import com.arte.ainew.infrastructure.http.GenerationException;
import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.pojo.control.AiEntitlement;
import com.arte.ainew.pojo.model.ModelAccessCandidate;
import com.arte.ainew.spi.model.ModelAclAccess;
import com.arte.ainew.spi.model.ModelPublicationStore;
import com.arte.ainew.spi.model.ModelResourceStore;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.mapper.PlatformAiControlMapper;
import com.arte.core.api.access.AuthorizationService;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.*;
import com.arte.core.spi.workspace.PolicyStore;
import com.arte.core.spi.workspace.WorkspaceStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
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
    HttpEgressPolicy modelEgressPolicy(ObjectProvider<DatabaseAiControlService> controls, ObjectProvider<DatabaseClient> databases, PlatformJson json) {
        var database = databases.getIfAvailable();
        if (database != null) {
            return new HttpEgressPolicy(
                    () -> { throw GenerationException.transientBeforeSend("EGRESS_POLICY_UNAVAILABLE"); },
                    () -> { throw GenerationException.transientBeforeSend("EGRESS_POLICY_UNAVAILABLE"); },
                    () -> R2dbcModelDispatchEligibility.egress(database, json, false)
                            .map(policy -> new HttpEgressPolicy.Snapshot(policy.version(), policy.origins().stream().map(URI::create).toList()))
                            .onErrorMap(failure -> GenerationException.transientBeforeSend("EGRESS_POLICY_UNAVAILABLE")));
        }
        var control = controls.getObject();
        return new HttpEgressPolicy(() -> {
            try {
                return control.modelOrigins(false);
            } catch (RuntimeException failure) {
                throw GenerationException.transientBeforeSend("EGRESS_POLICY_UNAVAILABLE");
            }
        }, control::modelEgressRevision);
    }

    @Bean
    @ConditionalOnMissingBean(R2dbcWorkspaceAiGovernance.class)
    WorkspaceAiGovernanceService workspaceAiGovernanceService(PlatformAiControlMapper mapper, PlatformJson json,
                                                              @Qualifier("platformTransactionRunner") JdbcTransactionRunner tx, WorkspaceWriteGuard guards,
                                                              WorkspaceStore workspaces, PolicyStore policies, @Qualifier("platformAuthorizationService") AuthorizationService authorization,
                                                              ObjectProvider<DatabaseAiControlService> control, ObjectProvider<ModelPublicationStore> publications,
                                                              ObjectProvider<ModelResourceStore> resources, ObjectProvider<ModelPublicationRuntimeAdapter> runtime,
                                                              IdentityProvider identity, CommandReceiptStore receipts, JdbcOutboxStore outbox, AuditSink audit,
                                                              PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        return new WorkspaceAiGovernanceService(mapper, json, tx, guards, workspaces, policies, authorization, control, publications,
                resources, runtime, identity, receipts, outbox, audit, ids, clock);
    }
}
