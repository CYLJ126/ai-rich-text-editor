package com.arte.app.platform.persistence;

import com.arte.app.platform.ai.DatabaseAiControlService;
import com.arte.app.platform.ai.R2dbcAiConfigurationService;
import com.arte.app.platform.ai.R2dbcWorkspaceAiGovernance;
import com.arte.app.platform.ai.WorkspaceAiGovernanceService;
import com.arte.app.platform.identity.RbacIdentityProvider;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.app.web.controller.platform.WorkspaceAiConfigurationController;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.pojo.platform.TrustedActor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.util.List;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 将 R2DBC 测试夹具接到现行控制器，保留请求绑定和权限回归。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 05:50 ✾
 */
final class WorkspaceAiHttpFixture {

    private WorkspaceAiHttpFixture() {
    }

    static WorkspaceAiConfigurationController controller(DatabaseAiControlService service, RbacIdentityProvider identities,
                                                         PlatformPersistenceExecutor executor, WorkspaceAiGovernanceService governance) {
        var actor = new ActorExecutor(identities, executor);
        var configuration = mock(R2dbcAiConfigurationService.class);
        when(configuration.capabilities(any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), service::configurationCapabilities));
        when(configuration.catalog(any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), ignored -> service.catalog()));
        when(configuration.initializeCatalog(any(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> service.initializeCatalog(current, call.getArgument(1))));
        when(configuration.connections(any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> Tuples.of(service.connectionCatalog(current), service.allowedConnectionOrigins())));
        when(configuration.connectionOrigins()).thenAnswer(call -> executor.read(service::allowedConnectionOrigins));
        when(configuration.generationRoutes()).thenAnswer(call -> service.generationRoutes());
        when(configuration.publishConnection(any(), any(), anyLong(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> service.publishConnection(current, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3))));
        when(configuration.setConnectionVersionEnabled(any(), any(), anyLong(), any(), anyBoolean())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> service.setConnectionVersionEnabled(current, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        when(configuration.egress(any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), service::getEgressPolicy));
        when(configuration.updateEgress(any(), any(), anyLong(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> service.updateEgressPolicy(current, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3))));
        when(configuration.publishModelPlan(any(), any(), anyLong(), any(), anyBoolean())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> service.publishModelPlan(current, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        when(configuration.setModelPlanEnabled(any(), any(), anyLong(), any(), anyBoolean())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> service.setModelPlanEnabled(current, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3), call.getArgument(4))));
        when(configuration.updateDefaultAiPolicy(any(), any(), anyLong(), anyBoolean(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> service.updateDefaultAiPolicy(current, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3), call.getArgument(4))));

        var workspace = mock(R2dbcWorkspaceAiGovernance.class);
        when(workspace.updateConfiguration(any(), any(), any(), anyLong(), anyLong(), anyBoolean(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> governance.update(current, call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5), call.getArgument(6))));
        when(workspace.budgetRules(any(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> governance.getRules(current, call.getArgument(1))));
        when(workspace.rateOptions(any(), any(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> governance.rateOptions(current, call.getArgument(1), call.getArgument(2))));
        when(workspace.policyConnectionOptions(any(), any(), any())).thenAnswer(call ->
                actor.execute(call.getArgument(0), current -> governance.policyConnectionOptions(current, call.getArgument(1), call.getArgument(2))));
        return new WorkspaceAiConfigurationController(configuration, workspace);
    }

    private record ActorExecutor(RbacIdentityProvider identities, PlatformPersistenceExecutor executor) {
        private <T> Mono<T> execute(Authentication authentication, Function<TrustedActor, T> work) {
            if (authentication == null || !authentication.isAuthenticated()
                    || !(authentication.getPrincipal() instanceof JwtUserDto(UserOnlineInfo online))) {
                return Mono.error(new PlatformException(PlatformErrorCodeEnum.UNAUTHENTICATED, "workspace-ai"));
            }
            var copy = new UserOnlineInfo().setId(online.getId()).setUserName(online.getUserName()).setAccountCreatedAt(online.getAccountCreatedAt());
            var snapshot = UsernamePasswordAuthenticationToken.authenticated(new JwtUserDto(copy), null, List.of());
            return executor.read(() -> work.apply(identities.actor(snapshot)));
        }
    }
}
