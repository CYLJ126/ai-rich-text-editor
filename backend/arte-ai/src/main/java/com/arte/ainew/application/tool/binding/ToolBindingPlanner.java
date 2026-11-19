package com.arte.ainew.application.tool.binding;

import com.arte.ainew.application.tool.schema.ToolSchemaValidator;
import com.arte.ainew.pojo.tool.ToolBindingResolution;
import com.arte.ainew.pojo.tool.ToolBindingResult;
import com.arte.ainew.pojo.tool.ToolBindingSettings;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.ainew.pojo.tool.ToolRelease;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolBindingDigests;
import com.arte.ainew.serialization.ToolCatalogDigests;
import com.arte.ainew.serialization.ToolReleaseDigests;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.pojo.value.StructuredValue;

import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import static com.arte.ainew.pojo.tool.ToolBindingResult.Rejection.*;

/**
 * 从已核验的绑定修订和固定发布材料生成确定性的工具执行方案。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:13 ✾
 */
public final class ToolBindingPlanner {
    private static final int MAX_RECORD_BYTES = 1_000_000;
    private final ToolSchemaValidator schemas = new ToolSchemaValidator();
    private final ToolExecutionPolicy serverLimits;
    private final ExecutionRecordCodec codec;

    public ToolBindingPlanner(ToolExecutionPolicy serverLimits, ExecutionRecordCodec codec) {
        this.serverLimits = serverLimits;
        this.codec = codec;
    }

    public ToolBindingResult<ToolBindingResolution> plan(ExecutionOwner owner, DefinitionRef revision, long currentVersion,
                                                        ToolBindingSettings settings, ToolRelease release, ToolCatalogStore.Batch artifacts,
                                                        Consumer<ToolCatalogStore.Batch> onArtifacts) {
        if (!settings.secrets().isEmpty()) return ToolBindingResult.rejected(SECRET_UNSUPPORTED, currentVersion);
        var tool = artifacts.tools().getFirst();
        String contract = ToolReleaseDigests.contract(tool, artifacts.providers().getFirst(), artifacts.schemas());
        if (!contract.equals(release.publication().contractDigest()))
            throw new IllegalStateException("Published contract integrity failure");
        onArtifacts.accept(artifacts);
        var origins = tool.tool().risk().allowedNetworkOrigins();
        if (settings.networkOrigins() != null) {
            if (!origins.containsAll(settings.networkOrigins())) return ToolBindingResult.rejected(NETWORK_NOT_ALLOWED, currentVersion);
            origins = settings.networkOrigins();
        }
        ToolExecutionPolicy policy;
        try {
            policy = ToolBindingConstraints.intersect(ToolBindingConstraints.intersect(tool.tool().defaultPolicy(), settings.policy()), serverLimits);
        } catch (IllegalArgumentException conflict) {
            return ToolBindingResult.rejected(POLICY_CONFLICT, currentVersion);
        }
        StructuredValue.ObjectValue configuration;
        try {
            configuration = ToolBindingConstraints.merge(tool.tool().defaultConfiguration(), settings.configuration());
            var schema = artifacts.schemas().stream().filter(value -> value.definition().equals(tool.tool().configurationSchema())).findFirst().orElseThrow();
            if (!schemas.compile(schema.definition(), schema.document(), ToolSchemaValidator.Purpose.CONFIGURATION)
                    .validate(configuration, Math.min(MAX_RECORD_BYTES, serverLimits.maxInputBytes())).valid())
                return ToolBindingResult.rejected(CONFIGURATION_INVALID, currentVersion);
        } catch (IllegalArgumentException invalid) {
            return ToolBindingResult.rejected(CONFIGURATION_INVALID, currentVersion);
        }
        String configurationDigest = ToolCatalogDigests.configuration(configuration);
        String digest = ToolBindingDigests.resolution(revision, owner, tool, contract, configurationDigest, policy, origins, settings.secrets());
        var resolution = new ToolBindingResolution(new DefinitionRef("binding", revision.id(), "p1-" + digest), revision, owner, tool,
                contract, configuration, configurationDigest, policy, origins, settings.secrets());
        if (CanonicalJson.normalize(codec.encode(resolution)).getBytes(StandardCharsets.UTF_8).length > MAX_RECORD_BYTES)
            return ToolBindingResult.rejected(CONFIGURATION_INVALID, currentVersion);
        return ToolBindingResult.success(resolution, currentVersion);
    }
}
