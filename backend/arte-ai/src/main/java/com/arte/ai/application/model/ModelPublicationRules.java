package com.arte.ai.application.model;

import com.arte.ai.pojo.control.*;
import com.arte.ai.pojo.model.ModelPublication;
import com.arte.ai.pojo.model.ModelPublications;
import com.arte.ai.pojo.model.ModelResourceVersion;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.reference.DefinitionRef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 发布标识、不可变定义和版本证据的共用校验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 09:40 ✾
 */
public final class ModelPublicationRules {

    private ModelPublicationRules() {
    }

    /**
     * 从稳定资源派生专属绑定命名空间，客户端不能选择该值。
     */
    public static String family(ResourceRef resource) {
        return "resource-" + DefaultCommandExecutor.digest(List.of(resource.tenantId(), resource.resourceId()));
    }

    public static DefinitionRef binding(ResourceRef resource, long version) {
        return new DefinitionRef("binding", family(resource), "v" + version);
    }

    /**
     * 同空间目录合并只追加不可变定义，绝不覆盖原授权和预算。
     */
    public static ControlConfiguration mergeDefinitions(ControlConfiguration base, List<ModelPublication> publications) {
        Map<DefinitionRef, CapabilityDescriptor> capabilities = index(base.capabilities(), CapabilityDescriptor::definition);
        Map<DefinitionRef, ResolvedBinding> bindings = index(base.bindings(), ResolvedBinding::definition);
        Map<DefinitionRef, ConnectionDefinition> connections = index(base.connections(), ConnectionDefinition::definition);
        Map<DefinitionRef, ControlConfiguration.Rate> rates = index(base.rates(), ControlConfiguration.Rate::definition);
        for (ModelPublication publication : publications) {
            put(capabilities, publication.binding().capability().definition(), publication.binding().capability());
            put(bindings, publication.binding().definition(), publication.binding());
            put(connections, publication.connection().definition(), publication.connection());
            RateDefinition rate = publication.rate();
            put(rates, rate.definition(), new ControlConfiguration.Rate(rate.definition(), rate.inputPerMillion(),
                    rate.outputPerMillion(), rate.toolPerCall(), rate.image()));
        }
        return new ControlConfiguration(base.enabled(), base.releaseRef(), base.limits(), base.grants(),
                List.copyOf(capabilities.values()), List.copyOf(bindings.values()), List.copyOf(connections.values()), List.copyOf(rates.values()), base.budgets());
    }

    private static <T> Map<DefinitionRef, T> index(List<T> values, Function<T, DefinitionRef> key) {
        Map<DefinitionRef, T> result = new LinkedHashMap<>();
        for (T value : values) {
            put(result, key.apply(value), value);
        }
        return result;
    }

    private static <T> void put(Map<DefinitionRef, T> values, DefinitionRef key, T value) {
        T old = values.putIfAbsent(key, value);
        if (old != null && !old.equals(value)) {
            throw error(PlatformErrorCodeEnum.IDENTITY_CONFLICT);
        }
    }

    public static ModelResourceVersion requireVersion(ModelPublications.Release release, ModelResourceVersion version) {
        if (!version.resource().equals(release.resource()) || version.publication().source() != ModelPublication.Source.RESOURCE
                || !version.publication().binding().definition().equals(release.binding())
                || !Objects.equals(version.publication().planRef(), release.planRef()) || version.publication().credentialKind() != release.credentialKind()
                || !Objects.equals(version.publication().connection().credential(), release.secret())
                || !Objects.equals(version.publication().catalogRevision(), release.catalogRevision())
                || (version.publication().binding().contextWindowTokens() == null ? release.maxOutputTokens() != 0
                : release.maxOutputTokens() < 1 || version.publication().binding().contextWindowTokens() <= release.maxOutputTokens())
                || !version.linkedBy().equals(release.publishedBy()) || !version.linkedAt().equals(release.publishedAt())
                || !release.binding().id().equals(family(release.resource()))) {
            throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
        }
        return version;
    }

    public static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "personal-model");
    }
}
