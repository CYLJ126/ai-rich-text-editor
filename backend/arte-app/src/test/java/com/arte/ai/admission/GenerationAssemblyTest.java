package com.arte.ai.admission;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.control.ChatConfigurationQueryService;
import com.arte.ai.config.AiAdmissionConfiguration;
import com.arte.ai.config.AiGenerationConfiguration;
import com.arte.ai.context.ExecutionContextFactory;
import com.arte.ai.context.ExecutionContextRequest;
import com.arte.ai.infrastructure.http.ChatCompletionsSseProtocolAdapter;
import com.arte.ai.infrastructure.http.HttpConnectionRuntime;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ExecutionTarget;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.spi.adapter.GenerationRoute;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.testing.TestAiConfiguration;
import com.arte.ai.testing.TestSources;
import com.arte.app.platform.persistence.AiReactiveTestStorageConfiguration;
import com.arte.core.pojo.reference.DefinitionRef;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.publisher.Mono;

import javax.sql.DataSource;
import java.net.URI;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 装配不访问数据源、供应商或环境变量值，默认关闭及自定义凭据解析器可替换。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public class GenerationAssemblyTest {

    private static TestAiConfiguration exampleData() {
        var data = AdmissionFixture.properties();
        var original = data.connections().getFirst();
        var connection = new ConnectionDefinition(original.definition(), "deepseek",
                ChatCompletionsSseProtocolAdapter.DEFINITION, original.endpoint(), original.credential(),
                original.state(), original.connectTimeout(), original.responseTimeout(), original.maxResponseBytes());
        var old = data.bindings().getFirst();
        var binding = new ResolvedBinding(old.definition(), old.capability(), old.connection(), "deepseek-chat", old.contextWindowTokens(), old.rate());
        return new TestAiConfiguration(data.enabled(), data.dataSourceBean(), data.releaseRef(), data.limits(),
                data.grants(), data.capabilities(), List.of(binding), List.of(connection), data.rates(), data.budgets());
    }

    private static AnnotationConfigApplicationContext context(boolean example) throws Exception {
        var context = new AnnotationConfigApplicationContext();
        if (example) {
            TestSources.install(context, exampleData());
            new YamlPropertySourceLoader().load("generation-example", new FileSystemResource("../arte-ai/examples/ai-generation.yml"))
                    .forEach(source -> context.getEnvironment().getPropertySources().addLast(source));
            context.registerBean("appDataSource", DataSource.class, () -> new AbstractDataSource() {
                public Connection getConnection() {
                    throw new AssertionError("Startup must not connect to database");
                }

                public Connection getConnection(String name, String password) {
                    return getConnection();
                }
            });
        }
        NoSqlAssemblyDatabase.install(context);
        context.register(AiAdmissionConfiguration.class, AiReactiveTestStorageConfiguration.class, AiGenerationConfiguration.class, com.arte.ai.config.AiExecutionConfiguration.class);
        return context;
    }

    @Test
    public void defaultDisabledRequiresNoResources() throws Exception {
        try (var context = context(false)) {
            com.arte.ai.testing.TestSources.install(context);
            context.refresh();
            assertTrue(context.getBeansOfType(ModelGateway.class).isEmpty());
            assertTrue(context.getBeansOfType(HttpConnectionRuntime.class).isEmpty());
        }
    }


    @Test
    public void documentedExampleBindsAndCreatesGatewayWithoutStartingAnyInteraction() throws Exception {
        try (var context = context(true)) {
            var credentialReads = new AtomicInteger();
            ConnectionCredentialResolver custom = (secret, execution) -> Mono.fromSupplier(() -> {
                credentialReads.incrementAndGet();
                throw new AssertionError("Startup must not resolve credential values");
            });
            context.registerBean("testCredentialResolver", ConnectionCredentialResolver.class, () -> custom);
            com.arte.ai.testing.TestSources.install(context);
            context.refresh();
            assertNotNull(context.getBean(ModelGateway.class));
            assertNotNull(context.getBean("aiHttpConnectionRuntime"));
            assertSame(custom, context.getBean(ConnectionCredentialResolver.class));
            var configuration = exampleData();
            var localCapability = new CapabilityDescriptor(new DefinitionRef("capability", "counter", "v1"),
                    CapabilityDescriptor.Kind.TOOL, new DefinitionRef("schema", "counter-input", "v1"),
                    new DefinitionRef("schema", "counter-output", "v1"), Set.of(),
                    CapabilityDescriptor.SideEffect.READ_ONLY, CapabilityDescriptor.Availability.EXECUTABLE);
            var local = new ResolvedBinding(new DefinitionRef("binding", "counter", "v1"), localCapability,
                    new ExecutionTarget.Local(new DefinitionRef("tool-adapter", "counter", "v1")), null, null);
            assertFalse(context.getBean(ModelGateway.class).supportsTextChat(local, configuration.connections().getFirst()));
            var grant = configuration.grants().getFirst();
            var execution = context.getBean(ExecutionContextFactory.class).create(
                    UsernamePasswordAuthenticationToken.authenticated(grant.subjectName(), "unused", List.of()),
                    new ExecutionContextRequest(grant.tenantId(), grant.workspaceId(), Set.of(AdmissionAuthorization.INVOKE),
                            Duration.ofSeconds(30), null, null, configuration.releaseRef(), null)).block();
            var options = context.getBean(ChatConfigurationQueryService.class).discover(execution).block();
            assertNotNull(options);
            assertEquals(1, options.options().size());
            assertEquals("deepseek-chat", options.options().getFirst().displayName());
            assertEquals(List.of("alice-budget"), options.options().getFirst().budgetRefs());
            assertEquals(0, credentialReads.get());
            var protocol = context.getBean("aiChatCompletionsSseProtocolAdapter");
            var optionsUsed = (com.arte.ai.config.ChatCompletionsSseOptions)
                    org.springframework.test.util.ReflectionTestUtils.getField(protocol, "properties");
            assertNotNull(optionsUsed);
            assertEquals(64 * 1024, optionsUsed.maxFrameBytes());
            assertEquals(1024 * 1024, optionsUsed.maxRequestBytes());
            assertEquals(Duration.ofMillis(100), optionsUsed.completedStreamDrainTimeout());
        }
    }

    @Test
    public void modelGatewayKeepsModelRuntimeWhenToolRuntimesArePresent() throws Exception {
        for (var names : List.of(List.of("aiToolMcpRuntime"),
                List.of("aiToolMcpRuntime", "aiToolHttpRuntime"))) {
            try (var context = context(true)) {
                context.registerBean(ConnectionCredentialResolver.class, () -> (secret, execution) ->
                        Mono.error(new AssertionError("Assembly must not resolve model credentials")));
                for (String name : names) {
                    context.registerBean(name, HttpConnectionRuntime.class, () -> new HttpConnectionRuntime(
                            (reference, execution) -> Mono.error(new AssertionError("Assembly must not resolve tool connections")),
                            null,
                            (reference, execution) -> Mono.error(new AssertionError("Assembly must not resolve tool credentials")),
                            com.arte.ai.config.HttpRuntimeOptions.toolDefaults(), Clock.systemUTC(), new com.arte.ai.infrastructure.http.HttpEgressPolicy(() -> List.of(URI.create("https://tool.invalid")))));
                }
                com.arte.ai.testing.TestSources.install(context);
                context.refresh();
                assertEquals(names.size() + 1, context.getBeansOfType(HttpConnectionRuntime.class).size());
                var route = context.getBean("aiDeepSeekGenerationRoute", GenerationRoute.class);
                assertSame(context.getBean("aiHttpConnectionRuntime"), route.runtime());
                var qwen = context.getBean("aiQwenGenerationRoute", GenerationRoute.class);
                assertSame(route.runtime(), qwen.runtime());
                assertEquals(List.of(route.key(), qwen.key()), context.getBean(ModelGateway.class).routes());
            }
        }
    }

    @Test
    public void enabledGatewayRequiresAnExplicitCredentialResolver() throws Exception {
        try (var context = context(true)) {
            var failure = assertThrows(org.springframework.beans.BeansException.class, context::refresh);
            assertTrue(failure.getMessage().contains(ConnectionCredentialResolver.class.getName()), failure::getMessage);
        }
    }
}
