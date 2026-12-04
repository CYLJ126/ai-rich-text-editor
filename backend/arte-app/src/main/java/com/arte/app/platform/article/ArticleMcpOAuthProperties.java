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
public record ArticleMcpOAuthProperties(boolean enabled, URI issuer, URI jwkSetUri, boolean catalogEnabled, boolean toolsEnabled) {
    public static final String PATH = "/mcp/article";
    public static final String PUBLIC_PATH = "/arte" + PATH;
    public static final String METADATA_PATH = "/.well-known/oauth-protected-resource" + PUBLIC_PATH;
    public static final String READ_SCOPE = "mcp:article:read";
    public static final String CATALOG_PATH = "/mcp/article-catalog";
    public static final String CATALOG_METADATA_PATH = "/.well-known/oauth-protected-resource/arte" + CATALOG_PATH;
    public static final String CATALOG_SCOPE = "mcp:article-catalog:read";
    public static final String TOOL_PATH = "/mcp/tools";
    public static final String TOOL_METADATA_PATH = "/.well-known/oauth-protected-resource/arte" + TOOL_PATH;
    public static final String TOOL_SCOPE = "mcp:tools:invoke";
    public static final String TOOL_CLIENT = "arte-inspector-tools";

    public ArticleMcpOAuthProperties {
        if (enabled || catalogEnabled || toolsEnabled) {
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

    public String resource(String path) {
        return issuer + "/arte" + path;
    }
}
