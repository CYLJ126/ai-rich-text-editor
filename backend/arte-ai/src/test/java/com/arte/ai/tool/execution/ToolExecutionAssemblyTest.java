package com.arte.ai.tool.execution;

import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.execution.DefaultInvocationCoordinator;
import com.arte.ai.application.execution.GenerationDispatcher;
import com.arte.ai.application.execution.InvocationDispatchWorker;
import com.arte.ai.application.tool.admission.ToolAdmissionService;
import com.arte.ai.application.tool.discovery.StaticToolDiscovery;
import com.arte.ai.application.tool.discovery.StaticToolRegistry;
import com.arte.ai.application.tool.execution.ToolDispatcher;
import com.arte.ai.config.*;
import com.arte.ai.spi.auth.ExecutionAuthorizationResolver;
import com.arte.ai.spi.auth.ToolAdmissionAccess;
import com.arte.ai.spi.auth.ToolExecutionAccess;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.gateway.ToolGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.AbstractDataSource;
import reactor.core.scheduler.Scheduler;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.arte.ai.tool.discovery.LocalToolFixtures.fixture;
import static org.junit.jupiter.api.Assertions.*;

/**
 * TOOL 可独立于模型定义／网关装配；启动不得 SQL、发现、授权或调用业务，缺资格不能发明默认授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 20:00 ✾
 */
public class ToolExecutionAssemblyTest {

    @Test
    public void explicitApprovalHostAssemblesWithoutStartupIoAndBindsScopedSubjects() {
        try (var context = base()) {
            ports(context, true, true);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("approval", Map.of(
                    "arte.ai-tool-approval.enabled", true,
                    "arte.ai-tool-approval.approvers[0].tenant-id", "tenant",
                    "arte.ai-tool-approval.approvers[0].workspace-id", "workspace",
                    "arte.ai-tool-approval.approvers[0].subject-ids[0]", "reviewer")));
            context.registerBean(com.arte.ai.spi.auth.ToolApprovalAccess.class, () -> new com.arte.ai.spi.auth.ToolApprovalAccess() {
                public reactor.core.publisher.Mono<PlanPermit> authorizePlan(com.arte.ai.pojo.tool.ToolExecutionSnapshot s,
                                                                             com.arte.ai.pojo.tool.ToolApproval.Plan p, com.arte.ai.common.execution.ExecutionContext c) {
                    throw new AssertionError("No startup approval plan authorization");
                }

                public reactor.core.publisher.Mono<Permit> authorize(com.arte.ai.pojo.tool.ToolApproval a,
                                                                     com.arte.ai.pojo.tool.ToolExecutionSnapshot s, com.arte.ai.common.execution.ExecutionContext c, boolean deciding) {
                    throw new AssertionError("No startup approval actor authorization");
                }
            });
            refresh(context);
            assertNotNull(context.getBean(com.arte.ai.application.tool.approval.ToolApprovalService.class));
            assertNotNull(context.getBean(ToolGateway.class));
            var scope = context.getBean(AiToolApprovalProperties.class).approvers().getFirst();
            assertEquals("tenant", scope.tenantId());
            assertEquals("workspace", scope.workspaceId());
            assertEquals(java.util.Set.of("reviewer"), scope.subjectIds());
            assertTrue(context.getBeansOfType(com.arte.ai.application.tool.approval.ToolApprovalRecovery.class).isEmpty());
        }
    }

    @Test
    public void toolOnlyAssemblesWithoutModelDefinitionsGatewayOrStartupIo() {
        Scheduler metadata, persistence;
        try (var context = base()) {
            ports(context, true, true);
            refresh(context);
            assertNotNull(context.getBean(ToolAdmissionService.class));
            assertNotNull(context.getBean(com.arte.ai.api.orchestrator.WorkflowToolExecution.class));
            assertNotNull(context.getBean(com.arte.ai.application.tool.observation.ToolObservationService.class));
            assertNotNull(context.getBean(com.arte.ai.spi.persistence.ToolApprovalStore.class));
            assertTrue(context.getBeansOfType(com.arte.ai.application.tool.approval.ToolApprovalService.class).isEmpty());
            assertTrue(context.getBeansOfType(com.arte.ai.application.tool.approval.ToolApprovalRecovery.class).isEmpty());
            assertNotNull(context.getBean(ToolDispatcher.class));
            assertNotNull(context.getBean(ToolGateway.class));
            assertTrue(context.getBean(InvocationCoordinator.class) instanceof DefaultInvocationCoordinator);
            assertTrue(context.getBeansOfType(ModelGateway.class).isEmpty());
            assertTrue(context.getBeansOfType(GenerationDispatcher.class).isEmpty());


            assertNull(context.getBean(StaticToolDiscovery.class).state().snapshot());
            assertFalse(context.getBean(InvocationDispatchWorker.class).isRunning());
            metadata = context.getBean("aiToolDiscoveryScheduler", Scheduler.class);
            persistence = context.getBean("aiPersistenceScheduler", Scheduler.class);
        }
        assertTrue(metadata.isDisposed());
        assertTrue(persistence.isDisposed());
    }

    @Test
    public void eachOfTheThreeSwitchesIsRequiredForToolExecutionAssembly() {
        for (var disabled : List.of("arte.ai.enabled", "arte.ai-tool.enabled", "arte.ai-execution.enabled")) {
            try (var context = new AnnotationConfigApplicationContext()) {
                var flags = flags();
                flags.put(disabled, false);
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("flags", flags));
                ports(context, true, true);
                context.register(AiToolExecutionConfiguration.class);
                com.arte.ai.testing.TestSources.install(context);
                context.refresh();
                assertTrue(context.getBeansOfType(ToolDispatcher.class).isEmpty());
                assertTrue(context.getBeansOfType(ToolAdmissionService.class).isEmpty());
                assertTrue(context.getBeansOfType(com.arte.ai.api.orchestrator.WorkflowToolExecution.class).isEmpty());
            }
        }
    }

    @Test
    public void missingEitherHostPortPreservesGenerationWithoutInventingToolPermission() {
        for (var pair : List.of(new boolean[]{false, false}, new boolean[]{false, true}, new boolean[]{true, false})) {
            try (var context = base()) {
                ports(context, pair[0], pair[1]);
                context.registerBean(ModelGateway.class, () -> call -> {
                    throw new AssertionError("No startup model invocation");
                });
                refresh(context);
                assertTrue(context.getBeansOfType(ToolAdmissionService.class).isEmpty());
                assertTrue(context.getBeansOfType(ToolDispatcher.class).isEmpty());
                assertNotNull(context.getBean(GenerationDispatcher.class));
                assertNotNull(context.getBean(InvocationCoordinator.class));
            }
        }
    }

    @Test
    public void explicitlySuppliedHostPortsCannotFallBackWhenGatewayIsMissing() {
        try (var context = base()) {
            ports(context, true, true);
            context.register(AiAdmissionConfiguration.class, com.arte.ai.testing.AiStorageFixtureConfiguration.class, AiToolConfiguration.class, AiToolExecutionConfiguration.class,
                    AiExecutionConfiguration.class);
            assertThrows(BeansException.class, context::refresh);
        }
    }

    @Test
    public void missingAllDispatchersFailsInsteadOfAcceptingUnexecutableTasks() {
        try (var context = base()) {
            context.register(AiAdmissionConfiguration.class, com.arte.ai.testing.AiStorageFixtureConfiguration.class, AiExecutionConfiguration.class);
            assertThrows(BeansException.class, context::refresh);
        }
    }

    @Test
    public void generationAndToolDispatchersShareExactlyOneWorkerAndCoordinator() {
        try (var context = base()) {
            ports(context, true, true);
            context.registerBean(ModelGateway.class, () -> call -> {
                throw new AssertionError("No startup model invocation");
            });
            refresh(context);
            assertNotNull(context.getBean(GenerationDispatcher.class));
            assertNotNull(context.getBean(ToolDispatcher.class));
            assertEquals(1, context.getBeansOfType(InvocationCoordinator.class).size());
            assertEquals(1, context.getBeansOfType(InvocationDispatchWorker.class).size());
        }
    }

    @Test
    public void bootMetadataOrdersToolAssemblyBeforeRoutingCoordinator() throws Exception {
        var declarations = new ClassPathResource("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")
                .getContentAsString(StandardCharsets.UTF_8).lines().toList();
        assertTrue(declarations.contains(AiToolExecutionConfiguration.class.getName()));
        assertTrue(List.of(AiExecutionConfiguration.class.getAnnotation(AutoConfiguration.class).after())
                .contains(AiToolExecutionConfiguration.class));
    }

    private static Map<String, Object> flags() {
        var flags = new HashMap<String, Object>();
        flags.put("arte.ai.enabled", true);
        flags.put("arte.ai.release-ref", "tool-only");
        flags.put("arte.ai-tool.enabled", true);
        flags.put("arte.ai-execution.enabled", true);
        flags.put("arte.ai-execution.worker-enabled", false);
        return flags;
    }

    private static AnnotationConfigApplicationContext base() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", flags()));
        context.registerBean("appDataSource", DataSource.class, () -> new AbstractDataSource() {
            @Override
            public Connection getConnection() {
                throw new AssertionError("No startup SQL");
            }

            @Override
            public Connection getConnection(String user, String password) {
                return getConnection();
            }
        });
        context.registerBean(ExecutionAuthorizationResolver.class, () -> (name, tenant, workspace, scopes) -> {
            throw new AssertionError("No startup identity read");
        });
        context.registerBean(com.arte.ai.spi.persistence.ToolObservationStore.class, () -> new com.arte.ai.spi.persistence.ToolObservationStore() {
            @Override
            public reactor.core.publisher.Mono<Scan> scan(com.arte.core.pojo.platform.ExecutionOwner owner,
                    com.arte.ai.pojo.tool.ToolObservation.Query query, Position after, int limit) {
                throw new AssertionError("No startup observation scan");
            }

            @Override
            public reactor.core.publisher.Mono<List<Entry>> load(com.arte.core.pojo.platform.ExecutionOwner owner, List<Candidate> candidates) {
                throw new AssertionError("No startup observation read");
            }
        });
        context.registerBean(StaticToolRegistry.class, () -> {
            var tool = fixture("text", "v1");
            return new StaticToolRegistry(List.of(tool.registration(() -> {
                throw new AssertionError("No startup discovery");
            })));
        });
        return context;
    }

    private static void ports(AnnotationConfigApplicationContext context, boolean admission, boolean execution) {
        if (admission) context.registerBean(ToolAdmissionAccess.class, () -> (input, current, plan) -> {
            throw new AssertionError("No startup tool admission");
        });
        if (execution) context.registerBean(ToolExecutionAccess.class, () -> call -> {
            throw new AssertionError("No startup resource authorization");
        });
    }

    private static void refresh(AnnotationConfigApplicationContext context) {
        context.register(AiAdmissionConfiguration.class, com.arte.ai.testing.AiStorageFixtureConfiguration.class, AiToolConfiguration.class, AiToolGatewayConfiguration.class,
                AiToolExecutionConfiguration.class, AiExecutionConfiguration.class);
        com.arte.ai.testing.TestSources.install(context);
        context.refresh();
    }
}
