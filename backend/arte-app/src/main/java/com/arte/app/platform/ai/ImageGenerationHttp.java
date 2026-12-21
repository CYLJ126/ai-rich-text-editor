package com.arte.app.platform.ai;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.app.platform.persistence.PlatformJson;
import org.springframework.r2dbc.core.DatabaseClient;
import com.arte.ai.infrastructure.provider.ImageGenerationRoute;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.execution.Usage;
import com.arte.ai.pojo.media.MediaRequest;
import com.arte.ai.spi.credential.ConnectionCredentialResolver;
import io.netty.resolver.AddressResolverGroup;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 受控的 OpenAI Image API 与 Qwen 独立异步生图协议。临时 URL 和图像字节只在单次处理内持有。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
final class ImageGenerationHttp {
    static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_OPENAI_RESPONSE = (MAX_IMAGE_BYTES + 2) / 3 * 4 + 64 * 1024;
    private static final JsonMapper JSON = com.arte.ai.infrastructure.http.GenerationJson.mapper(MAX_OPENAI_RESPONSE);

    private final DatabaseClient database;
    private final PlatformJson json;
    private final ConnectionCredentialResolver credentials;
    private final ObjectProvider<HttpEgressPolicy> controlled;

    ImageGenerationHttp(ConnectionCredentialResolver credentials, DatabaseClient database, PlatformJson json,
                        @Qualifier("aiModelEgressPolicy") ObjectProvider<HttpEgressPolicy> controlled) {
        this.database = database;
        this.json = json;
        this.credentials = credentials;
        this.controlled = controlled;
    }

    static boolean supports(ResolvedBinding binding, ConnectionDefinition connection) {
        return ImageGenerationRoute.supports(binding, connection);
    }

    Mono<Boolean> authorized(ConnectionDefinition connection, long expected) {
        return allowedRevision(connection).map(revision -> revision == expected);
    }

    /** 已受理的原任务只允许查询，仍须按当前名单检查固定的 API 来源。 */
    Mono<Boolean> authorizedForPoll(ConnectionDefinition connection) {
        return allowedRevision(connection).hasElement();
    }

    private Mono<Long> allowedRevision(ConnectionDefinition connection) {
        HttpEgressPolicy policy = controlled.getIfAvailable();
        if (policy == null) {
            return Mono.error(new Rejected("MEDIA_EGRESS_NOT_ALLOWED", false));
        }
        return policy.requireAllowedRevision(connection.endpoint(), Schedulers.boundedElastic(),
                        () -> new Rejected("MEDIA_EGRESS_NOT_ALLOWED", false), () -> new Rejected("MEDIA_EGRESS_CHANGED", false));
    }

    Mono<Reply> start(ConnectionDefinition connection, String model, MediaRequest request, ExecutionContext context) {
        boolean qwen = "qwen".equals(connection.providerId());
        String path = qwen ? "/services/aigc/image-generation/generation" : "/images/generations";
        Map<String, Object> body = qwen
                ? Map.of("model", model, "input", Map.of("messages", List.of(Map.of("role", "user",
                        "content", List.of(Map.of("text", request.prompt()))))), "parameters",
                Map.of("size", "1024*1024", "n", 1, "prompt_extend", false, "watermark", false))
                : Map.of("model", model, "prompt", request.prompt(), "n", 1, "size", request.image().size(),
                "quality", "medium", "output_format", "png", "stream", false);
        URI uri = URI.create(connection.endpoint() + path);
        return credentials.resolve(connection.credential(), context)
                .onErrorMap(error -> new Rejected("MEDIA_CREDENTIAL_UNAVAILABLE", false))
                .switchIfEmpty(Mono.error(new Rejected("MEDIA_CREDENTIAL_UNAVAILABLE", false)))
                .flatMap(secret -> exchange(controlled.getIfAvailable(), uri, HttpMethod.POST, body, secret.token(), qwen, qwen ? 64 * 1024 : MAX_OPENAI_RESPONSE,
                        connection.connectTimeout(), qwen ? Duration.ofSeconds(20) : Duration.ofMinutes(4)))
                .publishOn(Schedulers.boundedElastic()).map(bytes -> qwen ? qwenReply(JSON.readTree(bytes), null) : openAiReply(JSON.readTree(bytes)));
    }

    Mono<Reply> poll(ConnectionDefinition connection, String taskId, ExecutionContext context) {
        if (!taskId.matches("[A-Za-z0-9_-]{1,160}")) {
            return Mono.error(new Rejected("MEDIA_INVALID_TASK_ID", false));
        }
        URI uri = URI.create(connection.endpoint() + "/tasks/" + taskId);
        return credentials.resolve(connection.credential(), context)
                .onErrorMap(error -> error instanceof GenerationException && "CREDENTIAL_NOT_AVAILABLE".equals(error.getMessage()),
                        error -> new Rejected("MEDIA_CREDENTIAL_UNAVAILABLE", false))
                .switchIfEmpty(Mono.error(new Rejected("MEDIA_CREDENTIAL_UNAVAILABLE", false)))
                .flatMap(secret -> exchange(controlled.getIfAvailable(), uri, HttpMethod.GET, null, secret.token(), false, 64 * 1024,
                        connection.connectTimeout(), Duration.ofSeconds(15)))
                .map(bytes -> qwenReply(JSON.readTree(bytes), taskId));
    }

    Mono<byte[]> download(URI uri) {
        if (!allowedImage(uri)) {
            return Mono.error(new Rejected("MEDIA_DOWNLOAD_TARGET_REJECTED", true));
        }
        return ResultEgress.policy(database, json).flatMap(snapshot ->
                exchange(ResultEgress.authorize(uri, snapshot), uri, HttpMethod.GET, null, null, false,
                        MAX_IMAGE_BYTES, Duration.ofSeconds(5), Duration.ofSeconds(25)));
    }

    static boolean allowedImage(URI uri) {
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || uri.getFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.equals("dashscope-a717.oss-accelerate.aliyuncs.com")
                || host.matches("dashscope-result(?:-[a-z0-9]+)?\\.oss-[a-z0-9-]+\\.aliyuncs\\.com");
    }

    private Mono<byte[]> exchange(HttpEgressPolicy policy, URI uri, HttpMethod method, Map<String, Object> body, String bearer,
                                  boolean asynchronous, int maximum, Duration connect, Duration response) {
        if (policy == null) {
            return Mono.error(new Rejected("MEDIA_EGRESS_NOT_ALLOWED", false));
        }
        return Mono.usingWhen(policy.resolveAddresses(uri, Schedulers.boundedElastic())
                                .onErrorMap(error -> bearer == null && "EGRESS_ADDRESS_DENIED".equals(error.getMessage())
                                        ? new Rejected("MEDIA_DOWNLOAD_TARGET_REJECTED", true)
                                        : new Rejected("MEDIA_DESTINATION_UNAVAILABLE", false))
                                .map(addresses -> HttpEgressPolicy.pinnedResolver(uri, addresses)), resolver -> {
                            WebClient.RequestBodySpec request = client(resolver, maximum, connect, response).method(method).uri(uri)
                                    .headers(headers -> {
                                        if (bearer != null) {
                                            headers.setBearerAuth(bearer);
                                        }
                                        if (asynchronous) {
                                            headers.set("X-DashScope-Async", "enable");
                                        }
                                    });
                            WebClient.RequestHeadersSpec<?> outbound = body == null ? request : request.bodyValue(body);
                            return outbound.exchangeToMono(reply -> {
                                int status = reply.statusCode().value();
                                if (status < 200 || status >= 300) {
                                    return reply.releaseBody().onErrorComplete().then(Mono.error(new Rejected("MEDIA_PROVIDER_HTTP_" + status,
                                            status >= 500 || status == 408 || status >= 300 && status < 400)));
                                }
                                if (reply.headers().contentLength().orElse(0) > maximum) {
                                    return Mono.error(new Rejected("MEDIA_RESULT_LIMIT_EXCEEDED", true));
                                }
                                return reply.bodyToMono(byte[].class)
                                        .onErrorMap(org.springframework.core.io.buffer.DataBufferLimitException.class,
                                                error -> new Rejected("MEDIA_RESULT_LIMIT_EXCEEDED", true))
                                        .switchIfEmpty(Mono.error(new Rejected("MEDIA_EMPTY_RESPONSE", true)));
                            }).timeout(response.plus(connect));
                        },
                        resolver -> Mono.fromRunnable(resolver::close))
                .onErrorMap(error -> error instanceof Rejected ? error : new Rejected("MEDIA_PROVIDER_TRANSPORT", true));
    }

    private static WebClient client(AddressResolverGroup<InetSocketAddress> resolver, int maximum, Duration connect, Duration response) {
        HttpClient transport = HttpClient.newConnection().followRedirect(false).disableRetry(true).resolver(resolver)
                .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(connect.toMillis())).responseTimeout(response);
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(transport))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(maximum)).build();
    }

    static Reply qwenReply(JsonNode response, String expected) {
        JsonNode output = response.path("output");
        String id = output.path("task_id").asText("");
        String phase = output.path("task_status").asText("");
        if (!id.matches("[A-Za-z0-9_-]{1,160}") || expected != null && !expected.equals(id)) {
            throw new Rejected("MEDIA_INVALID_TASK_ID", !response.path("code").asText("").matches("InvalidApiKey|InvalidParameter|AccessDenied"));
        }
        if (!"SUCCEEDED".equals(phase)) {
            if (!List.of("PENDING", "RUNNING", "FAILED", "CANCELED", "UNKNOWN").contains(phase)) {
                throw new Rejected("MEDIA_UNKNOWN_TASK_STATE", true);
            }
            return new Reply(id, phase, null, null, Usage.unknown(), null);
        }
        JsonNode choices = output.path("choices");
        JsonNode image = choices.path(0).path("message").path("content");
        String address = image.path(0).path("image").asText("");
        URI url = choices.size() == 1 && image.size() == 1 && !address.isEmpty() ? safeUri(address) : null;
        JsonNode count = response.path("usage").path("output_image_count");
        Integer images = count.isIntegralNumber() && count.asInt() == 1 ? 1 : null;
        return new Reply(id, phase, null, url, Usage.unknown(), images);
    }

    static Reply openAiReply(JsonNode response) {
        JsonNode data = response.path("data");
        JsonNode usage = response.path("usage");
        JsonNode input = usage.path("input_tokens");
        JsonNode output = usage.path("output_tokens");
        Usage reported = input.isIntegralNumber() && output.isIntegralNumber() && input.asLong() >= 0 && output.asLong() >= 0
                ? new Usage(Usage.Basis.PROVIDER_REPORTED, input.asLong(), output.asLong(), null) : Usage.unknown();
        byte[] bytes = null;
        if (data.isArray() && data.size() == 1) {
            String base64 = data.path(0).path("b64_json").asText("");
            if (!base64.isEmpty() && base64.length() <= (MAX_IMAGE_BYTES + 2) / 3 * 4) {
                try {
                    byte[] decoded = Base64.getDecoder().decode(base64);
                    if (decoded.length <= MAX_IMAGE_BYTES) {
                        bytes = decoded;
                    }
                } catch (IllegalArgumentException invalid) {
                    bytes = null;
                }
            }
        }
        return new Reply(null, "SUCCEEDED", bytes, null, reported, data.size() == 1 ? 1 : null);
    }

    private static URI safeUri(String address) {
        try {
            URI uri = URI.create(address);
            return allowedImage(uri) ? uri : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    record Reply(String taskId, String phase, byte[] bytes, URI url, Usage usage, Integer images) {
        @Override
        public String toString() {
            return "ImageReply[" + phase + "]";
        }
    }

    static final class Rejected extends RuntimeException {
        final boolean uncertain;

        Rejected(String code, boolean uncertain) {
            super(code, null, false, false);
            this.uncertain = uncertain;
        }
    }
}
