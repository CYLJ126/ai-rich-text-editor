package com.arte.ainew.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 与模型凭据分离的 SM4-GCM 密钥环，密钥值由部署环境注入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/27 17:13 ✾
 */
@ConfigurationProperties("arte.ai-new-continuation")
public record NewAiContinuationProperties(String activeKeyId, Map<String, String> keys) {

    public NewAiContinuationProperties {
        keys = keys == null ? Map.of() : Map.copyOf(keys);
    }

    @Override
    public String toString() {
        return "NewAiContinuationProperties[redacted]";
    }
}
