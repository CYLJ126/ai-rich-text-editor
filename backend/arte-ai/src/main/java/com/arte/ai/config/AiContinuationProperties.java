package com.arte.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 与模型凭据分离的 SM4-GCM 密钥环，密钥值由部署环境注入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 17:13 ✾
 */
@ConfigurationProperties("arte.ai-continuation")
public record AiContinuationProperties(String activeKeyId, Map<String, String> keys) {

    public AiContinuationProperties {
        keys = keys == null ? Map.of() : Map.copyOf(keys);
        if ((activeKeyId != null || !keys.isEmpty()) && (activeKeyId == null || !keys.containsKey(activeKeyId))) {
            throw new IllegalArgumentException("Provider continuation requires an active key in its key ring");
        }
    }

    @Override
    public String toString() {
        return "AiContinuationProperties[redacted]";
    }
}
