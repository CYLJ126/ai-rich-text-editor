package com.arte.app.platform.assistant;

import com.arte.ai.api.control.BindingManager;
import com.arte.ai.api.execution.InvocationCoordinator;
import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.context.TextContextService;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.config.AiExecutionProperties;
import com.arte.ai.config.AiProperties;
import com.arte.ai.persistence.mybatis.MybatisExecutionPersistence;
import com.arte.ai.persistence.mybatis.MybatisPayloadPersistence;
import com.arte.ai.pojo.assistant.Assistants.Draft;
import com.arte.ai.pojo.assistant.Assistants.Trial;
import com.arte.ai.pojo.context.ContextSnapshot;
import com.arte.ai.pojo.execution.Invocation;
import com.arte.ai.pojo.execution.StoreOutcome;
import com.arte.app.platform.assistant.AssistantTrialService.Frozen;
import com.arte.app.platform.assistant.AssistantTrialService.Preparation;
import com.arte.app.platform.persistence.JdbcAssistantStore;
import com.arte.app.platform.persistence.PlatformPersistenceExecutor;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.Optional;

/** 在隔离测试库中为助手试用提供事务夹具。 */
public final class JdbcAssistantTrialFixture implements AssistantTrialService.Store {

    private final JdbcAssistantStore store;
    private final PlatformAssistantExecutionAccess access;
    private final PlatformPersistenceExecutor executor;
    private final MybatisPayloadPersistence payloads;
    private final MybatisExecutionPersistence executions;

    private JdbcAssistantTrialFixture(JdbcAssistantStore store, PlatformAssistantExecutionAccess access,
                                      PlatformPersistenceExecutor executor, MybatisPayloadPersistence payloads,
                                      MybatisExecutionPersistence executions) {
        this.store = store;
        this.access = access;
        this.executor = executor;
        this.payloads = payloads;
        this.executions = executions;
    }

    public static AssistantTrialService service(JdbcAssistantStore store, PlatformAssistantExecutionAccess access,
                                                PlatformPersistenceExecutor executor, MybatisPayloadPersistence payloads,
                                                MybatisExecutionPersistence executions, TextContextService contexts,
                                                BindingManager bindings, InvocationCoordinator coordinator,
                                                AdmissionAuthorization authorization, AiProperties properties,
                                                AiExecutionProperties execution) {
        return new AssistantTrialService(new JdbcAssistantTrialFixture(store, access, executor, payloads, executions),
                contexts, bindings, coordinator, authorization, properties, execution);
    }

    @Override
    public Mono<ContextSnapshot> invocationSnapshot(ExecutionOwner owner, String invocationId) {
        return executions.find(owner, invocationId)
                .switchIfEmpty(Mono.error(() -> new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)))
                .flatMap(invocation -> payloads.find(owner, invocation.contextSnapshotId()));
    }

    @Override
    public Mono<Preparation> prepare(ExecutionContext context, String assistantId, long revision, String key, String digest) {
        return executor.inTransaction(() -> {
            access.lockActor(context);
            return existing(context, key, digest).map(value -> new Preparation(null, value))
                    .orElseGet(() -> new Preparation(access.draftForTrial(context, assistantId, revision), null));
        });
    }

    @Override
    public Mono<Frozen> freeze(ExecutionContext context, Draft draft, ContextSnapshot snapshot, String key, String digest) {
        var source = snapshot.assistant();
        return executor.inTransaction(() -> {
            access.lockActor(context);
            Optional<Frozen> prior = existing(context, key, digest);
            if (prior.isPresent()) {
                return prior.get();
            }
            Draft current = access.draftForTrial(context, draft.assistantId(), draft.revision());
            if (!current.content().equals(draft.content())) {
                throw new AdmissionException(ResultCodeEnum.AI_VERSION_CONFLICT);
            }
            ExecutionOwner owner = ExecutionOwners.from(context);
            StoreOutcome<ContextSnapshot> saved = payloads.putInCurrentTransaction(owner, snapshot);
            if (!saved.successful()) {
                throw AdmissionException.fromStoreRejection(saved.code());
            }
            Trial trial = new Trial(source.trialId(), draft.assistantId(), draft.revision(), owner.subjectId(),
                    source.contentDigest(), snapshot.snapshotId(), context.executionId());
            store.insertTrial(trial, key, digest, snapshot.createdAt());
            return new Frozen(trial, saved.value(), null);
        });
    }

    private Optional<Frozen> existing(ExecutionContext context, String key, String digest) {
        ExecutionOwner owner = ExecutionOwners.from(context);
        return store.trialByKey(key).map(saved -> {
            if (!saved.requestDigest().equals(digest)) {
                throw new AdmissionException(ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT);
            }
            Trial trial = saved.trial();
            ContextSnapshot snapshot = payloads.findInCurrentTransaction(owner, trial.snapshotId());
            if (!trial.actorId().equals(owner.subjectId()) || !AssistantExecutionEvidence.matches(trial, snapshot)) {
                throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
            }
            Invocation invocation = executions.findInCurrentTransaction(owner, trial.invocationId());
            if (invocation == null) {
                return new Frozen(trial, snapshot, null);
            }
            if (invocation.conversation() != null || !trial.snapshotId().equals(invocation.contextSnapshotId())) {
                throw new AdmissionException(ResultCodeEnum.AI_INVALID_CONTEXT_SNAPSHOT);
            }
            return new Frozen(trial, snapshot,
                    new AcceptedExecution(trial.invocationId(), AcceptedExecution.Kind.INVOCATION, invocation.acceptedAt()));
        });
    }
}
