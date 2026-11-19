package com.arte.ainew.application.execution;

import com.arte.ainew.config.NewAiSchedulingProperties;
import com.arte.ainew.pojo.execution.OutboxMessage.WorkClass;
import com.arte.core.pojo.platform.ExecutionOwner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.arte.ainew.application.execution.DispatchSchedulingException.Reason.PLAN_REQUIRED;

/**
 * 在一次调度事务内分配分类领取顺序，只有实际领取成功才消耗容量并推进空间游标。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 18:11 ✾
 */
public final class DispatchClaimOrder {
    private final NewAiSchedulingProperties policy;
    private final WorkClass type;
    private final Map<String, List<Candidate>> candidates = new TreeMap<>();
    private final Map<String, Integer> activeBySpace = new HashMap<>();
    private final Map<String, Integer> activeByProvider = new HashMap<>();
    private final List<String> spaces;
    private int activeClass;
    private int position;
    private String lastClaimedSpace;

    public DispatchClaimOrder(NewAiSchedulingProperties policy, WorkClass type, List<Candidate> ready, List<Permit> active, String cursor) {
        this.policy = policy;
        this.type = type;
        for (var permit : active) {
            if (permit.workClass().equals(type.name())) activeClass++;
            activeBySpace.merge(permit.spaceKey(), 1, Integer::sum);
            activeByProvider.merge(permit.providerKey(), 1, Integer::sum);
        }
        for (var row : ready) {
            if (row.spaceKey().isEmpty() || row.providerKey().isEmpty()) throw new DispatchSchedulingException(PLAN_REQUIRED);
            candidates.computeIfAbsent(row.spaceKey(), ignored -> new ArrayList<>()).add(row);
        }
        spaces = new ArrayList<>();
        candidates.keySet().stream().filter(key -> cursor == null || key.compareTo(cursor) > 0).forEach(spaces::add);
        candidates.keySet().stream().filter(key -> cursor != null && key.compareTo(cursor) <= 0).forEach(spaces::add);
    }

    public Candidate next() {
        for (int visited = 0; visited < spaces.size(); visited++) {
            var group = candidates.get(spaces.get(position));
            var available = group.stream().filter(this::fits).findFirst();
            if (available.isPresent()) {
                var candidate = available.get();
                group.remove(candidate);
                return candidate;
            }
            advance();
        }
        return null;
    }

    public void claimed(Candidate row) {
        if (!row.finished()) {
            activeClass++;
            activeBySpace.merge(row.spaceKey(), 1, Integer::sum);
            activeByProvider.merge(row.providerKey(), 1, Integer::sum);
        }
        lastClaimedSpace = row.spaceKey();
        advance();
    }

    public String lastClaimedSpace() {
        return lastClaimedSpace;
    }

    private void advance() {
        position = (position + 1) % spaces.size();
    }

    private boolean fits(Candidate row) {
        return row.finished() || activeClass < policy.cluster(type)
                && activeBySpace.getOrDefault(row.spaceKey(), 0) < policy.workspaceConcurrency()
                && activeByProvider.getOrDefault(row.providerKey(), 0) < policy.providerConcurrency();
    }

    /**
     * 待领取工作项的稳定执行归属和容量维度。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:11 ✾
     */
    public record Candidate(String messageKey, String executionId, ExecutionOwner owner, String spaceKey, String providerKey, boolean finished) {
    }

    /**
     * 尚有效的许可占用的分类、空间和提供者容量。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 18:11 ✾
     */
    public record Permit(String workClass, String spaceKey, String providerKey) {
    }
}
