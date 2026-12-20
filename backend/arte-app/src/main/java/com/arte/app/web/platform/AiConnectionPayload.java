package com.arte.app.web.platform;

import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ModelRouteKey;
import com.arte.app.platform.ai.AiControlData.CatalogView;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.reference.DefinitionRef;

import java.util.List;

/**
 * 页面管理连接的公开视图，不返回平台凭据引用，更不返回密钥。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/01 13:50 ✾
 */
public final class AiConnectionPayload {

    private AiConnectionPayload() {
    }

    public record Connection(DefinitionRef reference, String providerId, DefinitionRef protocol, String endpoint,
                             String state, boolean connectionEnabled, boolean versionEnabled,
                             long connectTimeoutSeconds, long responseTimeoutSeconds,
                             int maxResponseBytes) {
    }

    public record View(long version, boolean initialized, List<Connection> connections, List<String> allowedOrigins,
                       List<ModelRouteKey> routes,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       String tenantId) {
        public View(long version, boolean initialized, List<Connection> connections, List<String> allowedOrigins, List<ModelRouteKey> routes) {
            this(version, initialized, connections, allowedOrigins, routes, null);
        }

        public View scopedTo(String tenant) {
            return new View(version, initialized, connections, allowedOrigins, routes, tenant);
        }
        public static View from(CatalogView view, List<String> origins) {
            return from(view, origins, List.of());
        }

        public static View from(CatalogView view, List<String> origins, List<ModelRouteKey> routes) {
            var catalog = view.catalog();
            return new View(view.version(), catalog != null, catalog == null ? List.of() : catalog.connections().stream()
                    .map(c -> new Connection(c.definition(), c.providerId(), c.protocol(), c.endpoint().toASCIIString(),
                            catalog.connectionDisabled(c) ? ConnectionDefinition.State.DISABLED.name() : ConnectionDefinition.State.ENABLED.name(),
                            !catalog.disabledConnections().contains(c.definition().id()),
                            catalog.connectionVersionEnabled(c),
                            c.connectTimeout().toSeconds(), c.responseTimeout().toSeconds(), c.maxResponseBytes())).toList(), origins, routes);
        }

        public static CommandReceipt<View> receipt(CommandReceipt<CatalogView> value, List<String> origins, List<ModelRouteKey> routes) {
            return new CommandReceipt<>(value.operationId(), value.status(), value.delivery(), from(value.value(), origins, routes),
                    value.resultVersion(), value.acceptedAt(), value.completedAt());
        }
    }
}
