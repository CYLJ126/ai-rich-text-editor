package com.arte.performance;

import com.arte.ai.api.control.ConnectionManager;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.execution.OutboxMessage;
import com.arte.ai.spi.adapter.GenerationProviderAdapter;
import com.arte.ai.spi.adapter.GenerationRoute;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.app.AIRichTextEditorApplication;
import com.arte.core.diagnostics.RequestObservation;
import com.arte.core.pojo.reference.DefinitionRef;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Routes the real model HTTP transport into an isolated loopback SSE endpoint. */
public final class LocalHttpModel implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private static final String TOKEN = "local-performance-fixture";
    private static final int PORT = 12639;
    private static final URI ORIGIN = URI.create("http://127.0.0.1:" + PORT);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static void main(String[] args) {
        var application = new SpringApplication(AIRichTextEditorApplication.class);
        application.addInitializers(new LocalHttpModel());
        application.run(args);
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var url = System.getenv("ARTE_DB_R2DBC_URL");
        if (!"true".equals(System.getenv("ARTE_PERF_LOCAL_HTTP_MODEL")) || url == null
                || !(url.startsWith("r2dbc:mysql://perf-mysql:3306/arte_test_performance?")
                || url.startsWith("r2dbc:mysql://arte-performance-mysql-delay:3306/arte_test_performance?"))) {
            throw new IllegalStateException("Local model HTTP fixture requires the isolated performance database");
        }
        startEndpoint(context);
        Map<DefinitionRef, ConnectionDefinition> originalConnections = new ConcurrentHashMap<>();
        context.addBeanFactoryPostProcessor(factory -> factory.addBeanPostProcessor(new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (bean instanceof ConnectionManager connections) return redirect(connections, originalConnections);
                if (bean instanceof InvocationCoordinator coordinator) return observeDispatch(coordinator);
                if ("aiQwenGenerationRoute".equals(name) && bean instanceof GenerationRoute<?, ?, ?> route) {
                    return preserveQwenEndpointCheck(route, originalConnections);
                }
                if (bean instanceof ModelCredentialCipher credentials) {
                    return Proxy.newProxyInstance(ModelCredentialCipher.class.getClassLoader(), new Class<?>[]{ModelCredentialCipher.class},
                            (proxy, method, args) -> "decrypt".equals(method.getName()) ? TOKEN : invoke(credentials, method, args));
                }
                if ("aiModelEgressPolicy".equals(name)) {
                    return localEgress(factory.getBeanProvider(DatabaseClient.class));
                }
                return bean;
            }
        }));
    }

    private static Object observeDispatch(InvocationCoordinator coordinator) {
        return Proxy.newProxyInstance(InvocationCoordinator.class.getClassLoader(), new Class<?>[]{InvocationCoordinator.class},
                (proxy, method, args) -> {
                    var result = invoke(coordinator, method, args);
                    if ("dispatch".equals(method.getName()) && args[0] instanceof OutboxMessage message
                            && message.workClass() == OutboxMessage.WorkClass.GENERATION) {
                        return Mono.defer(() -> {
                            var observation = new RequestObservation("WORKER", "generation-dispatch", null);
                            LoggerFactory.getLogger(LocalHttpModel.class).info("ARTE_PERF_GENERATION_SQL invocationId={} sqlTraceId={}",
                                    message.invocationId(), observation.traceId);
                            return observation.inContext((Mono<?>) result);
                        });
                    }
                    return result;
                });
    }

    private static Object redirect(ConnectionManager connections, Map<DefinitionRef, ConnectionDefinition> originalConnections) {
        return Proxy.newProxyInstance(ConnectionManager.class.getClassLoader(), new Class<?>[]{ConnectionManager.class},
                (proxy, method, args) -> {
                    var result = invoke(connections, method, args);
                    if ("resolve".equals(method.getName()) || "resolveCurrent".equals(method.getName())) {
                        return ((Mono<?>) result).cast(ConnectionDefinition.class).map(connection -> {
                            originalConnections.put(connection.definition(), connection);
                            return new ConnectionDefinition(connection.definition(), connection.providerId(), connection.protocol(),
                                    ORIGIN.resolve("/v1"), connection.credential(), connection.state(),
                                    connection.connectTimeout(), connection.responseTimeout(), connection.maxResponseBytes());
                        });
                    }
                    return result;
                });
    }

    private static <Q, S, H> GenerationRoute<Q, S, H> preserveQwenEndpointCheck(GenerationRoute<Q, S, H> route,
            Map<DefinitionRef, ConnectionDefinition> originalConnections) {
        @SuppressWarnings("unchecked")
        var provider = (GenerationProviderAdapter<Q, S>) Proxy.newProxyInstance(GenerationProviderAdapter.class.getClassLoader(),
                new Class<?>[]{GenerationProviderAdapter.class}, (proxy, method, args) -> {
                    if ("supportsBinding".equals(method.getName()) && args[1] instanceof ConnectionDefinition connection
                            && ORIGIN.resolve("/v1").equals(connection.endpoint())) {
                        var original = originalConnections.get(connection.definition());
                        return original != null && (boolean) invoke(route.provider(), method, new Object[]{args[0], original});
                    }
                    return invoke(route.provider(), method, args);
                });
        return new GenerationRoute<>(provider, route.protocol(), route.runtime());
    }

    private static Object invoke(Object bean, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(bean, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static HttpEgressPolicy localEgress(org.springframework.beans.factory.ObjectProvider<DatabaseClient> database) {
        return new HttpEgressPolicy(() -> List.of(ORIGIN), () -> 0L, () -> database.getObject()
                .sql("SELECT version, payload FROM arte_ai_model_egress_policy WHERE id = 1")
                .map((row, metadata) -> {
                    var origins = new ArrayList<URI>();
                    for (var item : JSON.readTree(row.get("payload", String.class))) origins.add(URI.create(item.asString()));
                    origins.add(ORIGIN);
                    return new HttpEgressPolicy.Snapshot(row.get("version", Long.class), origins);
                }).one());
    }

    private static void startEndpoint(ConfigurableApplicationContext context) {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    if (!"POST".equals(exchange.getRequestMethod())
                            || !("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    var request = JSON.readTree(exchange.getRequestBody());
                    var chunk = Map.of("id", "local-fixture", "model", request.path("model").asString(),
                            "choices", List.of(Map.of("index", 0, "delta", Map.of("role", "assistant",
                                    "content", "{\"text\":\"Performance fixture replacement.\"}"), "finish_reason", "stop")),
                            "usage", Map.of("prompt_tokens", 12, "completion_tokens", 8, "total_tokens", 20));
                    var body = ("data: " + JSON.writeValueAsString(chunk) + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            context.addApplicationListener(event -> {
                if (event instanceof ContextClosedEvent) server.stop(0);
            });
        } catch (IOException error) {
            throw new IllegalStateException("Cannot start loopback performance model", error);
        }
    }
}
