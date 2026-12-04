package com.arte.auth;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 首个无人值守目录客户端固定绑定一个租户与工作空间。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@ConfigurationProperties("arte.oauth.catalog")
record CatalogAuthorizationSettings(boolean enabled, String tenantId, String workspaceId, Path secretFile) {
    static final String CLIENT = "arte-catalog-check";
    static final String SCOPE = "mcp:article-catalog:read";
    static final String PATH = "/arte/mcp/article-catalog";

    CatalogAuthorizationSettings {
        if (enabled && (!identifier(tenantId) || !identifier(workspaceId) || secretFile == null)) {
            throw new IllegalArgumentException("Catalog client requires one workspace and a client secret file");
        }
    }

    private static boolean identifier(String value) {
        return value != null && !value.isBlank() && value.length() <= 256 && value.equals(value.strip());
    }
}
