package com.arte.ai.pojo.media;

import com.arte.ai.common.execution.RemoteTaskRef;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.pojo.execution.Usage;
import com.arte.core.pojo.reference.ArtifactRef;

import java.io.Serializable;
import java.util.List;
import java.util.Objects;

/**
 * 媒体生成结果
 * <p>
 * 产物完成与异步远端任务受理分开；供应商临时链接需经校验与转存才能成为 Completed 产物。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 22:01 ✾
 */
public sealed interface MediaResult extends Serializable permits MediaResult.Completed, MediaResult.Pending {
    record Completed(List<ArtifactRef> artifacts, Usage usage,
                     @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                     Integer reportedImages) implements MediaResult {
        public Completed(List<ArtifactRef> artifacts, Usage usage) {
            this(artifacts, usage, null);
        }
        public Completed {
            artifacts = ContractChecks.list(artifacts, "artifacts", 1, ContractChecks.MAX_PARTS);
            Objects.requireNonNull(usage, "usage");
            if (reportedImages != null) {
                ContractChecks.range(reportedImages, "reportedImages", 1, ContractChecks.MAX_PARTS);
            }
        }
    }

    record Pending(RemoteTaskRef task) implements MediaResult {
        public Pending {
            Objects.requireNonNull(task, "task");
            ContractChecks.require(!task.state().terminal(), "Pending media task cannot already be terminal");
        }
    }
}
