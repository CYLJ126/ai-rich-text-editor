package com.arte.ainew.pojo.generation;

import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ModelRouteKey;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.pojo.reference.DefinitionRef;

import java.io.Serializable;
import java.util.Objects;

/**
 * 由内部 Run 提供的续传引用。原始材料及当前授权由受保护的存储边界核验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 16:42 ✾
 */
public record ProviderContinuationRef(ModelRouteKey route, String invocationId, String attemptId,
                                      DefinitionRef material) implements Serializable {

    public ProviderContinuationRef {
        ContractChecks.require(Objects.requireNonNull(route, "route").kind() == CapabilityDescriptor.Kind.GENERATION,
                "Continuation requires a generation route");
        ContractChecks.id(invocationId, "invocationId");
        ContractChecks.id(attemptId, "attemptId");
        Objects.requireNonNull(material, "material").requireType("provider-continuation");
    }

    public static ProviderContinuationRef of(ModelRouteKey route, String invocationId, String attemptId) {
        return new ProviderContinuationRef(route, invocationId, attemptId, new DefinitionRef("provider-continuation",
                CanonicalJson.key("provider-continuation-v1", invocationId, attemptId), "v1"));
    }
}
