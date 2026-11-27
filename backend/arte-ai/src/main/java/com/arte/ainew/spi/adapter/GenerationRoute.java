package com.arte.ainew.spi.adapter;

import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ModelRouteKey;

import java.util.Objects;

/**
 * 在装配边界保持供应商 DTO、协议帧与运行句柄的类型一致。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 16:42 ✾
 */
public record GenerationRoute<Q, S, H>(GenerationProviderAdapter<Q, S> provider, ProtocolAdapter<Q, S, H> protocol,
                                       ConnectionRuntime<H> runtime) {

    public GenerationRoute {
        if (Objects.requireNonNull(provider, "provider").kind() != CapabilityDescriptor.Kind.GENERATION) {
            throw new IllegalArgumentException("Generation route requires a generation provider");
        }
        Objects.requireNonNull(protocol, "protocol");
        Objects.requireNonNull(runtime, "runtime");
    }

    public ModelRouteKey key() {
        return new ModelRouteKey(provider.providerId(), protocol.definition(), provider.kind());
    }
}
