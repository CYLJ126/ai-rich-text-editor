package com.arte.ai.infrastructure.provider;

import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.core.pojo.reference.DefinitionRef;

import java.net.URI;
import java.util.Set;

/**
 * 对齐审核发布、发现与外发的独立生图连接、协议和精确模型。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
public final class ImageGenerationRoute {
    public static final DefinitionRef OPENAI_PROTOCOL = new DefinitionRef("protocol", "openai-image-http", "v1");
    public static final DefinitionRef QWEN_PROTOCOL = new DefinitionRef("protocol", "dashscope-image-http", "v1");
    private static final URI OPENAI = URI.create("https://api.openai.com/v1");
    private static final URI QWEN_CHINA = URI.create("https://maas.qianwenaiapi.com/api/v1");
    private static final Set<String> OPENAI_MODELS = Set.of("gpt-image-2.5-flare-2026-09-08", "gpt-image-2.6-flare");
    private static final Set<String> QWEN_MODELS = Set.of("qwen-image-3.0", "qwen-image-3.0-pro");

    private ImageGenerationRoute() {
    }

    public static boolean supports(ResolvedBinding binding, ConnectionDefinition connection) {
        return binding.capability().kind() == CapabilityDescriptor.Kind.MEDIA && binding.connection().equals(connection.definition())
                && supports(connection, binding.remoteOperation());
    }

    public static boolean supports(ConnectionDefinition connection, String model) {
        if (model == null) return false;
        URI endpoint = connection.endpoint();
        if ("openai".equals(connection.providerId())) {
            return OPENAI_MODELS.contains(model) && OPENAI_PROTOCOL.equals(connection.protocol()) && OPENAI.equals(endpoint);
        }
        return "qwen".equals(connection.providerId()) && QWEN_MODELS.contains(model) && QWEN_PROTOCOL.equals(connection.protocol())
                && (QWEN_CHINA.equals(endpoint) || endpoint.toString().matches(
                "https://(?:dashscope(?:-intl)?\\.aliyuncs\\.com|[a-z0-9-]+\\.(?:cn-beijing|ap-southeast-1|us-east-1|cn-hongkong|eu-central-1|ap-northeast-1)\\.maas\\.aliyuncs\\.com)/api/v1"));
    }

    public static boolean mediaProtocol(DefinitionRef protocol) {
        return OPENAI_PROTOCOL.equals(protocol) || QWEN_PROTOCOL.equals(protocol);
    }
}
