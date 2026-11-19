package com.arte.ainew.spi.persistence;

import com.arte.ainew.pojo.tool.ToolOutcomeCheck;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 工具核对的归属读取与容量受限领取，领取仅授权查询原操作。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 07:47 ✾
 */
public interface ToolOutcomeClaimStore {
    Mono<List<ToolOutcomeCheck.Claim>> claim(String workerId, int limit);

    Mono<ToolOutcomeCheck.Case> find(ExecutionOwner owner, String invocationId);
}
