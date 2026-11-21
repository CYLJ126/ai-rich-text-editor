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
import com.arte.ainew.spi.persistence.AutomationStateStore;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.DefinitionRef;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 私有 Skill 版本生命周期，由当前主体试用并确认发布。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 18:20 ✾
 */
public final class DefaultSkillRegistry implements SkillRegistry {

    private final AutomationStateStore store;
    private final AdmissionAuthorization authorization;
    private final AiActionService actions;
    private final BindingManager bindings;
    private final Function<ExecutionContext, Mono<Void>> requireWrite;
    private final Clock clock;

    public DefaultSkillRegistry(JdbcAutomationStore store, AdmissionAuthorization authorization, AiActionService actions,
                                BindingManager bindings, Scheduler scheduler, Clock clock) {
        this(store.reactive(scheduler), authorization, actions, bindings, clock,
                context -> Mono.fromRunnable(() -> authorization.requireInCurrentTransaction(context, AdmissionAuthorization.INVOKE)));
    }

    public DefaultSkillRegistry(AutomationStateStore store, AdmissionAuthorization authorization, AiActionService actions,
                                BindingManager bindings, Clock clock) {
        this(store, authorization, actions, bindings, clock, context -> authorization.requireInReactiveTransaction(context, AdmissionAuthorization.INVOKE));
    }

    private DefaultSkillRegistry(AutomationStateStore store, AdmissionAuthorization authorization, AiActionService actions,
                                 BindingManager bindings, Clock clock, Function<ExecutionContext, Mono<Void>> requireWrite) {
        this.store = store;
        this.authorization = authorization;
        this.actions = actions;
        this.bindings = bindings;
        this.requireWrite = requireWrite;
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
                var reference = new DefinitionRef("skill", draft.skillId(), Long.toString(draft.expectedVersion() + 1));
                return sameDraft(owner, reference, draft)
                        .switchIfEmpty(Mono.defer(() -> store.lastVersion(owner, draft.skillId()).flatMap(latest -> {
                            if (latest != draft.expectedVersion()) return Mono.error(conflict());
                            var version = new Version(reference, draft, State.DRAFT, null, clock.instant());
                            return store.insertSkill(owner, version).flatMap(inserted -> inserted ? Mono.just(version)
                                    : sameDraft(owner, reference, draft).switchIfEmpty(Mono.error(DefaultSkillRegistry::conflict)));
                        })));
            }));
        });
    }

    private Mono<Version> sameDraft(ExecutionOwner owner, DefinitionRef reference, WritingSkill.Draft draft) {
        return store.skill(owner, reference, false).filter(value -> value.draft().equals(draft));
    }

    @Override
    public Mono<Version> transition(WritingSkill.Transition change, ExecutionContext context) {
        return authorization.requireWrite(context, AdmissionAuthorization.INVOKE).then(mutate(context, () -> {
            ExecutionOwner owner = ExecutionOwners.from(context);
            return require(owner, change.reference(), true).flatMap(old -> {
                if (old.state() == change.next() && (change.trialRunId() == null || change.trialRunId().equals(old.trialRunId()))) {
                    return Mono.just(old);
                }
                if (old.state() != change.expected()) return Mono.error(conflict());
                return nextVersion(owner, old, change).flatMap(next -> store.changeSkill(owner, next, old.state())
                        .flatMap(changed -> changed ? Mono.just(next) : Mono.error(conflict())));
            });
        }));
    }

    private Mono<Version> nextVersion(ExecutionOwner owner, Version old, WritingSkill.Transition change) {
        return switch (change.next()) {
            case VERIFIED -> old.state() != State.DRAFT ? Mono.error(invalid()) : store.run(owner, change.trialRunId())
                    .filter(run -> run.intent().kind() == Automation.Kind.SKILL_TRIAL && run.state() == Automation.State.COMPLETED
                            && old.reference().equals(run.intent().skill()) && CanonicalJson.digest(old.draft()).equals(run.skillDigest()))
                    .switchIfEmpty(Mono.error(DefaultSkillRegistry::invalid))
                    .map(run -> new Version(old.reference(), old.draft(), change.next(), run.id(), clock.instant()));
            case PUBLISHED -> old.state() != State.VERIFIED ? Mono.error(invalid())
                    : Mono.just(new Version(old.reference(), old.draft(), change.next(), old.trialRunId(), clock.instant()));
            case DISABLED -> old.state() != State.PUBLISHED ? Mono.error(invalid())
                    : Mono.just(new Version(old.reference(), old.draft(), change.next(), old.trialRunId(), clock.instant()));
            default -> Mono.error(invalid());
        };
    }

    @Override
    public Mono<Version> get(DefinitionRef reference, ExecutionContext context) {
        return authorization.requireFreshRead(context, AdmissionAuthorization.READ)
                .then(Mono.defer(() -> require(ExecutionOwners.from(context), reference, false)));
    }

    @Override
    public Mono<List<Version>> list(ExecutionContext context) {
        return authorization.requireFreshRead(context, AdmissionAuthorization.READ)
                .then(Mono.defer(() -> store.skills(ExecutionOwners.from(context))));
    }

    private Mono<Version> require(ExecutionOwner owner, DefinitionRef ref, boolean lock) {
        return store.skill(owner, ref, lock).switchIfEmpty(Mono.error(() -> new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    private <T> Mono<T> mutate(ExecutionContext context, Supplier<Mono<T>> work) {
        return store.required(() -> requireWrite.apply(context).then(Mono.defer(work)));
    }

    private static AdmissionException conflict() {
        return new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT);
    }

    private static AdmissionException invalid() {
        return new AdmissionException(ResultCodeEnum.AI_INVALID_STATE);
    }
}
