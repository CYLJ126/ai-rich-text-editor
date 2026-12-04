package com.arte.auth;

import java.net.URI;
import java.nio.file.Path;
import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 首期授权服务的发行者、资源及预注册客户端配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@ConfigurationProperties("arte.oauth")
record AuthorizationSettings(URI issuer, String clientId, URI callback, Path signingJwk, ZoneId rbacSessionZone) {
    static final String SCOPE = "mcp:article:read";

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
        if (clientId == null || !clientId.matches("[a-zA-Z0-9._-]{1,100}") || signingJwk == null || rbacSessionZone == null) {
            throw new IllegalArgumentException("OAuth client ID and signing key file are required");
        }
    }

    String resource() {
        return issuer + "/arte/mcp/article";
    }
}
