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
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore;
import com.arte.ainew.persistence.jdbc.JdbcPreparedActionStore;
import com.arte.ainew.spi.auth.ActionConfigurationAccess;
import com.arte.ainew.spi.auth.AiAdmissionAuthorizationGuard;
import com.arte.ainew.spi.control.AiExecutionPolicyProvider;
import com.arte.ainew.spi.control.PublishedAiCatalog;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.spi.persistence.ContextSnapshotStore;
import com.arte.ainew.spi.persistence.ContextSnapshotReader;
import com.arte.ainew.spi.persistence.ExecutionLookupStore;
import com.arte.ainew.spi.persistence.GenerationAdmissionStore;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ExecutionResultStore;
import com.arte.ainew.spi.persistence.ExecutionStore;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.application.access.DefaultAuthorizationService;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.scheduler.Scheduler;
import com.arte.ainew.api.entry.ActionTemplateSample;
import com.arte.ainew.application.entry.ActionTemplateSamples;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.List;
import java.util.function.Function;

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
                                                          @Qualifier("appDataSource") DataSource source,
                                                          @Qualifier("platformTransactionRunner") JdbcTransactionRunner transactions,
                                                          @Qualifier("newAiPersistenceScheduler") Scheduler scheduler,
                                                          NewAiProperties properties, ObjectProvider<R2dbcActionConfigurationStore> reactiveStore) {
        if (!"appDataSource".equals(properties.dataSourceBean()))
            throw new IllegalStateException("Action configuration requires appDataSource");
        var presets = java.util.stream.Stream.concat(definitions.orderedStream(),
                registrations.orderedStream().map(WritingActionRegistration::preset)).toList();
        var configuration = new ActionConfigurationService(presets, new JdbcActionConfigurationStore(source), transactions, scheduler);
        var reactive = reactiveStore.getIfAvailable();
        return reactive == null ? configuration : configuration.reactiveLock(reactive::lock);
    }

    @Bean
    @ConditionalOnProperty(prefix = "arte.ai-new-execution", name = "enabled", havingValue = "true")
    PreparedActionService preparedActionService(ObjectProvider<WritingActionDefinition> definitions,
                                                ObjectProvider<WritingActionRegistration> registrations, ActionConfigurationService configurations,
                                                @Qualifier("appDataSource") ObjectProvider<DataSource> source, AdmissionAuthorization authorization,
                                                BindingManager bindings, AiExecutionPolicyProvider policies, NewAiProperties properties,
                                                PublishedAiCatalog catalog, @Qualifier("newAiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> egress,
                                                ObjectProvider<ModelGateway> gateway, BudgetService budgets,
                                                AiAdmissionAuthorizationGuard guard, InvocationCoordinator coordinator, ExecutionControl control,
                                                ObjectProvider<ExecutionStore> executions, ExecutionRecordCodec codec, ExecutionResultStore results,
                                                ObjectProvider<ContextSnapshotStore> snapshots,
                                                @Qualifier("platformTransactionRunner") ObjectProvider<JdbcTransactionRunner> transactions,
                                                @Qualifier("newAiPersistenceScheduler") Scheduler scheduler, @Qualifier("newAiClock") Clock clock,
                                                ExecutionLookupStore lookups, ContextSnapshotReader reader, ObjectProvider<GenerationAdmissionStore> admissions,
                                                ObjectProvider<R2dbcPreparedActionTicketStore> reactiveTickets) {
        var actions = java.util.stream.Stream.concat(definitions.orderedStream(),
                registrations.orderedStream().map(WritingActionRegistration::action)).toList();
        var nativeTickets = reactiveTickets.getIfAvailable();
        if (nativeTickets != null) {
            return new DefaultPreparedActionService(actions, configurations, authorization, bindings, policies, properties.limits(), catalog,
                    egress.getIfAvailable(), gateway.getIfAvailable(), budgets, guard, coordinator, control, lookups, results, reader,
                    admissions.getObject(), nativeTickets, scheduler, clock);
        }
        return new DefaultPreparedActionService(actions, configurations, new JdbcPreparedActionStore(source.getObject(), codec),
                authorization, bindings, policies, properties.limits(), catalog, egress.getIfAvailable(), gateway.getIfAvailable(), budgets,
                guard, coordinator,
                control, executions.getObject(), results, snapshots.getObject(), transactions.getObject(), scheduler, clock);
    }

    @Bean
    ActionConfigurationAccess actionConfigurationAccess(RbacIdentityProvider identities, WorkspaceWriteGuard guard) {
        return authentication -> {
            if (authentication == null || !authentication.isAuthenticated()
                    || !(authentication.getPrincipal() instanceof JwtUserDto(UserOnlineInfo online))) {
                throw new AuthenticationCredentialsNotFoundException("Authenticated account required");
            }
            var copy = new UserOnlineInfo().setId(online.getId()).setUserName(online.getUserName()).setAccountCreatedAt(online.getAccountCreatedAt());
            var login = UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(copy), null, List.of());
            return new ActionConfigurationAccess.Session() {
                @Override
                public <T> T inCurrentTransaction(Scope scope, Function<ExecutionOwner, T> operation) {
                    var actor = identities.actor(login);
                    var request = DefaultAuthorizationService.workspaceRequest(scope, WORKSPACE_AI_USE, "ai-action-configuration");
                    return guard.inCurrentTransaction(actor, List.of(request), () -> {
                        if (!identities.actorCurrent(login).principal().equals(actor.principal()))
                            throw new AccessDeniedException("Account changed");
                        return operation.apply(new ExecutionOwner(scope.tenantId(), scope.workspaceId(), actor.principal().subjectId()));
                    });
                }
            };
        };
    }
}
