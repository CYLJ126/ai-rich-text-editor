package com.arte.ainew.serialization;

import com.arte.ainew.pojo.tool.ToolBindingSettings;
import com.arte.ainew.pojo.tool.ToolDefinitionRevision;
import com.arte.ainew.pojo.tool.ToolExecutionPolicy;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;

import java.net.URI;
import java.util.Map;
import java.util.Set;

/**
 * 绑定语义摘要；集合先排序，保存层配置与最终配置分别摘要。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/18 10:41
 */
public final class ToolBindingDigests {
    private ToolBindingDigests() {
    }

    public static Object settings(ToolBindingSettings value) {
        return CanonicalJson.fields("tool", value.tool(), "versionPolicy", value.versionPolicy(), "name", value.name(),
                "enabled", value.enabled(), "configuration", value.configuration(), "secrets", value.secrets(),
                "policy", value.policy(), "networkOrigins", value.networkOrigins() == null ? null
                        : value.networkOrigins().stream().map(Object::toString).sorted().toList());
    }

    public static String resolution(DefinitionRef revision, ExecutionOwner owner, ToolDefinitionRevision tool, String contract,
                                    String configuration, ToolExecutionPolicy policy, Set<URI> origins, Map<String, DefinitionRef> secrets) {
        return CanonicalJson.digest(CanonicalJson.fields("format", "tool-binding-plan-v1", "revision", revision, "owner", owner,
                "tool", tool.tool().definition(), "toolChecksum", tool.tool().checksum(), "provider", tool.provider(),
                "target", tool.target(), "contract", contract, "configurationDigest", configuration, "policy", policy,
                "origins", origins.stream().map(Object::toString).sorted().toList(), "secrets", secrets));
    }
}
