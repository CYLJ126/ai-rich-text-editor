package com.arte.app.platform.ai;

import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.entry.ActionPresetDefinition;
import com.arte.ainew.api.entry.PreparedActionService;
import com.arte.ainew.api.entry.WritingActionDefinition;
import com.arte.ainew.api.entry.WritingActionRegistration;
import com.arte.ainew.api.execution.BudgetService;
import com.arte.ainew.api.execution.ExecutionControl;
import com.arte.ainew.api.execution.InvocationCoordinator;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.entry.ActionConfigurationService;
import com.arte.ainew.application.entry.DefaultPreparedActionService;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.spi.auth.ActionConfigurationAccess;
import com.arte.ainew.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ainew.spi.control.AiExecutionPolicyProvider;
import com.arte.ainew.spi.control.PublishedAiCatalog;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.spi.persistence.ContextSnapshotReader;
import com.arte.ainew.spi.persistence.ExecutionLookupStore;
import com.arte.ainew.spi.persistence.GenerationAdmissionStore;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import com.arte.ainew.api.entry.ActionTemplateSample;
import com.arte.ainew.application.entry.ActionTemplateSamples;

import java.time.Clock;
import java.util.List;

import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_AI_USE;

/**
 * 基于既有平台身份和空间 AI 授权装配个人任务配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-action.enabled"}, havingValue = "true")
public class PlatformActionConfiguration {

    @Bean
    ActionTemplateSamples actionTemplateSamples(ObjectProvider<ActionTemplateSample> samples) {
        return new ActionTemplateSamples(samples.orderedStream().toList());
    }

    @Bean
    ActionConfigurationService actionConfigurationService(ObjectProvider<ActionPresetDefinition> definitions,
                                                          ObjectProvider<WritingActionRegistration> registrations,
                                                          R2dbcActionConfigurationStore store, PublicTransactionRunner transactions) {
        var presets = java.util.stream.Stream.concat(definitions.orderedStream(),
                registrations.orderedStream().map(WritingActionRegistration::preset)).toList();
        return new ActionConfigurationService(presets, store, transactions);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-execution", name = "enabled", havingValue = "true")
    PreparedActionService preparedActionService(ObjectProvider<WritingActionDefinition> definitions,
                                                ObjectProvider<WritingActionRegistration> registrations, ActionConfigurationService configurations,
                                                AdmissionAuthorization authorization,
                                                BindingManager bindings, AiExecutionPolicyProvider policies, NewAiProperties properties,
                                                PublishedAiCatalog catalog, @Qualifier("newAiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress,
                                                ObjectProvider<ModelGateway> gateway, BudgetService budgets,
                                                AiAdmissionAuthorizationGuard guard, InvocationCoordinator coordinator, ExecutionControl control,
                                                ExecutionResultStore results,
                                                @Qualifier("newAiPersistenceScheduler") Scheduler scheduler, @Qualifier("newAiClock") Clock clock,
                                                ExecutionLookupStore lookups, ContextSnapshotReader reader, GenerationAdmissionStore admissions,
                                                R2dbcPreparedActionTicketStore tickets) {
        var actions = java.util.stream.Stream.concat(definitions.orderedStream(),
                registrations.orderedStream().map(WritingActionRegistration::action)).toList();
        return new DefaultPreparedActionService(actions, configurations, authorization, bindings, policies, properties.limits(), catalog,
                egress.getIfAvailable(), gateway.getIfAvailable(), budgets, guard, coordinator, control, lookups, results, reader,
                admissions, tickets, scheduler, clock);
    }

    @Bean
    ActionConfigurationAccess actionConfigurationAccess(R2dbcRbacIdentityService identities, DatabaseClient database,
                                                        PublicTransactionRunner transactions, PlatformJson json,
                                                        @Qualifier("newAiClock") Clock clock) {
        var workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        return authentication -> {
            if (authentication == null || !authentication.isAuthenticated()
                    || !(authentication.getPrincipal() instanceof JwtUserDto(UserOnlineInfo online))) {
                throw new AuthenticationCredentialsNotFoundException("Authenticated account required");
            }
            var copy = new UserOnlineInfo().setId(online.getId()).setUserName(online.getUserName()).setAccountCreatedAt(online.getAccountCreatedAt());
            var login = UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(copy), null, List.of());
            return new ActionConfigurationAccess.Session() {
                @Override
                public Mono<ExecutionOwner> requireInReactiveTransaction(Scope scope) {
                    return identities.requireCurrentActor(login).flatMap(current -> {
                        var principal = current.actor().principal();
                        return workspaces.currentSnapshot(principal, scope).map(snapshot -> {
                            var decision = DefaultRolePermissions.workspace(WORKSPACE_AI_USE, snapshot);
                            if (decision != AccessReasonEnum.ALLOWED) {
                                var code = switch (decision) {
                                    case POLICY_DENIED -> PlatformErrorCodeEnum.POLICY_DENIED;
                                    case LIFECYCLE_DENIED -> PlatformErrorCodeEnum.SPACE_READ_ONLY;
                                    default -> PlatformErrorCodeEnum.ACCESS_DENIED;
                                };
                                throw new PlatformException(code, "ai-action-configuration");
                            }
                            return new ExecutionOwner(scope.tenantId(), scope.workspaceId(), principal.subjectId());
                        });
                    });
                }
            };
        };
    }
}
