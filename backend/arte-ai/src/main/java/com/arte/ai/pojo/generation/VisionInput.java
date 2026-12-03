package com.arte.ai.pojo.generation;

import com.arte.core.pojo.reference.ArtifactRef;

import java.io.Serializable;
import java.util.List;

/**
 * 冻结视觉调用的原图、外发派生图及可撤权的历史依赖。
 * 调用快照只存引用、摘要和输入上界。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:00 ✾
 */
public record VisionInput(String conversationId, List<Image> images, List<ArtifactRef> dependencies,
                          long imageTokens) implements Serializable {

    public VisionInput {
        images = List.copyOf(images);
        dependencies = List.copyOf(dependencies);
    }

    /**
     * 协议发送的派生版本与会话原图一一关联。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 13:00 ✾
     */
    public record Image(ArtifactRef original, ArtifactRef derivative) implements Serializable {
    }

    public static boolean supportsModel(String provider, String model) {
        return switch (provider) {
            case "deepseek" -> "deepseek-flash".equals(model);
            case "qwen" -> "qwen4-max".equals(model);
            case "openai" -> "gpt-5.4-mini-2026-03-17".equals(model);
            default -> false;
        };
    }

    public static int maximumImageTokens(String model) {
        return switch (model) {
            case "deepseek-flash" -> 1024;
            // 固定 detail=low，最多 2560 个视觉 token，另有两个图片边界 token。
            case "qwen4-max" -> 2562;
            // Responses 固定 detail=high，最多 2500 个 patch，倍率 1.2。
            case "gpt-5.4-mini-2026-03-17" -> 3000;
            default -> 0;
        };
    }
}
