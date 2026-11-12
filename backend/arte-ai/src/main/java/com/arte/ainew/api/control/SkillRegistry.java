package com.arte.ainew.api.control;

import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.pojo.automation.WritingSkill;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 当前主体在执行空间内管理和解析不可变的 Skill 版本。
 */
public interface SkillRegistry {
    Mono<WritingSkill.Version> draft(WritingSkill.Draft draft, ExecutionContext context);

    Mono<WritingSkill.Version> transition(WritingSkill.Transition transition, ExecutionContext context);

    Mono<WritingSkill.Version> get(DefinitionRef reference, ExecutionContext context);

    Mono<List<WritingSkill.Version>> list(ExecutionContext context);
}
