package com.arte.ai.spi.persistence;

import com.arte.ai.pojo.automation.Automation.Run;
import com.arte.ai.pojo.automation.WritingSkill.State;
import com.arte.ai.pojo.automation.WritingSkill.Version;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * 保存固定 Skill 版本和归属内的自动化任务检查点。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 10:31 ✾
 */
public interface AutomationStateStore {
    <T> Mono<T> required(Supplier<Mono<T>> work);

    Mono<Version> skill(ExecutionOwner owner, DefinitionRef reference, boolean lock);

    Mono<List<Version>> skills(ExecutionOwner owner);

    Mono<Long> lastVersion(ExecutionOwner owner, String id);

    Mono<Boolean> insertSkill(ExecutionOwner owner, Version version);

    Mono<Boolean> changeSkill(ExecutionOwner owner, Version version, State expected);

    Mono<Run> run(ExecutionOwner owner, String id);

    Mono<List<Run>> recent(ExecutionOwner owner, String resourceType, String resourceId);

    Mono<List<Run>> recentChapterReviews(ExecutionOwner owner, String resourceType, String resourceId);

    Mono<Boolean> insertRun(ExecutionOwner owner, Run run, Instant now);

    Mono<Boolean> updateRun(ExecutionOwner owner, Run run, long expected, Instant now);
}
