package com.arte.auth;

import java.net.URI;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 首期授权服务的发行者、资源及预注册客户端配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@ConfigurationProperties("arte.oauth")
record AuthorizationSettings(URI issuer, String clientId, URI callback, Path signingJwk, ZoneId rbacSessionZone, boolean toolsEnabled) {
    static final String SCOPE = "mcp:article:read";
    static final String TOOL_CLIENT = "arte-inspector-tools";
    static final String TOOL_SCOPE = "mcp:tools:invoke";

    AuthorizationSettings {
        if (issuer == null || !"https".equals(issuer.getScheme()) || issuer.getHost() == null
                || issuer.getRawUserInfo() != null || !issuer.toString().equals("https://" + issuer.getRawAuthority())) {
            throw new IllegalArgumentException("OAuth issuer must be an HTTPS origin");
        }
        if (callback == null || !"http".equals(callback.getScheme()) || !"127.0.0.1".equals(callback.getHost())
                || callback.getPort() < 1 || !"/oauth/callback".equals(callback.getRawPath())
                || callback.getRawUserInfo() != null || callback.getRawQuery() != null || callback.getRawFragment() != null) {
            throw new IllegalArgumentException("OAuth client requires an exact Inspector loopback callback");
        }
        if (clientId == null || !clientId.matches("[a-zA-Z0-9._-]{1,100}") || TOOL_CLIENT.equals(clientId)
                || signingJwk == null || rbacSessionZone == null) {
            throw new IllegalArgumentException("OAuth client ID and signing key file are required");
        }
    }

    List<InteractiveResource> resources() {
        InteractiveResource article = new InteractiveResource(clientId, issuer + "/arte/mcp/article", SCOPE, "授予文章访问权限",
                "MCP Inspector 请求读取所选工作空间中允许外发的文章与集合。");
        if (!toolsEnabled) {
            return List.of(article);
        }
        return List.of(article, new InteractiveResource(TOOL_CLIENT, issuer + "/arte/mcp/tools", TOOL_SCOPE, "授予文本统计权限",
                "MCP Inspector 请求在所选工作空间使用本地工具统计本次提交文本的 Unicode 码点数。"));
    }

    InteractiveResource resource(String client, Object resource, Set<String> scopes) {
        return resources().stream().filter(item -> item.client().equals(client) && item.uri().equals(resource)
                && Set.of(item.scope()).equals(scopes)).findFirst().orElse(null);
    }

    record InteractiveResource(String client, String uri, String scope, String title, String description) {}
}
