package com.arte.app.platform.article;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 文章 OAuth MCP 入口的可信发行者与公开资源地址。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@ConfigurationProperties("arte.article.mcp.oauth")
public record ArticleMcpOAuthProperties(boolean enabled, URI issuer, URI jwkSetUri) {
    public static final String PATH = "/mcp/article";
    public static final String PUBLIC_PATH = "/arte" + PATH;
    public static final String METADATA_PATH = "/.well-known/oauth-protected-resource" + PUBLIC_PATH;
    public static final String READ_SCOPE = "mcp:article:read";

    public ArticleMcpOAuthProperties {
        if (enabled) {
            requireHttps(issuer);
            if (!issuer.toString().equals("https://" + issuer.getRawAuthority())) {
                throw new IllegalArgumentException("Article MCP issuer requires a canonical HTTPS origin");
            }
            if (jwkSetUri == null) {
                jwkSetUri = URI.create(issuer + "/oauth2/jwks");
            }
            requireHttps(jwkSetUri);
        }
    }

    private static void requireHttps(URI uri) {
        if (uri == null || !"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Article MCP authorization URLs require HTTPS");
        }
    }

    public String resource() {
        return issuer + PUBLIC_PATH;
    }

    public String metadata() {
        return issuer + METADATA_PATH;
    }
}
