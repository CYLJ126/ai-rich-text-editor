import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpTransportContextExtractor;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.context.McpModernRequestContext;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerJsonMapperAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerModernAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.annotations.McpServerAnnotationScannerAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.annotations.ModernServerSpecificationFactoryAutoConfiguration;
import org.springframework.ai.mcp.server.webflux.autoconfigure.McpServerModernWebFluxAutoConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.http.codec.autoconfigure.CodecsAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.reactor.netty.autoconfigure.NettyReactiveWebServerAutoConfiguration;
import org.springframework.boot.webflux.autoconfigure.HttpHandlerAutoConfiguration;
import org.springframework.boot.webflux.autoconfigure.WebFluxAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 仅使用合成令牌和合成工具的阶段 0 WebFlux 传输夹具。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04
 */
@Configuration(proxyBeanMethods = false)
@ImportAutoConfiguration({NettyReactiveWebServerAutoConfiguration.class, JacksonAutoConfiguration.class,
        CodecsAutoConfiguration.class, HttpHandlerAutoConfiguration.class, WebFluxAutoConfiguration.class,
        McpServerJsonMapperAutoConfiguration.class, McpServerAnnotationScannerAutoConfiguration.class,
        ModernServerSpecificationFactoryAutoConfiguration.class, McpServerModernAutoConfiguration.class,
        McpServerModernWebFluxAutoConfiguration.class})
final class Phase0Transport {
    private static final String PATH = "/arte/mcp/article";
    private static final String METADATA = "/.well-known/oauth-protected-resource" + PATH;
    private static final String SCOPE = "mcp:article:read";
    private static final String REVISION = "2026-07-28";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(Phase0Transport.class);
        application.setWebApplicationType(WebApplicationType.REACTIVE);
        application.run("--server.address=" + args[0], "--server.port=" + Integer.parseInt(args[1]),
                "--arte.probe.origin=" + loopbackOrigin(args[2]), "--arte.probe.issuer=" + loopbackOrigin(args[3]),
                "--arte.probe.key=" + args[4], "--spring.main.banner-mode=off", "--spring.ai.mcp.server.name=arte-phase0",
                "--spring.ai.mcp.server.protocol=MODERN", "--spring.ai.mcp.server.type=ASYNC",
                "--spring.ai.mcp.server.modern.mcp-endpoint=" + PATH,
                "--spring.ai.mcp.server.modern.supported-versions=" + REVISION,
                "--spring.ai.mcp.server.modern.subscriptions=false");
    }

    @Bean
    RouterFunction<ServerResponse> metadata(Environment environment) {
        String origin = environment.getRequiredProperty("arte.probe.origin");
        String issuer = environment.getRequiredProperty("arte.probe.issuer");
        return RouterFunctions.route()
                .GET(METADATA, request -> ServerResponse.ok().bodyValue(Map.of(
                        "resource", origin + PATH, "authorization_servers", List.of(issuer), "scopes_supported", List.of(SCOPE))))
                .GET("/health", request -> ServerResponse.ok().bodyValue("ready"))
                .build();
    }

    @Bean
    WebFilter probeAuthorization(Environment environment) throws Exception {
        String origin = environment.getRequiredProperty("arte.probe.origin");
        String issuer = environment.getRequiredProperty("arte.probe.issuer");
        PublicKey key = KeyFactory.getInstance("RSA").generatePublic(
                new X509EncodedKeySpec(Files.readAllBytes(Path.of(environment.getRequiredProperty("arte.probe.key")))));
        return (exchange, chain) -> {
            if (!PATH.equals(exchange.getRequest().getPath().value())) {
                return chain.filter(exchange);
            }
            HttpHeaders headers = exchange.getRequest().getHeaders();
            HttpStatus status = check(headers.getFirst(HttpHeaders.AUTHORIZATION), key, issuer, origin + PATH);
            if (status == HttpStatus.OK) {
                exchange.getAttributes().put("verified-probe-caller", "fixture");
                if (REVISION.equals(headers.getFirst("MCP-Protocol-Version"))) {
                    System.out.println("Negotiated: " + REVISION + ", MCP session present: " + headers.containsHeader("Mcp-Session-Id"));
                }
                return chain.filter(exchange);
            }
            ServerHttpResponse response = exchange.getResponse();
            response.setStatusCode(status);
            response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer resource_metadata=\"" + origin + METADATA
                    + "\", scope=\"" + SCOPE + "\"" + (status == HttpStatus.FORBIDDEN ? ", error=\"insufficient_scope\"" : ""));
            return response.setComplete();
        };
    }

    @Bean
    McpTransportContextExtractor<ServerRequest> probeContext() {
        return request -> request.attribute("verified-probe-caller")
                .map(marker -> McpTransportContext.create(Map.of("verified-probe-caller", marker)))
                .orElse(McpTransportContext.EMPTY);
    }

    @Bean
    ProbeTool probeTool() {
        return new ProbeTool();
    }

    public static final class ProbeTool {
        @McpTool(name = "probe.status", description = "Synthetic phase-0 status")
        public Mono<String> status(McpModernRequestContext context) {
            return "fixture".equals(context.transportContext().get("verified-probe-caller"))
                    ? Mono.just("arte-phase0-ok") : Mono.error(new IllegalStateException("Missing verified probe caller"));
        }
    }

    private static String loopbackOrigin(String value) {
        URI uri = URI.create(value);
        if (!"127.0.0.1".equals(uri.getHost()) || !List.of("http", "https").contains(uri.getScheme())
                || !value.equals(uri.getScheme() + "://" + uri.getRawAuthority()) || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Expected a loopback origin");
        }
        return value;
    }

    private static HttpStatus check(String authorization, PublicKey key, String issuer, String resource) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 4096) {
            return HttpStatus.UNAUTHORIZED;
        }
        try {
            String[] parts = authorization.substring(7).split("\\.", -1);
            if (parts.length != 3) {
                return HttpStatus.UNAUTHORIZED;
            }
            Base64.Decoder decoder = Base64.getUrlDecoder();
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(key);
            signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!signature.verify(decoder.decode(parts[2]))) {
                return HttpStatus.UNAUTHORIZED;
            }
            JsonNode header = JSON.readTree(decoder.decode(parts[0]));
            JsonNode claims = JSON.readTree(decoder.decode(parts[1]));
            JsonNode audience = claims.path("aud");
            boolean matchingAudience = resource.equals(audience.asString())
                    || audience.isArray() && audience.size() == 1 && resource.equals(audience.get(0).asString());
            if (!"RS256".equals(header.path("alg").asString()) || !"at+jwt".equals(header.path("typ").asString())
                    || !issuer.equals(claims.path("iss").asString()) || !matchingAudience
                    || !claims.path("exp").isIntegralNumber() || claims.path("exp").asLong() <= Instant.now().getEpochSecond()) {
                return HttpStatus.UNAUTHORIZED;
            }
            return SCOPE.equals(claims.path("scope").asString()) ? HttpStatus.OK : HttpStatus.FORBIDDEN;
        } catch (GeneralSecurityException | RuntimeException invalid) {
            return HttpStatus.UNAUTHORIZED;
        }
    }
}
