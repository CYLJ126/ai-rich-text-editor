package com.arte.ai.pojo.media;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.execution.CapabilityInput;
import com.arte.core.pojo.reference.ArtifactRef;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Objects;

/**
 * 媒体生成请求参数
 * <p>
 * 媒体生成最小输入，不要求当前启用媒体执行；新增专有参数应类型化并受能力／Schema 校验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 22:01 ✾
 */
public record MediaRequest(MediaKind mediaKind, String prompt,
                           List<ArtifactRef> references,
                           @JsonInclude(JsonInclude.Include.NON_NULL) ImageOptions image) implements CapabilityInput {
    public enum MediaKind {IMAGE, AUDIO, VIDEO}

    public MediaRequest(MediaKind mediaKind, String prompt, List<ArtifactRef> references) {
        this(mediaKind, prompt, references, null);
    }

    public MediaRequest {
        Objects.requireNonNull(mediaKind, "mediaKind");
        ContractChecks.text(prompt, "prompt", ContractChecks.MAX_TEXT_CHARS);
        references = ContractChecks.list(references, "references", 0, ContractChecks.MAX_PARTS);
        if (image != null) {
            ContractChecks.require(mediaKind == MediaKind.IMAGE && references.isEmpty(), "Text-to-image cannot use references");
            ContractChecks.text(prompt, "prompt", 800);
        }
    }

    @Override
    public CapabilityDescriptor.Kind kind() {
        return CapabilityDescriptor.Kind.MEDIA;
    }

    /**
     * 首期一张静态图的受审规格。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 13:25 ✾
     */
    public record ImageOptions(String size, String quality, String outputFormat) implements java.io.Serializable {
        public ImageOptions {
            ContractChecks.require("1024x1024".equals(size) && "standard".equals(quality)
                    && "png".equals(outputFormat), "Unsupported image specification");
        }
    }
}
