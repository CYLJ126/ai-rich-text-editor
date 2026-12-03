package com.arte.ai.spi.vision;

import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.generation.VisionInput;
import com.arte.core.pojo.reference.ArtifactRef;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * 会话图片的受权读取端口。外发编码只在网关单次订阅内持有。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:00 ✾
 */
public interface ChatImages {
    boolean enabled();

    /**
     * 来自聊天命令的图片草稿与内容版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 13:00 ✾
     */
    record Draft(String id, long version, boolean generated, boolean allowConversion) {
        public Draft(String id, long version) {
            this(id, version, false, false);
        }
    }

    Mono<ArtifactRef> draft(ExecutionContext context, String conversationId, Draft source);

    Mono<VisionInput> resolve(ExecutionContext context, String conversationId, List<ArtifactRef> direct,
                              List<ArtifactRef> dependencies, String model);

    Mono<Map<ArtifactRef, String>> payload(ExecutionContext context, VisionInput input);

    Mono<Void> authorize(ExecutionContext context, VisionInput input);
}
