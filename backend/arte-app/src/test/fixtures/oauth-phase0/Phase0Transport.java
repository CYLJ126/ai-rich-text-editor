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
import java.util.concurrent.CountDownLatch;

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.server.webflux.transport.WebFluxStreamableServerTransportProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 仅使用合成令牌和合成工具的阶段 0 WebFlux 传输夹具。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04
 */
final class Phase0Transport {
    private static final String PATH = "/arte/mcp/article";
    private static final String METADATA = "/.well-known/oauth-protected-resource" + PATH;
    private static final String SCOPE = "mcp:article:read";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String origin = loopbackOrigin(args[2]);
        String issuer = loopbackOrigin(args[3]);
        String resource = origin + PATH;
        PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(Path.of(args[4]))));

        JacksonMcpJsonMapper mapper = new JacksonMcpJsonMapper(JSON);
        WebFluxStreamableServerTransportProvider transport = WebFluxStreamableServerTransportProvider.builder()
                .jsonMapper(mapper).messageEndpoint(PATH).build();
        McpSchema.Tool tool = McpSchema.Tool.builder("probe.status", Map.of("type", "object", "properties", Map.of()))
                .description("Synthetic phase-0 status").build();
        McpServer.async(transport).serverInfo("arte-phase0", "1").jsonMapper(mapper)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .toolCall(tool, (exchange, request) -> Mono.just(
                        McpSchema.CallToolResult.builder().addTextContent("arte-phase0-ok").build()))
                .build();

        Map<String, Object> metadata = Map.of("resource", resource, "authorization_servers", List.of(issuer),
                "scopes_supported", List.of(SCOPE));
        var routes = RouterFunctions.route()
                .GET(METADATA, request -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(JSON.writeValueAsString(metadata)))
                .GET("/health", request -> ServerResponse.ok().bodyValue("ready"))
                .build().andOther(transport.getRouterFunction());
        var handler = WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(routes))
                .filter((exchange, chain) -> {
                    if (!PATH.equals(exchange.getRequest().getPath().value())) {
                        return chain.filter(exchange);
                    }
                    String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
                    HttpStatus status = check(authorization, key, issuer, resource);
                    if (status == HttpStatus.OK) {
                        HttpHeaders headers = exchange.getRequest().getHeaders();
                        if ("2025-11-25".equals(headers.getFirst("MCP-Protocol-Version"))) {
                            System.out.println("Negotiated: 2025-11-25, MCP session present: " + headers.containsHeader("Mcp-Session-Id"));
                        }
                        return chain.filter(exchange);
                    }
                    var response = exchange.getResponse();
                    response.setStatusCode(status);
                    response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer resource_metadata=\"" + origin + METADATA
                            + "\", scope=\"" + SCOPE + "\"" + (status == HttpStatus.FORBIDDEN ? ", error=\"insufficient_scope\"" : ""));
                    return response.setComplete();
                }).build();
        var listener = HttpServer.create().host(host).port(port)
                .handle(new ReactorHttpHandlerAdapter(handler)).bindNow();
        Runtime.getRuntime().addShutdownHook(new Thread(listener::disposeNow));
        System.out.println("Ready; WebFlux MCP revisions: " + transport.protocolVersions());
        new CountDownLatch(1).await();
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
            var decoder = Base64.getUrlDecoder();
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(key);
            signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!signature.verify(decoder.decode(parts[2]))) {
                return HttpStatus.UNAUTHORIZED;
            }
            JsonNode header = JSON.readTree(decoder.decode(parts[0]));
            JsonNode claims = JSON.readTree(decoder.decode(parts[1]));
            if (!"RS256".equals(header.path("alg").asString()) || !"at+jwt".equals(header.path("typ").asString())
                    || !issuer.equals(claims.path("iss").asString()) || !resource.equals(claims.path("aud").asString())
                    || !claims.path("exp").isIntegralNumber() || claims.path("exp").asLong() <= Instant.now().getEpochSecond()) {
                return HttpStatus.UNAUTHORIZED;
            }
            return SCOPE.equals(claims.path("scope").asString()) ? HttpStatus.OK : HttpStatus.FORBIDDEN;
        } catch (GeneralSecurityException | RuntimeException invalid) {
            return HttpStatus.UNAUTHORIZED;
        }
    }
}
