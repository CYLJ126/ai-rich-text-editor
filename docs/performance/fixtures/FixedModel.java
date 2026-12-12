package com.arte.performance;

import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.GatewayCall;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.generation.GenerationEvent;
import com.arte.ai.pojo.generation.GenerationRequest;
import com.arte.ai.pojo.generation.GenerationSignal;
import com.arte.ai.pojo.generation.ModelResult;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.app.AIRichTextEditorApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import reactor.core.publisher.Flux;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import com.arte.core.pojo.reference.DefinitionRef;

/** Supplies deterministic generation only in the isolated performance runtime. */
public final class FixedModel implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    public static void main(String[] args) {
        var application = new SpringApplication(AIRichTextEditorApplication.class);
        application.addInitializers(new FixedModel());
        application.run(args);
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var url = System.getenv("ARTE_DB_R2DBC_URL");
        if (!"true".equals(System.getenv("ARTE_PERF_FIXED_MODEL")) || url == null
                || !(url.startsWith("r2dbc:mysql://perf-mysql:3306/arte_test_performance?")
                || url.startsWith("r2dbc:mysql://arte-performance-mysql-delay:3306/arte_test_performance?"))) {
            throw new IllegalStateException("Fixed model requires the isolated performance database");
        }
        System.out.println("ARTE performance model fixture enabled");

        var providers = new ConcurrentHashMap<DefinitionRef, String>();
        context.addBeanFactoryPostProcessor(factory -> factory.addBeanPostProcessor(new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (!(bean instanceof ModelGateway)) return bean;
                return Proxy.newProxyInstance(ModelGateway.class.getClassLoader(), new Class<?>[]{ModelGateway.class},
                        (proxy, method, args) -> {
                            if (args != null && args.length >= 2 && args[0] instanceof ResolvedBinding binding
                                    && args[1] instanceof ConnectionDefinition connection) {
                                providers.put(binding.connection(), connection.providerId());
                            }
                            if ("generate".equals(method.getName()) && args[0] instanceof GatewayCall<?> call) {
                                return generate(call, providers.get(call.binding().connection()));
                            }
                            try {
                                return method.invoke(bean, args);
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
            }
        }));
    }

    private static Flux<GenerationSignal> generate(GatewayCall<?> call, String provider) {
        return Flux.defer(() -> {
            if (!(call.request().input() instanceof GenerationRequest request) || !request.tools().isEmpty()) {
                return Flux.error(new IllegalArgumentException("Fixed model supports text generation only"));
            }
            String text = request.action() == null
                    ? "Performance fixture answer."
                    : "{\"text\":\"Performance fixture replacement.\"}";
            var output = new ChatMessage("fixture-message", ChatMessage.Role.ASSISTANT,
                    List.of(new ChatMessage.Text(text)), List.of(), null);
            var usage = new Usage(Usage.Basis.PROVIDER_REPORTED, 12L, 8L, 20L);
            var model = new ModelResult.ModelIdentity(provider, call.binding().remoteOperation(), "local-fixed-model");
            var result = new ModelResult("fixture-result", model, List.of(output), ModelResult.FinishReason.STOP,
                    true, null, usage, request.sources());
            return Flux.<GenerationSignal>just(new GenerationSignal.Delta(new GenerationEvent.TextDelta(text)), new GenerationSignal.Result(result))
                    .delaySubscription(Duration.ofMillis(25));
        });
    }
}
