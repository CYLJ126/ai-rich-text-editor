package com.arte.ainew.application.automation;

import com.arte.ainew.api.control.BindingManager;
import com.arte.ainew.api.control.SkillRegistry;
import com.arte.ainew.api.entry.AiActionService;
import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.infrastructure.automation.JdbcAutomationStore;
import com.arte.ainew.pojo.automation.Automation;
import com.arte.ainew.pojo.automation.WritingSkill;
import com.arte.ainew.pojo.automation.WritingSkill.State;
import com.arte.ainew.pojo.automation.WritingSkill.Version;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 私有 Skill 版本生命周期，由当前主体试用并确认发布。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
public final class DefaultSkillRegistry implements SkillRegistry {

    private final JdbcAutomationStore store;
    private final AdmissionAuthorization authorization;
    private final AiActionService actions;
    private final BindingManager bindings;
    private final Scheduler scheduler;
    private final Clock clock;

    public DefaultSkillRegistry(JdbcAutomationStore store, AdmissionAuthorization authorization, AiActionService actions,
                                BindingManager bindings, Scheduler scheduler, Clock clock) {
        this.store = store;
        this.authorization = authorization;
        this.actions = actions;
        this.bindings = bindings;
        this.scheduler = scheduler;
        this.clock = clock;
    }

    @Override
    public Mono<Version> draft(WritingSkill.Draft draft, ExecutionContext context) {
        return authorization.prepare(context, Set.of(AdmissionAuthorization.INVOKE), true, current -> {
            if (actions.published().stream().noneMatch(action -> action.reference().equals(draft.action()))) {
                return Mono.error(new AdmissionException(ResultCodeEnum.AI_ACTION_NOT_FOUND));
            }
            return bindings.resolve(draft.binding(), draft.capability(), current).flatMap(binding -> mutate(current, () -> {
                ExecutionOwner owner = ExecutionOwners.from(current);
                long number = draft.expectedVersion() + 1;
                DefinitionRef ref = new DefinitionRef("skill", draft.skillId(), Long.toString(number));
                Version existing = store.skill(owner, ref).orElse(null);
                if (existing != null && existing.draft().equals(draft)) {
                    return existing;
                }
                if (store.lastVersion(owner, draft.skillId()) != draft.expectedVersion()) {
                    throw new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT);
                }
                Version version = new Version(ref, draft, State.DRAFT, null, clock.instant());
                if (store.insertSkill(owner, version)) {
                    return version;
                }
                return store.skill(owner, ref).filter(value -> value.draft().equals(draft))
                        .orElseThrow(() -> new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT));
            }));
        });
    }

    @Override
    public Mono<Version> transition(WritingSkill.Transition change, ExecutionContext context) {
        return authorization.requireWrite(context, AdmissionAuthorization.INVOKE).then(mutate(context, () -> {
            ExecutionOwner owner = ExecutionOwners.from(context);
            Version old = require(owner, change.reference());
            if (old.state() == change.next() && (change.trialRunId() == null || change.trialRunId().equals(old.trialRunId()))) {
                return old;
            }
            if (old.state() != change.expected()) {
                throw new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT);
            }
            String trial = old.trialRunId();
            switch (change.next()) {
                case VERIFIED -> {
                    if (old.state() != State.DRAFT) {
                        throw invalid();
                    }
                    Automation.Run run = store.run(owner, change.trialRunId()).orElseThrow(DefaultSkillRegistry::invalid);
                    if (run.intent().kind() != Automation.Kind.SKILL_TRIAL || run.state() != Automation.State.COMPLETED
                            || !old.reference().equals(run.intent().skill()) || !CanonicalJson.digest(old.draft()).equals(run.skillDigest())) {
                        throw invalid();
                    }
                    trial = run.id();
                }
                case PUBLISHED -> {
                    if (old.state() != State.VERIFIED) {
                        throw invalid();
                    }
                }
                case DISABLED -> {
                    if (old.state() != State.PUBLISHED) {
                        throw invalid();
                    }
                }
                default -> throw invalid();
            }
            Version next = new Version(old.reference(), old.draft(), change.next(), trial, clock.instant());
            if (!store.changeSkill(owner, next, old.state())) {
                throw new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT);
            }
            return next;
        }));
    }

    @Override
    public Mono<Version> get(DefinitionRef reference, ExecutionContext context) {
        return authorization.requireFreshRead(context, AdmissionAuthorization.READ)
                .then(db(() -> require(ExecutionOwners.from(context), reference)));
    }

    @Override
    public Mono<List<Version>> list(ExecutionContext context) {
        return authorization.requireFreshRead(context, AdmissionAuthorization.READ)
                .then(db(() -> store.skills(ExecutionOwners.from(context))));
    }

    private Version require(ExecutionOwner owner, DefinitionRef ref) {
        return store.skill(owner, ref).orElseThrow(() -> new AdmissionException(ResultCodeEnum.AI_NOT_FOUND));
    }

    private <T> Mono<T> mutate(ExecutionContext context, Supplier<T> work) {
        return db(() -> store.transaction(() -> {
            authorization.requireInCurrentTransaction(context, AdmissionAuthorization.INVOKE);
            return work.get();
        }));
    }

    private <T> Mono<T> db(Supplier<T> work) {
        return Mono.fromSupplier(work).subscribeOn(scheduler);
    }

    private static AdmissionException invalid() {
        return new AdmissionException(ResultCodeEnum.AI_INVALID_STATE);
    }
}
