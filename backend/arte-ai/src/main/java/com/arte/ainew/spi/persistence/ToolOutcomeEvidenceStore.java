package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.tool.ToolOutcomeCheck;
import com.arte.ainew.pojo.tool.ToolOutcomeEvidence;
import reactor.core.publisher.Mono;

/**
 * 提交持租约的工具核对证据，已确认的结果与调用终态同事务保存。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:52 ✾
 */
public interface ToolOutcomeEvidenceStore {
    Mono<Boolean> finish(ToolOutcomeCheck.Claim claim, ToolOutcomeEvidence evidence, String reason, boolean needsReview);
}
