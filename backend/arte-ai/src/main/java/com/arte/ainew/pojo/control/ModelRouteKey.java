package com.arte.ainew.pojo.control;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.core.pojo.reference.DefinitionRef;

import java.io.Serializable;
import java.util.Objects;

/**
 * 固定供应商、协议契约版本和能力类别的本地模型路由。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 16:42 ✾
 */
public record ModelRouteKey(String providerId, DefinitionRef protocol,
                            CapabilityDescriptor.Kind kind) implements Serializable {

    public ModelRouteKey {
        ContractChecks.id(providerId, "providerId");
        Objects.requireNonNull(protocol, "protocol").requireType("protocol");
        Objects.requireNonNull(kind, "kind");
    }

    public static ModelRouteKey forConnection(ConnectionDefinition connection, CapabilityDescriptor.Kind kind) {
        return new ModelRouteKey(connection.providerId(), connection.protocol(), kind);
    }
}
