package com.arte.app.platform.ai;

import com.arte.ainew.api.entry.ActionPresetDefinition;
import com.arte.ainew.application.entry.ActionConfigurationService;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore;
import com.arte.ainew.spi.auth.ActionConfigurationAccess;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.application.access.DefaultAuthorizationService;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.access.WorkspaceWriteGuard;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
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
    ActionConfigurationService actionConfigurationService(ObjectProvider<ActionPresetDefinition> definitions,
                                                          @Qualifier("appDataSource") DataSource source,
                                                          @Qualifier("platformTransactionRunner") PublicTransactionRunner transactions,
                                                          @Qualifier("newAiPersistenceScheduler") Scheduler scheduler,
                                                          NewAiProperties properties) {
        if (!"appDataSource".equals(properties.dataSourceBean()))
            throw new IllegalStateException("Action configuration requires appDataSource");
        return new ActionConfigurationService(definitions.orderedStream().toList(), new JdbcActionConfigurationStore(source), transactions, scheduler);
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
