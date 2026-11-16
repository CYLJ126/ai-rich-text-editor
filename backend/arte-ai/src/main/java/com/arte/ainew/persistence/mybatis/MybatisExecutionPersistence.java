package com.arte.ainew.persistence.mybatis;

import com.arte.ainew.api.execution.BudgetService;
import com.arte.ainew.application.conversation.ConversationExecutionPolicy;
import com.arte.ainew.application.execution.DispatchSchedulingException;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionError;
import com.arte.ainew.common.execution.ExecutionEvent;
import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.config.NewAiExecutionProperties.DispatchLimits;
import com.arte.ainew.config.NewAiSchedulingProperties;
import com.arte.ainew.persistence.mybatis.mapper.*;
import com.arte.ainew.persistence.mybatis.mapper.PersistenceRows.OperationRow;
import com.arte.ainew.persistence.mybatis.mapper.PersistenceRows.OutboxRow;
import com.arte.ainew.pojo.budget.*;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.conversation.*;
import com.arte.ainew.pojo.execution.*;
import com.arte.ainew.pojo.tool.ToolApproval;
import com.arte.ainew.pojo.tool.ToolChatRun;
import com.arte.ainew.pojo.tool.ToolInvocation;
import com.arte.ainew.pojo.tool.ToolResult;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.persistence.*;
import com.arte.core.pojo.platform.ExecutionOwner;
import lombok.extern.slf4j.Slf4j;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;

import static com.arte.ainew.pojo.execution.ExecutionCommands.*;
import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;

/**
 * 同库权威存储的 MyBatis 实现：所有复合写操作在一个本地事务中，竞争通过数据库行锁仲裁。
 * 没有 JVM 锁／本地余额缓存；多个实例共享数据源可互相 fencing。仅显式构造，调用方管理 Scheduler。
 * 适用 MySQL 8 InnoDB；H2 MySQL 模式用于契约测试。授权、Schema 校验、摘要与外部证据由可信应用层负责。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 23:30 ✾
 */
@Slf4j
public final class MybatisExecutionPersistence implements ToolBillingStore, ExecutionStore, ExecutionReadStore, ExecutionEventStore,
        ExecutionOutboxStore, AdmissionCatalogStore, BudgetService, ReconciliationStore, DispatchLimitStore, DispatchPreparationStore, ToolRecoveryStore, DispatchSchedulingStore {

    private JdbcChatCommandStore chatCommands;
    private final DispatchSchedulingPersistence scheduling;
    private final SchedulingMapper schedulingMapper;
    private final ToolApprovalMapper toolApprovals;
    private final ToolAdmissionMapper toolSnapshots;
    private final boolean requireClassifiedTools;
    private final DataSource dataSource;
    private final SystemMapper system;
    private final ExecutionMapper execution;
    private final AdmissionMapper admission;
    private final ToolChatRunMapper conversationRuns;
    private final ConversationMetadataPersistence conversationMetadata;
    private final BudgetMapper budget;
    private final ToolChatBudgetPersistence runBudgets;
    private final EventMapper event;
    private final OutboxMapper outbox;
    private final DispatchLimitMapper dispatchLimits;
    private final PayloadMapper payload;
    private final TransactionTemplate transaction;
    private final TransactionTemplate readTransaction;
    private final TransactionTemplate metadataTransaction;
    private final ExecutionRecordCodec codec;
    private final Scheduler scheduler;

    private java.util.function.Consumer<Invocation> toolOutcomeRecorder;

    /**
     * 组合模块显式安装；构造不启动 IO，UNKNOWN 与可靠核对工作项在原事务提交。
     */
    public void configureToolOutcomeRecorder(java.util.function.Consumer<Invocation> recorder) {
        if (toolOutcomeRecorder != null) throw new IllegalStateException("Tool outcome recorder already installed");
        toolOutcomeRecorder = Objects.requireNonNull(recorder);
    }

    private final Runnable eventWakeup;
    private final Runnable dispatchWakeup;

    public MybatisExecutionPersistence withChatCommandGate(JdbcChatCommandStore gate) {
        this.chatCommands = gate;
        return this;
    }

    public MybatisExecutionPersistence(DataSource dataSource, ExecutionRecordCodec codec, Scheduler scheduler) {
        this(dataSource, codec, scheduler, () -> {
        });
    }

    public MybatisExecutionPersistence(DataSource dataSource, ExecutionRecordCodec codec, Scheduler scheduler, Runnable eventWakeup) {
        this(dataSource, codec, scheduler, eventWakeup, () -> {
        });
    }

    public MybatisExecutionPersistence(DataSource dataSource, ExecutionRecordCodec codec, Scheduler scheduler,
                                       Runnable eventWakeup, Runnable dispatchWakeup) {
        this(dataSource, codec, scheduler, eventWakeup, dispatchWakeup,
                NewAiSchedulingProperties.disabled(), false);
    }

    public MybatisExecutionPersistence(DataSource dataSource, ExecutionRecordCodec codec, Scheduler scheduler,
                                       Runnable eventWakeup, Runnable dispatchWakeup, NewAiSchedulingProperties schedulingPolicy,
                                       boolean requireClassifiedTools) {
        this.requireClassifiedTools = requireClassifiedTools;
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.eventWakeup = Objects.requireNonNull(eventWakeup, "eventWakeup");
        this.dispatchWakeup = Objects.requireNonNull(dispatchWakeup, "dispatchWakeup");
        var sessions = new SqlSessionTemplate(ExecutionSqlSessionFactory.create(Objects.requireNonNull(dataSource, "dataSource")));
        this.system = sessions.getMapper(SystemMapper.class);
        this.execution = sessions.getMapper(ExecutionMapper.class);
        this.admission = sessions.getMapper(AdmissionMapper.class);
        this.conversationRuns = sessions.getMapper(ToolChatRunMapper.class);
        this.budget = sessions.getMapper(BudgetMapper.class);
        this.runBudgets = new ToolChatBudgetPersistence(sessions, codec);
        this.event = sessions.getMapper(EventMapper.class);
        this.outbox = sessions.getMapper(OutboxMapper.class);
        this.dispatchLimits = sessions.getMapper(DispatchLimitMapper.class);
        this.payload = sessions.getMapper(PayloadMapper.class);
        this.schedulingMapper = sessions.getMapper(SchedulingMapper.class);
        this.toolApprovals = sessions.getMapper(ToolApprovalMapper.class);
        this.toolSnapshots = sessions.getMapper(ToolAdmissionMapper.class);
        this.scheduling = new DispatchSchedulingPersistence(schedulingPolicy, schedulingMapper, outbox, system, this::now);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setTimeout(30);
        this.metadataTransaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.metadataTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.metadataTransaction.setTimeout(30);
        this.readTransaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.readTransaction.setTimeout(30);
        this.codec = Objects.requireNonNull(codec, "codec");
        this.conversationMetadata = new ConversationMetadataPersistence(sessions.getMapper(ConversationMetadataMapper.class),
                admission, codec, this::lock, this::now);
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    private <T> Mono<T> tx(Supplier<T> work) {
        return tx(transaction, work);
    }

    private <T> Mono<T> tx(TransactionTemplate template, Supplier<T> work) {
        return Mono.fromCallable(() -> {
            if (Schedulers.isInNonBlockingThread()) {
                throw new IllegalStateException("Blocking persistence requires a bounded JDBC worker Scheduler");
            }
            return template.execute(status -> work.get());
        }).subscribeOn(scheduler);
    }

    private <T> Mono<StoreOutcome<T>> outcome(Supplier<StoreOutcome<T>> work) {
        return tx(work).onErrorResume(Rejected.class, e -> Mono.just(StoreOutcome.rejected(e.code)));
    }

    static final class Rejected extends RuntimeException {
        final StoreOutcome.Code code;

        Rejected(StoreOutcome.Code code) {
            super(code.name());
            this.code = code;
        }
    }

    private static void require(boolean valid, StoreOutcome.Code code) {
        if (!valid) {
            throw new Rejected(code);
        }
    }

    public static void main(String[] args) {
        System.out.println(hash("7dfc865b-a0f3-4125-b4aa-0ed50e4a6037"));
    }

    private static String hash(String... parts) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var part : parts) {
                var bytes = Objects.requireNonNull(part).getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String ownerKey(ExecutionOwner owner) {
        return hash(owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private Instant conversationUpdateTime(Conversation conversation) {
        return updateTime(conversation.updatedAt());
    }

    private Instant updateTime(Instant previous) {
        var at = now();
        return at.isBefore(previous) ? previous : at;
    }

    private Instant now() {
        return Objects.requireNonNull(system.databaseTime())
                .toInstant().truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * upsert 仅用于无业务数据的锁行，并直接取得排他锁；所有业务唯一冲突不能忽略。
     */
    private void lock(String key) {
        system.ensureLock(key);
    }

    private <T> T workspaceSnapshot(String encoded, Class<T> type) {
        return encoded == null ? null : codec.decode(encoded, type);
    }

    private Invocation invocation(Version version) {
        var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(version.invocationId()), true), Invocation.class);
        require(invocation != null, NOT_FOUND);
        require(ExecutionOwners.from(invocation.request().context()).equals(version.owner()), OWNER_MISMATCH);
        return invocation;
    }

    private void version(Invocation invocation, Version expected) {
        require(invocation.version() == expected.expectedVersion(), VERSION_CONFLICT);
    }

    private Attempt attempt(Invocation invocation, String attemptId, long expectedVersion) {
        var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(attemptId), true), Attempt.class);
        require(attempt != null && attempt.invocationId().equals(id(invocation)), NOT_FOUND);
        require(attempt.attemptId().equals(invocation.activeAttemptId()), LEASE_LOST);
        require(attempt.version() == expectedVersion, VERSION_CONFLICT);
        return attempt;
    }

    private Attempt guarded(Invocation invocation, Guard guard) {
        return guarded(invocation, guard, null);
    }

    /**
     * known 仅来自本事务已创建或更新的锁定记录，不接受事务外缓存。
     */
    private Attempt guarded(Invocation invocation, Guard guard, Attempt known) {
        var attempt = checked(invocation, guard, known);
        require(attempt.leaseExpiresAt().isAfter(now()), LEASE_LOST);
        return attempt;
    }

    private Attempt checked(Invocation invocation, Guard guard, Attempt known) {
        version(invocation, guard.invocation());
        var attempt = known == null ? attempt(invocation, guard.attemptId(), guard.expectedAttemptVersion()) : known;
        require(attempt.invocationId().equals(id(invocation)), NOT_FOUND);
        require(attempt.attemptId().equals(invocation.activeAttemptId())
                && attempt.attemptId().equals(guard.attemptId()), LEASE_LOST);
        require(attempt.version() == guard.expectedAttemptVersion(), VERSION_CONFLICT);
        require(attempt.workerId().equals(guard.workerId()) && attempt.fencingToken() == guard.fencingToken(), LEASE_LOST);
        return attempt;
    }

    private LeasePurpose purpose(Attempt attempt) {
        return LeasePurpose.valueOf(execution.attemptPurpose(hash(attempt.attemptId())));
    }

    private void save(Invocation invocation) {
        scheduling.finished(invocation);
        execution.saveInvocation(codec.encode(invocation), hash(id(invocation)));
        if (toolOutcomeRecorder != null && invocation.state() == Invocation.State.UNKNOWN && invocation.request().kind() == CapabilityDescriptor.Kind.TOOL)
            toolOutcomeRecorder.accept(invocation);
    }

    private void save(Attempt attempt) {
        execution.saveAttempt(codec.encode(attempt), hash(attempt.attemptId()));
    }

    private Invocation state(Invocation source, Invocation.State next, String active, ResultRef result, ExecutionError error) {
        return state(source, next, active, result, error, now());
    }

    private Invocation state(Invocation source, Invocation.State next, String active, ResultRef result, ExecutionError error, Instant at) {
        return new Invocation(source.request(), source.requestDigest(), source.conversation(), source.contextSnapshotId(),
                source.replacesInvocationId(), next, source.version() + 1, active, result, error, source.acceptedAt(), at);
    }

    private Attempt changed(Attempt a, Attempt.State state, Attempt.Dispatch dispatch, String remote, String reservation,
                            Usage usage, ExecutionError error, String worker, long fence, Instant lease) {
        return new Attempt(a.attemptId(), a.invocationId(), a.attemptNumber(), worker, fence, lease, a.version() + 1,
                state, dispatch, remote, reservation, usage, error, a.createdAt(), now());
    }

    private Attempt changed(Attempt a, Attempt.State state, Attempt.Dispatch dispatch, String remote, String reservation,
                            Usage usage, ExecutionError error) {
        return changed(a, state, dispatch, remote, reservation, usage, error, a.workerId(), a.fencingToken(), a.leaseExpiresAt());
    }

    @Override
    public Mono<Void> createConversation(Conversation conversation) {
        Objects.requireNonNull(conversation, "conversation");
        return tx(() -> {
            admission.insertConversation(hash(conversation.conversationId()), ownerKey(conversation.owner()), conversation.version(), codec.encode(conversation));
            conversationMetadata.initialize(conversation);
            return true;
        }).then();
    }

    @Override
    public Mono<StoreOutcome<Conversation>> createConversationOnce(Conversation conversation, String idempotencyKey, String requestDigest) {
        return createConversationOnce(conversation, idempotencyKey, requestDigest, () -> {
        });
    }

    @Override
    public Mono<StoreOutcome<Conversation>> createConversationOnce(Conversation conversation, String idempotencyKey,
                                                                   String requestDigest, Runnable beforeInsert) {
        return createConversationOnce(conversation, idempotencyKey, requestDigest, beforeInsert, ignored -> {
        });
    }

    @Override
    public Mono<StoreOutcome<Conversation>> createConversationOnce(Conversation conversation, String idempotencyKey,
                                                                   String requestDigest, Runnable beforeInsert, java.util.function.Consumer<Conversation> initialize) {
        Objects.requireNonNull(conversation, "conversation");
        ContractChecks.id(idempotencyKey, "idempotencyKey");
        ContractChecks.digest(requestDigest, "requestDigest");
        ContractChecks.require(conversation.version() == 0 && conversation.state() == Conversation.State.ACTIVE, "Conversation must be pristine");
        return outcome(() -> {
            var owner = ownerKey(conversation.owner());
            var key = hash(idempotencyKey);
            if (!conversation.resources().isEmpty()) {
                beforeInsert.run();
            }
            lock(hash("conversation-creation", owner, key));
            var existing = findCreated(conversation.owner(), key, requestDigest);
            if (existing != null) return existing;
            if (conversation.resources().isEmpty()) {
                beforeInsert.run();
            }
            admission.insertConversation(hash(conversation.conversationId()), owner, 0, codec.encode(conversation));
            conversationMetadata.initialize(conversation);
            initialize.accept(conversation);
            admission.insertConversationCreation(owner, key, requestDigest, hash(conversation.conversationId()));
            return StoreOutcome.applied(conversation);
        });
    }

    @Override
    public Mono<StoreOutcome<Conversation>> linkedCreation(ExecutionOwner owner, String idempotencyKey, String digest) {
        ContractChecks.id(idempotencyKey, "idempotencyKey");
        ContractChecks.digest(digest, "requestDigest");
        return outcome(() -> findCreated(owner, hash(idempotencyKey), digest));
    }

    private StoreOutcome<Conversation> findCreated(ExecutionOwner owner, String key, String digest) {
        var existing = admission.conversationCreation(ownerKey(owner), key);
        if (existing == null) return null;
        require(existing.requestDigest().equals(digest), IDEMPOTENCY_CONFLICT);
        var original = workspaceSnapshot(admission.conversationSnapshot(existing.conversationKey(), false), Conversation.class);
        require(original != null && original.owner().equals(owner), NOT_FOUND);
        return StoreOutcome.replayed(original);
    }

    @Override
    public Mono<Invocation> findAccepted(ExecutionOwner owner, String capabilityId, String idempotencyKey) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(capabilityId, "capabilityId");
        ContractChecks.id(idempotencyKey, "idempotencyKey");
        return tx(() -> {
            var records = execution.acceptance(hash(ownerKey(owner), capabilityId), hash(idempotencyKey));
            if (records.isEmpty()) {
                return null;
            }
            var original = workspaceSnapshot(execution.invocationSnapshot(records.getFirst().invocationKey(), false), Invocation.class);
            if (original == null || !ExecutionOwners.from(original.request().context()).equals(owner)) {
                throw new IllegalStateException("Broken acceptance record");
            }
            return original;
        });
    }

    @Override
    public Mono<Void> createAccount(BudgetCommands.Account account) {
        Objects.requireNonNull(account, "account");
        ContractChecks.require(account.version() == 0 && account.held().amount().signum() == 0
                && account.charged().amount().signum() == 0, "Account must be pristine");
        return tx(() -> {
            budget.insertAccount(hash(account.budgetRef()), ownerKey(account.owner()), codec.encode(account));
            return true;
        }).then();
    }

    @Override
    public Mono<StoreOutcome<ConversationList.Receipt>> changeConversationMetadata(
            ExecutionOwner owner, ConversationList.Command command) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(command, "command");
        return tx(metadataTransaction, () -> conversationMetadata.change(owner, command));
    }

    @Override
    public Mono<ConversationList.CommandResult> conversationMetadataReceipt(ExecutionOwner owner, String commandId) {
        return tx(() -> conversationMetadata.receipt(owner, commandId));
    }

    @Override
    public Mono<ConversationList.Item> conversationMetadata(ExecutionOwner owner, String conversationId) {
        return tx(() -> conversationMetadata.find(owner, conversationId));
    }

    @Override
    public Mono<ConversationList.Page> conversationList(ExecutionOwner owner, ConversationList.Query query) {
        return tx(readTransaction, () -> conversationMetadata.list(owner, query));
    }

    @Override
    public Mono<ConversationList.Window> conversationWindow(ExecutionOwner owner, ConversationList.WindowQuery query) {
        return tx(readTransaction, () -> conversationMetadata.window(owner, query));
    }

    @Override
    public Mono<Conversation> findConversation(ExecutionOwner owner, String conversationId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(conversationId, "conversationId");
        return tx(() -> {
            var conversation = workspaceSnapshot(admission.conversationSnapshot(hash(conversationId), false), Conversation.class);
            return conversation != null && conversation.owner().equals(owner) ? conversation : null;
        });
    }

    @Override
    public Mono<ConversationExecutionState> conversationExecutionState(ExecutionOwner owner, String conversationId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(conversationId, "conversationId");
        return tx(readTransaction, () -> {
            var key = hash(conversationId);
            var conversation = workspaceSnapshot(admission.conversationSnapshot(key, false), Conversation.class);
            if (conversation == null || !conversation.owner().equals(owner)) return null;
            if (!conversation.conversationId().equals(conversationId))
                throw new IllegalStateException("Conversation identity mismatch");
            var gate = admission.conversationGate(key);
            if (gate == null || gate.versionNo() != conversation.version())
                throw new IllegalStateException("Conversation execution version mismatch");
            ConversationExecutionState.ActiveExecution active = null;
            if (gate.activeInvocation() != null) {
                if ("INVOCATION".equals(gate.activeKind())) {
                    var invocation = workspaceSnapshot(execution.invocationSnapshot(gate.activeInvocation(), false), Invocation.class);
                    if (invocation == null || !hash(id(invocation)).equals(gate.activeInvocation())
                            || !ExecutionOwners.from(invocation.request().context()).equals(owner)
                            || invocation.request().context().parentExecutionId() != null
                            || invocation.conversation() == null || !invocation.conversation().conversationId().equals(conversationId))
                        throw new IllegalStateException("Conversation active invocation mismatch");
                    requireActiveCandidate(conversationId, invocation.conversation().turnId(), AnswerCandidate.invocation(id(invocation)));
                    active = new ConversationExecutionState.ActiveExecution(ConversationExecutionState.Kind.INVOCATION, id(invocation));
                } else if ("TOOL_CHAT_RUN".equals(gate.activeKind())) {
                    var row = conversationRuns.find(gate.activeInvocation(), false);
                    if (row == null || !CanonicalJson.sha256(row.stateSnapshot()).equals(row.stateDigest()))
                        throw new IllegalStateException("Conversation active run is missing or corrupt");
                    var run = codec.decode(row.stateSnapshot(), ToolChatRun.class);
                    var link = conversationRuns.chat(gate.activeInvocation());
                    if (!hash(run.runId()).equals(gate.activeInvocation()) || !run.owner().equals(owner)
                            || !row.ownerKey().equals(ownerKey(owner)) || row.version() != run.version()
                            || link == null || !link.runKey().equals(gate.activeInvocation()) || !link.conversationId().equals(conversationId))
                        throw new IllegalStateException("Conversation active run mismatch");
                    requireActiveCandidate(conversationId, link.turnId(), AnswerCandidate.run(run.runId()));
                    active = new ConversationExecutionState.ActiveExecution(ConversationExecutionState.Kind.RUN, run.runId());
                } else throw new IllegalStateException("Unknown conversation active execution kind");
            }
            return new ConversationExecutionState(conversationId, gate.versionNo(), active, now());
        });
    }

    private void requireActiveCandidate(String conversationId, String turnId, AnswerCandidate candidate) {
        var turn = workspaceSnapshot(admission.turnSnapshot(hash(turnId), false), Turn.class);
        if (turn == null || !turn.turnId().equals(turnId) || !turn.conversationId().equals(conversationId)
                || !turn.candidates().contains(candidate))
            throw new IllegalStateException("Conversation active candidate mismatch");
    }

    @Override
    public Mono<ConversationPage<Conversation>> listConversations(ExecutionOwner owner, long current, long size) {
        Objects.requireNonNull(owner, "owner");
        long offset = pageOffset(current, size);
        return tx(() -> {
            var key = ownerKey(owner);
            long total = admission.countConversations(key);
            var records = offset >= total ? List.<Conversation>of() : admission.conversationSnapshots(key, offset, size)
                    .stream().map(json -> codec.decode(json, Conversation.class)).toList();
            if (records.stream().anyMatch(record -> !record.owner().equals(owner))) {
                throw new IllegalStateException("Conversation owner does not match query scope");
            }
            return new ConversationPage<>(current, size, total, records);
        });
    }

    @Override
    public Mono<StoreOutcome<ConversationPage<Turn>>> listTurns(ExecutionOwner owner, String conversationId,
                                                                long expectedVersion, long current, long size) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(conversationId, "conversationId");
        ContractChecks.range(expectedVersion, "expectedVersion", 0, Long.MAX_VALUE);
        long offset = pageOffset(current, size);
        return outcome(() -> {
            var key = hash(conversationId);
            // 与 accept 的会话锁一致；版本检查和本页轮次读取期间不能插入新轮次。
            var conversation = workspaceSnapshot(admission.conversationSnapshot(key, true), Conversation.class);
            require(conversation != null && conversation.owner().equals(owner), NOT_FOUND);
            require(conversation.version() == expectedVersion, VERSION_CONFLICT);
            long total = admission.countTurns(key);
            var records = offset >= total ? List.<Turn>of() : admission.turnSnapshots(key, offset, size)
                    .stream().map(json -> codec.decode(json, Turn.class)).toList();
            if (records.stream().anyMatch(record -> !record.conversationId().equals(conversationId))) {
                throw new IllegalStateException("Turn does not match conversation");
            }
            return StoreOutcome.applied(new ConversationPage<>(current, size, total, records));
        });
    }

    private static long pageOffset(long current, long size) {
        ContractChecks.range(current, "current", 1, Long.MAX_VALUE);
        ContractChecks.range(size, "size", 1, 100);
        try {
            return Math.multiplyExact(current - 1, size);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Pagination offset exceeds range", overflow);
        }
    }

    @Override
    public Mono<Long> nextTurnSequence(ExecutionOwner owner, String conversationId) {
        return tx(() -> {
            var conversation = workspaceSnapshot(admission.conversationSnapshot(hash(conversationId), false), Conversation.class);
            if (conversation == null || !conversation.owner().equals(owner)) return null;
            return Math.addExact(admission.maximumTurnSequence(hash(conversationId)), 1);
        });
    }

    @Override
    public Mono<Turn> findTurn(ExecutionOwner owner, String conversationId, String turnId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(conversationId, "conversationId");
        ContractChecks.id(turnId, "turnId");
        return tx(() -> {
            var conversation = workspaceSnapshot(admission.conversationSnapshot(hash(conversationId), false), Conversation.class);
            if (conversation == null || !conversation.owner().equals(owner)) {
                return null;
            }
            var turn = workspaceSnapshot(admission.turnSnapshot(hash(turnId), false), Turn.class);
            return turn != null && turn.conversationId().equals(conversationId) ? turn : null;
        });
    }

    public boolean containsCandidateInCurrentTransaction(ExecutionOwner owner, String conversationId, String turnId,
                                                         AnswerCandidate candidate) {
        requirePhysicalTransaction();
        var conversation = workspaceSnapshot(admission.conversationSnapshot(hash(conversationId), false), Conversation.class);
        if (conversation == null || !conversation.owner().equals(owner) || conversation.state() != Conversation.State.ACTIVE)
            return false;
        var turn = workspaceSnapshot(admission.turnSnapshot(hash(turnId), false), Turn.class);
        return turn != null && turn.conversationId().equals(conversationId) && turn.candidates().contains(candidate);
    }

    @Override
    public Mono<StoreOutcome<Invocation>> accept(Accept command) {
        Objects.requireNonNull(command, "command");
        return outcome(() -> acceptLocked(command));
    }

    @Override
    public Mono<StoreOutcome<Invocation>> accept(Accept command, Runnable authorization) {
        return accept(command, authorization, () -> {
        });
    }

    @Override
    public Mono<StoreOutcome<Invocation>> accept(Accept command, Runnable authorization, Runnable persistContext) {
        Objects.requireNonNull(command);
        Objects.requireNonNull(authorization);
        Objects.requireNonNull(persistContext);
        return outcome(() -> {
            requirePhysicalTransaction();
            authorization.run(); // 公共父范围先取锁，再进入 AI 受理／幂等／会话锁。
            return acceptLocked(command, false, persistContext);
        });
    }

    /**
     * 同库 TOOL 受理复用通用提交，不切线程、不另开事务；保留原生成受理与回滚语义。
     */
    StoreOutcome<Invocation> acceptInCurrentTransaction(Accept command) {
        requirePhysicalTransaction();
        return acceptLocked(command);
    }

    private void requirePhysicalTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(dataSource))
            throw new IllegalStateException("Acceptance requires its physical transaction");
    }

    Instant databaseTimeInCurrentTransaction() {
        requirePhysicalTransaction();
        return now();
    }

    /**
     * 只有 TOOL 审批受理适配器可用；从不短暂提交可派发状态。
     */
    StoreOutcome<Invocation> acceptWaitingToolInCurrentTransaction(Accept command) {
        requirePhysicalTransaction();
        require(command.invocation().request().kind() == CapabilityDescriptor.Kind.TOOL && command.turn() == null, INVALID_STATE);
        return acceptLocked(command, true, () -> {
        });
    }

    private StoreOutcome<Invocation> acceptLocked(Accept command) {
        return acceptLocked(command, false, () -> {
        });
    }

    private StoreOutcome<Invocation> acceptLocked(Accept command, boolean waitingApproval, Runnable persistContext) {
        var candidate = command.invocation();
        var owner = ExecutionOwners.from(candidate.request().context());
        var capability = candidate.request().capability();
        var scope = hash(ownerKey(owner), capability.id());
        var key = hash(candidate.request().context().idempotencyKey());
        lock(hash("acceptance", scope, key));
        var existing = execution.acceptance(scope, key);
        if (!existing.isEmpty()) {
            require(candidate.requestDigest().equals(existing.getFirst().requestDigest()), IDEMPOTENCY_CONFLICT);
            return StoreOutcome.replayed(workspaceSnapshot(execution.invocationSnapshot(existing.getFirst().invocationKey(), false), Invocation.class));
        }
        if (requireClassifiedTools && candidate.request().kind() == CapabilityDescriptor.Kind.TOOL && !scheduling.enabled())
            throw new DispatchSchedulingException(DispatchSchedulingException.Reason.NODE_NOT_READY);
        boolean tool = candidate.request().kind() == CapabilityDescriptor.Kind.TOOL;
        if (!tool) scheduling.admit(candidate, command.dispatchPlan());
        require(candidate.request().options().deadline().isAfter(now()), INVALID_STATE);
        lock(hash("invocation-id", id(candidate)));
        require(workspaceSnapshot(execution.invocationSnapshot(hash(id(candidate)), false), Invocation.class) == null, IDEMPOTENCY_CONFLICT);
        var link = candidate.conversation();
        var acceptedAt = now();
        if (link != null) {
            var conversation = workspaceSnapshot(admission.conversationSnapshot(hash(link.conversationId()), true), Conversation.class);
            require(conversation != null, NOT_FOUND);
            require(conversation.owner().equals(owner), OWNER_MISMATCH);
            require(conversation.state() == Conversation.State.ACTIVE, INVALID_STATE);
            // 锁内使用当前读取，不让 MySQL REPEATABLE_READ 的较早快照覆盖其他实例新占用。
            var row = admission.conversationGateCurrent(hash(link.conversationId()));
            require(conversation.version() == link.conversationVersion()
                    && row.versionNo() == link.conversationVersion(), VERSION_CONFLICT);
            // 新终态在原事务正常释放；受理不修复、猜测或清理任何旧占用。
            require(row.activeInvocation() == null, CONVERSATION_BUSY);
            var turn = command.turn();
            acceptedAt = now();
            if (chatCommands != null)
                chatCommands.acceptInCurrentTransaction(conversation, candidate.request().context(),
                        turn.turnId(), com.arte.ainew.common.execution.AcceptedExecution.Kind.INVOCATION, acceptedAt);
            lock(hash("turn-id", turn.turnId()));
            var oldTurn = workspaceSnapshot(admission.turnSnapshot(hash(turn.turnId()), true), Turn.class);
            if (oldTurn == null) {
                require(candidate.replacesInvocationId() == null, INVALID_STATE);
                require(turn.version() == 0 && turn.selectedInvocationId() == null
                        && turn.candidates().equals(List.of(AnswerCandidate.invocation(id(candidate)))), VERSION_CONFLICT);
                long maximum = admission.maximumTurnSequence(hash(link.conversationId()));
                require(turn.sequence() == Math.addExact(maximum, 1), VERSION_CONFLICT);
                require(admission.countTurnSequence(hash(link.conversationId()), turn.sequence()) == 0, VERSION_CONFLICT);
                admission.insertTurn(hash(turn.turnId()), hash(link.conversationId()), turn.sequence(), codec.encode(turn));
            } else {
                require(candidate.replacesInvocationId() != null
                        && oldTurn.invocationIds().contains(candidate.replacesInvocationId())
                        && oldTurn.sequence() == admission.maximumTurnSequence(hash(link.conversationId())), INVALID_STATE);
                var source = workspaceSnapshot(execution.invocationSnapshot(hash(candidate.replacesInvocationId()), false), Invocation.class);
                require(source != null && ExecutionOwners.from(source.request().context()).equals(owner)
                                && source.conversation() != null && source.conversation().turnId().equals(oldTurn.turnId())
                                && source.conversation().conversationId().equals(link.conversationId())
                                && source.state().terminal() && (source.state() != Invocation.State.UNKNOWN
                                || ConversationExecutionPolicy.ordinaryText(source, conversation, oldTurn)
                                && candidate.ordinaryTextRequest()),
                        RECONCILIATION_REQUIRED);
                require(source.request().kind() == candidate.request().kind()
                        && source.request().capability().equals(candidate.request().capability())
                        && source.request().binding().equals(candidate.request().binding())
                        && source.request().input().equals(candidate.request().input())
                        && Objects.equals(source.request().context().budgetRef(), candidate.request().context().budgetRef()), INVALID_STATE);
                require(oldTurn.conversationId().equals(turn.conversationId()) && oldTurn.sequence() == turn.sequence()
                        && turn.version() == oldTurn.version() + 1 && oldTurn.userMessage().equals(turn.userMessage())
                        && Objects.equals(oldTurn.parentTurnId(), turn.parentTurnId())
                        && Objects.equals(oldTurn.supersedesTurnId(), turn.supersedesTurnId())
                        && turn.candidates().size() == oldTurn.candidates().size() + 1
                        && turn.candidates().subList(0, oldTurn.candidates().size()).equals(oldTurn.candidates())
                        && turn.candidates().getLast().equals(AnswerCandidate.invocation(id(candidate)))
                        && turn.createdAt().equals(oldTurn.createdAt())
                        && Objects.equals(turn.selectedCandidate(), oldTurn.effectiveCandidate()), VERSION_CONFLICT);
                admission.saveTurn(codec.encode(turn), hash(turn.turnId()));
            }
            var title = oldTurn == null ? conversationMetadata.userMessage(conversation, turn) : conversation.title();
            var updatedConversation = new Conversation(conversation.conversationId(), conversation.owner(), title,
                    Math.addExact(link.conversationVersion(), 1), conversation.chatProfile(), conversation.resources(),
                    conversation.state(), conversation.createdAt(), conversationUpdateTime(conversation));
            admission.advanceConversation(updatedConversation.version(), hash(id(candidate)), codec.encode(updatedConversation), hash(link.conversationId()));
        }
        persistContext.run();
        if (link == null) acceptedAt = now();
        var accepted = new Invocation(candidate.request(), candidate.requestDigest(), link, candidate.contextSnapshotId(),
                candidate.replacesInvocationId(), Invocation.State.ACCEPTED, 0, null, null, null, acceptedAt, acceptedAt);
        execution.insertInvocation(hash(id(accepted)), ownerKey(owner), codec.encode(accepted), tool && !waitingApproval ? 1 : 0);
        runBudgets.admit(accepted, acceptedAt);
        execution.insertAcceptance(scope, key, accepted.requestDigest(), hash(id(accepted)));
        if (waitingApproval) {
            event(accepted, null, new ExecutionPayload.Status(Invocation.State.ACCEPTED));
            var waiting = state(accepted, Invocation.State.WAITING_APPROVAL, null, null, null);
            save(waiting);
            event(waiting, null, new ExecutionPayload.Status(Invocation.State.WAITING_APPROVAL));
            return StoreOutcome.applied(waiting);
        } else if (tool) {
            initialToolEvents(accepted);
        } else {
            event(accepted, null, new ExecutionPayload.Status(Invocation.State.ACCEPTED));
            outbox(accepted, OutboxMessage.Kind.DISPATCH, 0);
        }
        // 新 TOOL 行在提交前对 Worker 不可见；把队列仲裁后移，缩短全局调度锁持有时间。
        // 容量不足仍回滚整份受理；生成原有会话及重试的取锁顺序保持。
        if (tool) scheduling.admit(accepted, command.dispatchPlan());
        scheduling.classify(accepted, command.dispatchPlan());
        return StoreOutcome.applied(accepted);
    }

    DispatchPlan toolDispatchPlan(String provider, Duration declaredTimeout) {
        return scheduling.toolPlan(provider, declaredTimeout);
    }

    void validateToolChatSnapshotInCurrentTransaction(com.arte.ainew.pojo.tool.ToolExecutionSnapshot snapshot) {
        runBudgets.admitTool(snapshot);
    }

    /**
     * 决定者持有原 Invocation 行锁；审批、队列容量、状态、事件和唯一工作项一起提交。
     */
    Invocation queueApprovedToolInCurrentTransaction(Invocation waiting, DispatchPlan plan) {
        requirePhysicalTransaction();
        require(waiting.state() == Invocation.State.WAITING_APPROVAL && waiting.activeAttemptId() == null, INVALID_STATE);
        require(waiting.request().options().deadline().isAfter(now()), INVALID_STATE);
        scheduling.admit(waiting, plan);
        var queued = state(waiting, Invocation.State.QUEUED, null, null, null);
        save(queued);
        event(queued, null, new ExecutionPayload.Status(Invocation.State.QUEUED));
        outbox(queued, OutboxMessage.Kind.DISPATCH, 0);
        scheduling.classify(queued, plan, queued.updatedAt());
        return queued;
    }

    /**
     * 审批拒绝／过期没有 Attempt、结果或预算；复用通用完成事务。
     */
    Invocation finishWaitingToolInCurrentTransaction(Invocation waiting, Invocation.State terminal, String code) {
        requirePhysicalTransaction();
        require(waiting.state() == Invocation.State.WAITING_APPROVAL && waiting.activeAttemptId() == null, INVALID_STATE);
        var error = new ExecutionError(code, ExecutionError.Phase.INVOCATION, false,
                ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, waiting.request().context().traceId());
        return completeBeforeAttemptLocked(new CompleteBeforeAttempt(new Version(ExecutionOwners.from(waiting.request().context()),
                id(waiting), waiting.version()), "tool-approval-completion", new ExecutionPayload.Terminal(terminal, null, error))).value();
    }

    /**
     * 通用取消／Attempt 前失败也关闭 PENDING，避免只有审批入口知道等待状态。
     */
    private void closePendingApproval(Invocation source, Invocation.State terminal) {
        if (source.state() != Invocation.State.WAITING_APPROVAL) return;
        var approval = ToolApprovalRecords.read(toolApprovals.find(hash(id(source)), true), codec);
        require(approval != null, INVALID_STATE);
        if (approval.state() != ToolApproval.State.PENDING) return;
        var next = terminal == Invocation.State.CANCELLED ? ToolApproval.State.CANCELLED
                : terminal == Invocation.State.TIMED_OUT ? ToolApproval.State.EXPIRED : ToolApproval.State.CANCELLED;
        require(toolApprovals.save(ToolApprovalRecords.row(approval.decided(next, null, now()), codec), approval.version()) == 1, VERSION_CONFLICT);
        toolApprovals.closeAudience(hash(id(source)));
    }

    @Override
    public Mono<List<OutboxMessage>> claimClass(OutboxMessage.WorkClass type, String workerId, Duration lease, int limit, String manifest) {
        Objects.requireNonNull(type);
        ContractChecks.id(workerId, "workerId");
        validLease(lease);
        ContractChecks.range(limit, "limit", 1, 32);
        return tx(() -> scheduling.claim(type, workerId, lease, limit, manifest));
    }

    /**
     * 排队超时收尾不调用业务，不占用执行许可；版本竞争留给下一轮扫描，不覆盖已经开始的执行。
     */
    @Override
    public Mono<Integer> expireQueued(int limit) {
        ContractChecks.range(limit, "limit", 1, 256);
        if (!scheduling.enabled()) return Mono.just(0);
        return tx(() -> schedulingMapper.expiredQueue(now().toEpochMilli(), limit)).flatMapMany(reactor.core.publisher.Flux::fromIterable)
                .concatMap(row -> outcome(() -> {
                    var owner = new ExecutionOwner(row.ownerTenant(), row.ownerWorkspace(), row.ownerSubject());
                    var invocation = invocation(new Version(owner, row.invocationId(), 0));
                    var meta = schedulingMapper.metadata(row.messageKey());
                    if (invocation.state().terminal() || meta.queuePending() == 0
                            || meta.queueDeadline() > now().toEpochMilli()) return StoreOutcome.replayed(invocation);
                    Attempt queuedAttempt = null;
                    if (invocation.activeAttemptId() != null) {
                        queuedAttempt = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
                        if (invocation.state() != Invocation.State.QUEUED || queuedAttempt == null
                                || queuedAttempt.dispatch() != Attempt.Dispatch.NOT_STARTED && !safelyRejected(queuedAttempt))
                            return StoreOutcome.replayed(invocation);
                    }
                    var error = new ExecutionError("DISPATCH_QUEUE_TIMEOUT", ExecutionError.Phase.DISPATCH, false,
                            ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
                    if (queuedAttempt != null) {
                        long fence = Math.addExact(execution.nextFence(hash(id(invocation))), 1);
                        save(changed(queuedAttempt, Attempt.State.TIMED_OUT, queuedAttempt.dispatch(), queuedAttempt.remoteRequestId(),
                                queuedAttempt.budgetReservationId(), queuedAttempt.usage(), error, queuedAttempt.workerId(), fence, queuedAttempt.leaseExpiresAt()));
                        execution.saveNextFence(fence, hash(id(invocation)));
                    }
                    var completed = state(invocation, Invocation.State.TIMED_OUT, invocation.activeAttemptId(), null, error);
                    save(completed);
                    event(completed, completed.activeAttemptId(), new ExecutionPayload.Terminal(Invocation.State.TIMED_OUT, null, error));
                    releaseConversationIfUnblocked(completed);
                    return StoreOutcome.applied(completed);
                })).count().map(Math::toIntExact);
    }

    boolean uses(DataSource source) {
        return dataSource == source;
    }

    @Override
    public Mono<List<ExecutionReadStore.Snapshot>> snapshots(ExecutionOwner owner, List<String> invocationIds) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.require(!invocationIds.isEmpty() && invocationIds.size() <= 20, "Batch requires 1 to 20 invocation IDs");
        invocationIds.forEach(value -> ContractChecks.id(value, "invocationId"));
        return Mono.fromCallable(() -> {
            if (Schedulers.isInNonBlockingThread())
                throw new IllegalStateException("Blocking persistence requires a bounded JDBC worker Scheduler");
            return readTransaction.execute(status -> {
                var invocations = execution.invocationSnapshots(ownerKey(owner), invocationIds.stream().distinct().map(MybatisExecutionPersistence::hash).toList())
                        .stream().map(json -> codec.decode(json, Invocation.class)).toList();
                var attempts = new HashMap<String, Attempt>();
                var keys = invocations.stream().map(Invocation::activeAttemptId).filter(Objects::nonNull).distinct().map(MybatisExecutionPersistence::hash).toList();
                if (!keys.isEmpty()) execution.attemptSnapshots(keys).forEach(json -> {
                    var attempt = codec.decode(json, Attempt.class);
                    attempts.put(attempt.attemptId(), attempt);
                });
                var reservations = new HashMap<String, BudgetReservation>();
                var reservationKeys = attempts.values().stream().map(Attempt::budgetReservationId).filter(Objects::nonNull).distinct().map(MybatisExecutionPersistence::hash).toList();
                if (!reservationKeys.isEmpty()) budget.reservationSnapshots(reservationKeys).forEach(json -> {
                    var reservation = codec.decode(json, BudgetReservation.class);
                    reservations.put(reservation.reservationId(), reservation);
                });
                return invocations.stream().map(invocation -> {
                    if (!ExecutionOwners.from(invocation.request().context()).equals(owner) || !invocationIds.contains(id(invocation)))
                        throw new IllegalStateException("Invocation ownership mismatch");
                    var state = InvocationBudgetState.NOT_RESERVED;
                    if (invocation.activeAttemptId() != null) {
                        var attempt = attempts.get(invocation.activeAttemptId());
                        if (attempt == null || !attempt.invocationId().equals(id(invocation)))
                            throw new IllegalStateException("Committed attempt is missing or mismatched");
                        if (attempt.budgetReservationId() != null) {
                            var reservation = reservations.get(attempt.budgetReservationId());
                            if (reservation == null || !reservation.invocationId().equals(id(invocation)) || !reservation.attemptId().equals(attempt.attemptId()))
                                throw new IllegalStateException("Committed reservation is missing or mismatched");
                            state = InvocationBudgetState.valueOf(reservation.state().name());
                        }
                    }
                    return new ExecutionReadStore.Snapshot(invocation, state);
                }).toList();
            });
        }).subscribeOn(scheduler);
    }

    @Override
    public Mono<Invocation> find(ExecutionOwner owner, String invocationId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(invocationId, "invocationId");
        return tx(() -> findInCurrentTransaction(owner, invocationId));
    }

    public Invocation findInCurrentTransaction(ExecutionOwner owner, String invocationId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(dataSource)) {
            throw new IllegalStateException("Current AI execution transaction required");
        }
        var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(invocationId), false), Invocation.class);
        return invocation != null && ExecutionOwners.from(invocation.request().context()).equals(owner) ? invocation : null;
    }

    @Override
    public Mono<Attempt> findAttempt(ExecutionOwner owner, String invocationId, String attemptId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(invocationId, "invocationId");
        ContractChecks.id(attemptId, "attemptId");
        return tx(() -> {
            var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(invocationId), false), Invocation.class);
            if (invocation == null || !ExecutionOwners.from(invocation.request().context()).equals(owner)) {
                return null;
            }
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(attemptId), false), Attempt.class);
            return attempt != null && attempt.invocationId().equals(invocationId) ? attempt : null;
        });
    }

    @Override
    public Mono<StoreOutcome<Attempt>> createAttempt(CreateAttempt command) {
        return outcome(() -> {
            var invocation = invocation(command.invocation());
            require(invocation.request().context().parentExecutionId() == null, INVALID_STATE);
            return StoreOutcome.applied(createAttemptLocked(command, invocation).attempt());
        });
    }

    private record CreatedAttempt(Invocation invocation, Attempt attempt) {
    }

    @Override
    public Mono<StoreOutcome<DispatchPreparationStore.PreparedDispatch>> prepareDispatch(DispatchPreparationStore.Command command) {
        return prepareDispatch(command, () -> {
        });
    }

    @Override
    public Mono<StoreOutcome<DispatchPreparationStore.PreparedDispatch>> prepareDispatch(DispatchPreparationStore.Command command, Runnable authorization) {
        Objects.requireNonNull(authorization);
        return outcome(() -> {
            requirePhysicalTransaction();
            authorization.run();
            // 统一顺序：Invocation -> Outbox -> Run 资格／按币种预算 -> Account -> Reservation；无网络请求。
            var invocation = invocation(command.invocation());
            version(invocation, command.invocation());
            var rows = outbox.lockMessage(command.claim().messageId());
            require(!rows.isEmpty(), NOT_FOUND);
            var claim = rows.getFirst();
            claimed(command.claim(), claim);
            var runGuard = runBudgets.guard(invocation, command.billingPlan(), now());
            boolean free = command.billingPlan() instanceof DispatchPreparationStore.Free;
            if (!free) require(invocation.request().context().budgetRef() != null, NOT_FOUND);
            if (invocation.request().kind() == CapabilityDescriptor.Kind.TOOL && !free) {
                var fixed = toolSnapshots.toolSnapshot(hash(id(invocation)), ownerKey(command.invocation().owner()));
                require(fixed != null && CanonicalJson.sha256(fixed.snapshot()).equals(fixed.payloadDigest()), INVALID_STATE);
                var snapshot = codec.decode(fixed.snapshot(), com.arte.ainew.pojo.tool.ToolExecutionSnapshot.class);
                var price = snapshot.binding().tool().tool().price();
                require(snapshot.request().equals(invocation.request()) && price != null && price.rate().equals(command.rate())
                        && price.perCall().equals(command.amount()), INVALID_STATE);
                budget.ensureToolPriceGuard(hash(price.rate().toString()));
                require(!budget.toolPriceBlocked(hash(price.rate().toString())), INVALID_STATE);
            }
            if (free) {
                // FREE 是内部命令，仍禁止模型或带预算引用的调用绕过原有预留。
                require(invocation.request().kind() == CapabilityDescriptor.Kind.TOOL && invocation.request().context().budgetRef() == null, INVALID_STATE);
            }
            var created = createAttemptLocked(new CreateAttempt(command.invocation(), command.attemptId(),
                    command.claim().workerId(), command.attemptLease()), invocation);
            var running = created.invocation();
            var guard = Guard.from(command.invocation().owner(), running, created.attempt());
            var attempt = guarded(running, guard, created.attempt());
            if (free) {
                claimed(command.claim(), claim);
                var ready = checked(running, guard, attempt);
                var dispatched = markDispatchLocked(new Dispatch(guard, CanonicalJson.key(ready.attemptId(), "remote-request")), running, ready, null);
                return StoreOutcome.applied(new DispatchPreparationStore.PreparedDispatch(running, dispatched, true,
                        DispatchPreparationStore.BillingMode.FREE));
            }
            var ref = running.request().context().budgetRef();
            require(ref != null, NOT_FOUND);
            var account = workspaceSnapshot(budget.accountSnapshot(hash(ref), true), BudgetCommands.Account.class);
            require(account != null, NOT_FOUND);
            require(account.owner().equals(command.invocation().owner()), OWNER_MISMATCH);
            var reserve = new BudgetCommands.Reserve(guard, CanonicalJson.key(attempt.attemptId(), "reservation"), command.amount(),
                    command.rate(), command.retention());
            ReservedAttempt reserved;
            try {
                reserved = reserveLocked(reserve, running, attempt, account, LeasePurpose.EXECUTE, runGuard);
            } catch (Rejected rejection) {
                // available 检查在任何预留写入前执行；只保留可正常结束的未发送 Attempt。
                if (rejection.code != INSUFFICIENT_BUDGET) throw rejection;
                claimed(command.claim(), claim);
                guarded(running, guard, attempt);
                return StoreOutcome.applied(new DispatchPreparationStore.PreparedDispatch(running, attempt, false));
            }
            // 持锁期间也可能经过租约截止点，提交派发前必须再次按数据库时钟检查。
            claimed(command.claim(), claim);
            var ready = checked(running, Guard.from(command.invocation().owner(), running, reserved.attempt()), reserved.attempt());
            var dispatched = markDispatchLocked(new Dispatch(Guard.from(command.invocation().owner(), running, ready),
                    CanonicalJson.key(ready.attemptId(), "remote-request")), running, ready, reserved.reservation());
            return StoreOutcome.applied(new DispatchPreparationStore.PreparedDispatch(running, dispatched, true));
        });
    }

    private CreatedAttempt createAttemptLocked(CreateAttempt command, Invocation invocation) {
        require(invocation.state() != Invocation.State.WAITING_APPROVAL, INVALID_STATE);
        if (invocation.request().kind() == CapabilityDescriptor.Kind.TOOL && invocation.state() == Invocation.State.QUEUED
                && invocation.activeAttemptId() == null) {
            var approved = ToolApprovalRecords.read(toolApprovals.find(hash(id(invocation)), true), codec);
            require(approved != null && approved.state() == ToolApproval.State.APPROVED, INVALID_STATE);
            ToolApprovalRecords.snapshot(approved, invocation, toolSnapshots, codec);
        }
        scheduling.beforeStart(invocation);
        version(invocation, command.invocation());
        require(operation(invocation, CANCEL_REQUEST_KEY) == null, INVALID_STATE);
        require(!invocation.state().terminal() && invocation.request().options().deadline().isAfter(now()), INVALID_STATE);
        if (invocation.activeAttemptId() != null) {
            var previous = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
            require(previous.state() == Attempt.State.FAILED || previous.state() == Attempt.State.TIMED_OUT
                    || previous.state() == Attempt.State.INTERRUPTED, INVALID_STATE);
            require(previous.error().retryable() && previous.error().certainty() == ExecutionError.Certainty.KNOWN
                    && (previous.dispatch() == Attempt.Dispatch.NOT_STARTED
                    || previous.error().sideEffect() == ExecutionError.SideEffect.NONE), RECONCILIATION_REQUIRED);
        }
        if (invocation.state() == Invocation.State.QUEUED && invocation.activeAttemptId() != null) {
            var previous = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
            require(safelyRejected(previous) && event.writtenBytes(hash(id(invocation))) == 0, RECONCILIATION_REQUIRED);
            if (previous.budgetReservationId() != null) {
                var reservation = workspaceSnapshot(budget.reservationSnapshot(hash(previous.budgetReservationId()), true), BudgetReservation.class);
                require(reservation != null && reservation.state() == BudgetReservation.State.RELEASED, RECONCILIATION_REQUIRED);
            }
        }
        lock(hash("attempt-id", command.attemptId()));
        require(workspaceSnapshot(execution.attemptSnapshot(hash(command.attemptId()), false), Attempt.class) == null, IDEMPOTENCY_CONFLICT);
        var counters = execution.attemptCounters(hash(id(invocation)));
        int number = counters.nextAttempt() + 1;
        require(number <= invocation.request().options().maxAttempts(), INVALID_STATE);
        long fence = Math.addExact(counters.nextFence(), 1);
        var createdAt = now();
        var attempt = new Attempt(command.attemptId(), id(invocation), number, command.workerId(), fence,
                createdAt.plus(command.lease()), 0, Attempt.State.CREATED, Attempt.Dispatch.NOT_STARTED, null, null,
                Usage.unknown(), null, createdAt, createdAt);
        execution.insertAttempt(hash(attempt.attemptId()), hash(id(invocation)), number, LeasePurpose.EXECUTE.name(), codec.encode(attempt));
        execution.advanceAttemptCounters(number, fence, hash(id(invocation)));
        var running = state(invocation, Invocation.State.RUNNING, attempt.attemptId(), null, null, createdAt);
        save(running);
        event(running, attempt.attemptId(), new ExecutionPayload.Status(Invocation.State.RUNNING), createdAt);
        scheduling.started(running);
        return new CreatedAttempt(running, attempt);
    }

    @Override
    public Mono<StoreOutcome<Attempt>> acquireLease(AcquireLease command) {
        return outcome(() -> {
            var invocation = invocation(command.invocation());
            version(invocation, command.invocation());
            var attempt = attempt(invocation, command.attemptId(), command.expectedAttemptVersion());
            require(!attempt.leaseExpiresAt().isAfter(now()), LEASE_LOST);
            require(!invocation.state().terminal() || invocation.state() == Invocation.State.UNKNOWN, INVALID_STATE);
            if (command.purpose() == LeasePurpose.EXECUTE) {
                require(attempt.dispatch() == Attempt.Dispatch.NOT_STARTED, RECONCILIATION_REQUIRED);
                require(attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING, INVALID_STATE);
                require(invocation.request().options().deadline().isAfter(now()), INVALID_STATE);
            } else {
                require(attempt.dispatch() != Attempt.Dispatch.NOT_STARTED, INVALID_STATE);
            }
            long fence = Math.addExact(execution.nextFence(hash(id(invocation))), 1);
            var claimed = changed(attempt, attempt.state(), attempt.dispatch(), attempt.remoteRequestId(),
                    attempt.budgetReservationId(), attempt.usage(), attempt.error(), command.workerId(), fence, now().plus(command.lease()));
            save(claimed);
            execution.savePurpose(command.purpose().name(), hash(attempt.attemptId()));
            execution.saveNextFence(fence, hash(id(invocation)));
            return StoreOutcome.applied(claimed);
        });
    }

    @Override
    public Mono<StoreOutcome<Attempt>> renewLease(Guard guard, Duration lease) {
        validLease(lease);
        return outcome(() -> {
            var invocation = invocation(guard.invocation());
            var attempt = guarded(invocation, guard);
            require(!invocation.state().terminal() || invocation.state() == Invocation.State.UNKNOWN, INVALID_STATE);
            var renewed = changed(attempt, attempt.state(), attempt.dispatch(), attempt.remoteRequestId(), attempt.budgetReservationId(),
                    attempt.usage(), attempt.error(), attempt.workerId(), attempt.fencingToken(), now().plus(lease));
            save(renewed);
            return StoreOutcome.applied(renewed);
        });
    }

    @Override
    public Mono<StoreOutcome<Attempt>> markDispatch(Dispatch command) {
        return markDispatch(command, () -> {
        });
    }

    @Override
    public Mono<StoreOutcome<Attempt>> markDispatch(Dispatch command, Runnable authorization) {
        Objects.requireNonNull(authorization);
        return outcome(() -> {
            requirePhysicalTransaction();
            authorization.run();
            var invocation = invocation(command.guard().invocation());
            require(invocation.request().context().parentExecutionId() == null, INVALID_STATE);
            return StoreOutcome.applied(markDispatchLocked(command, invocation, checked(invocation, command.guard(), null), null));
        });
    }

    private Attempt markDispatchLocked(Dispatch command, Invocation invocation, Attempt attempt, BudgetReservation knownReservation) {
        boolean cancelled = operation(invocation, CANCEL_REQUEST_KEY) != null;
        // 已知预留仅来自本事务新建的 EXECUTE Attempt，否则仍读取权威 purpose 和预留记录。
        var leasePurpose = knownReservation == null ? purpose(attempt) : LeasePurpose.EXECUTE;
        BudgetReservation reservation = knownReservation;
        if (invocation.request().context().budgetRef() != null && attempt.budgetReservationId() != null && reservation == null)
            reservation = workspaceSnapshot(budget.reservationSnapshot(hash(attempt.budgetReservationId()), true), BudgetReservation.class);
        // 所有可能等待的锁定读取完成后，按同一新数据库时刻核验并构造派发记录。
        var at = now();
        require(attempt.leaseExpiresAt().isAfter(at), LEASE_LOST);
        require(!cancelled, INVALID_STATE);
        require(!invocation.state().terminal() && invocation.request().options().deadline().isAfter(at), INVALID_STATE);
        require(leasePurpose == LeasePurpose.EXECUTE && attempt.dispatch() == Attempt.Dispatch.NOT_STARTED
                && (attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING), INVALID_STATE);
        if (invocation.request().context().budgetRef() != null)
            require(reservation != null && reservation.state() == BudgetReservation.State.RESERVED
                    && reservation.expiresAt().isAfter(at), INSUFFICIENT_BUDGET);
        var dispatched = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                attempt.fencingToken(), attempt.leaseExpiresAt(), attempt.version() + 1, Attempt.State.RUNNING,
                Attempt.Dispatch.MAY_HAVE_EXECUTED, command.remoteRequestId(), attempt.budgetReservationId(),
                attempt.usage(), null, attempt.createdAt(), at);
        save(dispatched);
        return dispatched;
    }

    /**
     * 终态、事件和本调用占用在同一物理事务提交；本地终止不改变预算或远端结果事实。
     * UNKNOWN 只对耐久请求及会话／候选关联均确认的普通文本释放。子执行从不释放父 Run。
     * 沿用 Invocation → 会话的收尾锁序，受理只读取来源 Invocation 而不反向领取其行锁。
     */
    private void releaseConversationIfUnblocked(Invocation completed) {
        requirePhysicalTransaction();
        if (completed.conversation() == null || completed.request().context().parentExecutionId() != null) return;
        Conversation conversation = null;
        Turn turn = null;
        if (completed.state() == Invocation.State.UNKNOWN && completed.ordinaryTextRequest()) {
            var link = completed.conversation();
            conversation = workspaceSnapshot(admission.conversationSnapshot(hash(link.conversationId()), true), Conversation.class);
            turn = workspaceSnapshot(admission.turnSnapshot(hash(link.turnId()), false), Turn.class);
        }
        if (!ConversationExecutionPolicy.blocksConversation(completed, conversation, turn)) {
            // SQL 同时比较 active_kind=INVOCATION 和原调用 ID；旧费用收尾不能清空新调用或父 Run。
            admission.releaseConversation(hash(completed.conversation().conversationId()), hash(id(completed)));
        }
    }

    private static final String CANCEL_REQUEST_KEY = hash("control-cancel-requested", "v1");

    private boolean userStoppedGeneration(Invocation invocation) {
        return invocation.userStoppedGeneration() && operation(invocation, CANCEL_REQUEST_KEY) != null;
    }

    /**
     * 调用方已经持有 Invocation 行锁，业务写入前复核与通用取消同一耐久事实。
     */
    boolean cancellationRequestedInCurrentTransaction(Invocation invocation) {
        return operation(invocation, CANCEL_REQUEST_KEY) != null;
    }

    @Override
    public Mono<Boolean> cancellationRequested(ExecutionOwner owner, String invocationId) {
        return find(owner, invocationId).flatMap(value -> tx(() -> operation(value, CANCEL_REQUEST_KEY) != null))
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<StoreOutcome<ControlReceipt>> requestControl(ExecutionOwner owner, ExecutionControlRequest request) {
        return requestControl(owner, request, () -> {
        });
    }

    @Override
    public Mono<StoreOutcome<ControlReceipt>> requestControl(ExecutionOwner owner, ExecutionControlRequest request, Runnable authorization) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(authorization, "authorization");
        return outcome(() -> {
            var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(request.invocationId()), true), Invocation.class);
            // 不存在和不属于当前主体均返回 NOT_FOUND，不泄露其他主体的执行记录。
            require(invocation != null && ExecutionOwners.from(invocation.request().context()).equals(owner), NOT_FOUND);
            authorization.run();
            var key = hash("control", request.command().name(), request.commandKey());
            var digest = hash(ownerKey(owner), id(invocation), request.command().name());
            var previous = operation(invocation, key);
            if (previous != null) {
                require(previous.digest().equals(digest), IDEMPOTENCY_CONFLICT);
                return StoreOutcome.replayed(codec.decode(previous.resultSnapshot(), ControlReceipt.class));
            }
            var result = request.command() != ControlReceipt.Command.CANCEL ? ControlReceipt.Outcome.UNSUPPORTED
                    : invocation.state().terminal() ? ControlReceipt.Outcome.ALREADY_TERMINAL : ControlReceipt.Outcome.ACCEPTED;
            var receipt = new ControlReceipt(request.commandId(), id(invocation), request.command(), result, now());
            var control = event(invocation, invocation.activeAttemptId(), new ExecutionPayload.Control(receipt));
            execution.insertCompletion(hash(id(invocation)), key, digest, control.sequence(), 1, codec.encode(receipt));
            if (result == ControlReceipt.Outcome.ACCEPTED && operation(invocation, CANCEL_REQUEST_KEY) == null) {
                // 固定标记不随 CONTROL 事件裁剪消失；其他实例和重启后的 Worker 均可读取。
                execution.insertCompletion(hash(id(invocation)), CANCEL_REQUEST_KEY, digest, control.sequence(), 1, codec.encode(receipt));
                var attempt = invocation.activeAttemptId() == null ? null
                        : workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
                if (attempt == null || attempt.dispatch() == Attempt.Dispatch.NOT_STARTED || safelyRejected(attempt)) {
                    var error = new ExecutionError("INVOCATION_CANCELLED", ExecutionError.Phase.INVOCATION, false,
                            ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
                    if (attempt != null) {
                        long fence = Math.addExact(execution.nextFence(hash(id(invocation))), 1);
                        save(changed(attempt, Attempt.State.CANCELLED, attempt.dispatch(), attempt.remoteRequestId(),
                                attempt.budgetReservationId(), attempt.usage(), error, attempt.workerId(), fence, attempt.leaseExpiresAt()));
                        execution.saveNextFence(fence, hash(id(invocation)));
                    }
                    var cancelled = state(invocation, Invocation.State.CANCELLED, invocation.activeAttemptId(), null, error);
                    closePendingApproval(invocation, Invocation.State.CANCELLED);
                    save(cancelled);
                    event(cancelled, cancelled.activeAttemptId(), new ExecutionPayload.Terminal(cancelled.state(), null, error));
                    releaseConversationIfUnblocked(cancelled);
                    // 原 DISPATCH Outbox 负责恢复预算释放，不在控制事务中调用外部服务。
                }
            }
            return StoreOutcome.applied(receipt);
        });
    }

    @Override
    public Mono<StoreOutcome<Invocation>> stopExpired(Version target) {
        return outcome(() -> {
            var invocation = invocation(target);
            version(invocation, target);
            require(!invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
            require(!attempt.leaseExpiresAt().isAfter(now()), LEASE_LOST);
            boolean uncertain = attempt.dispatch() != Attempt.Dispatch.NOT_STARTED;
            if (invocation.request().kind() == CapabilityDescriptor.Kind.TOOL && uncertain) {
                // 与 TOOL 结果写入共用 Invocation 行锁，避免“查无结果”与并发保存成功事实交错丢失。
                require(payload.result(CanonicalJson.key(ownerKey(target.owner()), id(invocation), attempt.attemptId(), "tool-result")) == null,
                        VERSION_CONFLICT);
            }
            var cancelled = operation(invocation, CANCEL_REQUEST_KEY) != null;
            var error = new ExecutionError(cancelled ? "INVOCATION_CANCELLED" : "WORKER_LEASE_EXPIRED", ExecutionError.Phase.DISPATCH, false,
                    uncertain ? ExecutionError.SideEffect.POSSIBLE : ExecutionError.SideEffect.NONE,
                    uncertain ? ExecutionError.Certainty.UNKNOWN : ExecutionError.Certainty.KNOWN,
                    invocation.request().context().traceId());
            var terminal = new ExecutionPayload.Terminal(uncertain ? Invocation.State.UNKNOWN : cancelled ? Invocation.State.CANCELLED : Invocation.State.INTERRUPTED, null, error);
            long fence = Math.addExact(execution.nextFence(hash(id(invocation))), 1);
            save(changed(attempt, Attempt.State.valueOf(terminal.state().name()), attempt.dispatch(), attempt.remoteRequestId(),
                    attempt.budgetReservationId(), attempt.usage(), error, attempt.workerId(), fence, attempt.leaseExpiresAt()));
            execution.saveNextFence(fence, hash(id(invocation)));
            var completed = state(invocation, terminal.state(), attempt.attemptId(), null, error);
            save(completed);
            event(completed, attempt.attemptId(), terminal);
            releaseConversationIfUnblocked(completed);
            return StoreOutcome.applied(completed);
        });
    }

    @Override
    public Mono<StoreOutcome<Attempt>> updateConditionally(FailAttempt command) {
        return outcome(() -> {
            var invocation = invocation(command.guard().invocation());
            var attempt = guarded(invocation, command.guard());
            require(!invocation.state().terminal() && purpose(attempt) == LeasePurpose.EXECUTE
                    && (attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING), INVALID_STATE);
            require(attempt.dispatch() == Attempt.Dispatch.NOT_STARTED || command.error().sideEffect() == ExecutionError.SideEffect.NONE,
                    RECONCILIATION_REQUIRED);
            var failed = changed(attempt, command.state(), attempt.dispatch(), attempt.remoteRequestId(), attempt.budgetReservationId(),
                    command.usage(), command.error());
            save(failed);
            return StoreOutcome.applied(failed);
        });
    }

    private static boolean safelyRejected(Attempt attempt) {
        return (attempt.state() == Attempt.State.FAILED || attempt.state() == Attempt.State.INTERRUPTED
                || attempt.state() == Attempt.State.CANCELLED || attempt.state() == Attempt.State.TIMED_OUT)
                && attempt.error() != null && attempt.error().certainty() == ExecutionError.Certainty.KNOWN
                && attempt.error().sideEffect() == ExecutionError.SideEffect.NONE;
    }

    @Override
    public Mono<StoreOutcome<Invocation>> queue(Version target) {
        return outcome(() -> {
            var invocation = invocation(target);
            version(invocation, target);
            require(!invocation.state().terminal(), INVALID_STATE);
            if (invocation.state() == Invocation.State.QUEUED) return StoreOutcome.replayed(invocation);
            require(invocation.activeAttemptId() == null, INVALID_STATE);
            return StoreOutcome.applied(saveQueued(invocation));
        });
    }

    private Invocation saveQueued(Invocation invocation) {
        var queued = state(invocation, Invocation.State.QUEUED, invocation.activeAttemptId(), null, null);
        save(queued);
        event(queued, queued.activeAttemptId(), new ExecutionPayload.Status(Invocation.State.QUEUED));
        return queued;
    }

    private Invocation saveRetry(Invocation invocation, String attemptId, Duration backoff) {
        ContractChecks.require(backoff != null && !backoff.isNegative()
                && backoff.compareTo(Duration.ofMinutes(1)) <= 0, "Invalid retry backoff");
        var queued = saveQueued(invocation);
        scheduling.retry(queued);
        var schedule = new RetrySchedule(attemptId, now().plus(backoff));
        String encoded = codec.encode(schedule);
        execution.insertCompletion(hash(id(invocation)), operationKey("retry-schedule", attemptId), hash(encoded),
                event.nextSequence(hash(id(invocation))), 0, encoded);
        return queued;
    }

    @Override
    public Mono<Instant> retryNotBefore(ExecutionOwner owner, String invocationId, String attemptId) {
        return tx(() -> {
            var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(invocationId), false), Invocation.class);
            if (invocation == null || !ExecutionOwners.from(invocation.request().context()).equals(owner)) return null;
            var schedule = operation(invocation, operationKey("retry-schedule", attemptId));
            return schedule == null ? null : codec.decode(schedule.resultSnapshot(), RetrySchedule.class).notBefore();
        });
    }

    @Override
    public Mono<StoreOutcome<Invocation>> queueRetry(FailAttempt command, Duration backoff) {
        return outcome(() -> {
            var invocation = invocation(command.guard().invocation());
            var attempt = guarded(invocation, command.guard());
            require(!invocation.state().terminal() && purpose(attempt) == LeasePurpose.EXECUTE
                    && (attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING), INVALID_STATE);
            require(command.error().retryable() && command.error().certainty() == ExecutionError.Certainty.KNOWN
                    && command.error().sideEffect() == ExecutionError.SideEffect.NONE, RECONCILIATION_REQUIRED);
            require(attempt.attemptNumber() < invocation.request().options().maxAttempts()
                    && invocation.request().options().deadline().isAfter(now())
                    && operation(invocation, CANCEL_REQUEST_KEY) == null, INVALID_STATE);
            require(event.writtenBytes(hash(id(invocation))) == 0, RECONCILIATION_REQUIRED);
            save(changed(attempt, command.state(), attempt.dispatch(), attempt.remoteRequestId(),
                    attempt.budgetReservationId(), command.usage(), command.error()));
            return StoreOutcome.applied(saveRetry(invocation, attempt.attemptId(), backoff));
        });
    }

    @Override
    public Mono<StoreOutcome<Invocation>> queueExpiredRetry(Version target, Duration backoff) {
        return outcome(() -> {
            var invocation = invocation(target);
            version(invocation, target);
            require(!invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
            require(!attempt.leaseExpiresAt().isAfter(now()), LEASE_LOST);
            require(attempt.dispatch() == Attempt.Dispatch.NOT_STARTED
                    && (attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING), RECONCILIATION_REQUIRED);
            require(attempt.attemptNumber() < invocation.request().options().maxAttempts()
                    && invocation.request().options().deadline().isAfter(now())
                    && operation(invocation, CANCEL_REQUEST_KEY) == null, INVALID_STATE);
            var error = new ExecutionError("WORKER_LEASE_EXPIRED", ExecutionError.Phase.DISPATCH, true,
                    ExecutionError.SideEffect.NONE, ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
            long fence = Math.addExact(execution.nextFence(hash(id(invocation))), 1);
            save(changed(attempt, Attempt.State.INTERRUPTED, attempt.dispatch(), attempt.remoteRequestId(),
                    attempt.budgetReservationId(), attempt.usage(), error, attempt.workerId(), fence, attempt.leaseExpiresAt()));
            execution.saveNextFence(fence, hash(id(invocation)));
            return StoreOutcome.applied(saveRetry(invocation, attempt.attemptId(), backoff));
        });
    }

    @Override
    public Mono<StoreOutcome<Invocation>> stopQueued(Version target, ExecutionPayload.Terminal terminal) {
        return outcome(() -> {
            var invocation = invocation(target);
            version(invocation, target);
            require(invocation.state() == Invocation.State.QUEUED && invocation.activeAttemptId() != null
                    && terminal.result() == null && terminal.error() != null
                    && terminal.error().certainty() == ExecutionError.Certainty.KNOWN
                    && terminal.error().sideEffect() == ExecutionError.SideEffect.NONE
                    && (terminal.state() == Invocation.State.FAILED || terminal.state() == Invocation.State.TIMED_OUT
                    || terminal.state() == Invocation.State.CANCELLED), INVALID_STATE);
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
            require(safelyRejected(attempt), RECONCILIATION_REQUIRED);
            // 保留已失败 Attempt 的原证据，不能把供应商拒绝改写成未知取消。
            var completed = state(invocation, terminal.state(), attempt.attemptId(), null, terminal.error());
            save(completed);
            event(completed, attempt.attemptId(), terminal);
            releaseConversationIfUnblocked(completed);
            return StoreOutcome.applied(completed);
        });
    }

    private String operationKey(String kind, String key) {
        return hash(kind, key);
    }

    private OperationRow operation(Invocation invocation, String key) {
        var rows = execution.operation(hash(id(invocation)), key);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Override
    public Mono<StoreOutcome<Invocation>> commitCompletion(CompleteBeforeAttempt command) {
        return outcome(() -> completeBeforeAttemptLocked(command));
    }

    private StoreOutcome<Invocation> completeBeforeAttemptLocked(CompleteBeforeAttempt command) {
        var invocation = invocation(command.invocation());
        var key = operationKey("completion", command.completionKey());
        var digest = hash("before-attempt", command.terminal().toString());
        var previous = operation(invocation, key);
        if (previous != null) {
            require(digest.equals(previous.digest()), IDEMPOTENCY_CONFLICT);
            return StoreOutcome.replayed(codec.decode(previous.resultSnapshot(), Invocation.class));
        }
        version(invocation, command.invocation());
        require(invocation.activeAttemptId() == null && invocation.state().canTransitionTo(command.terminal().state()), INVALID_STATE);
        var completed = state(invocation, command.terminal().state(), null, null, command.terminal().error());
        closePendingApproval(invocation, completed.state());
        save(completed);
        var terminal = event(completed, null, command.terminal());
        execution.insertCompletion(hash(id(invocation)), key, digest, terminal.sequence(), 1, codec.encode(completed));
        releaseConversationIfUnblocked(completed);
        return StoreOutcome.applied(completed);
    }

    @Override
    public Mono<StoreOutcome<Invocation>> commitCompletion(Complete command) {
        Objects.requireNonNull(command);
        return outcome(() -> completeLocked(command));
    }

    private StoreOutcome<Invocation> completeLocked(Complete command) {
        var invocation = invocation(command.guard().invocation());
        var key = operationKey("completion", command.completionKey());
        String digest = hash(command.guard().attemptId(), command.terminal().toString(), command.usage().toString(),
                Objects.toString(command.evidenceRef(), ""));
        var previous = operation(invocation, key);
        if (previous != null) {
            require(digest.equals(previous.digest()), IDEMPOTENCY_CONFLICT);
            return StoreOutcome.replayed(codec.decode(previous.resultSnapshot(), Invocation.class));
        }
        var attempt = guarded(invocation, command.guard());
        require(invocation.state().canTransitionTo(command.terminal().state()), INVALID_STATE);
        boolean reconciliation = purpose(attempt) == LeasePurpose.RECONCILE;
        require(!reconciliation || command.evidenceRef() != null && command.terminal().state() != Invocation.State.UNKNOWN, INVALID_STATE);
        require(invocation.state() != Invocation.State.UNKNOWN || reconciliation, RECONCILIATION_REQUIRED);
        require(command.terminal().state() != Invocation.State.SUCCEEDED || attempt.dispatch() != Attempt.Dispatch.NOT_STARTED
                && (reconciliation || attempt.state() == Attempt.State.RUNNING), INVALID_STATE);
        require(command.terminal().state() != Invocation.State.UNKNOWN || attempt.dispatch() != Attempt.Dispatch.NOT_STARTED,
                INVALID_STATE);
        // 已校验并保存的模型终止响应可证明输出不完整；其他可能执行的失败仍需 NONE 或远端核对。
        if (!reconciliation && attempt.dispatch() != Attempt.Dispatch.NOT_STARTED
                && command.terminal().state() != Invocation.State.SUCCEEDED && command.terminal().state() != Invocation.State.UNKNOWN) {
            var terminal = command.terminal();
            boolean verifiedOutput = terminal.state() == Invocation.State.FAILED && terminal.result() != null
                    && terminal.result().partial() && terminal.result().resultType().equals("model-result") && terminal.error() != null
                    && terminal.error().code().equals("MODEL_OUTPUT_INCOMPLETE")
                    && terminal.error().phase() == ExecutionError.Phase.OUTPUT
                    && terminal.error().certainty() == ExecutionError.Certainty.KNOWN
                    && terminal.error().sideEffect() == ExecutionError.SideEffect.CONFIRMED
                    && ("model-result:" + terminal.result().resultId()).equals(command.evidenceRef());
            if (verifiedOutput) {
                var ref = terminal.result();
                var row = payload.result(ref.resultId());
                verifiedOutput = row != null && row.partial() == 1 && row.resultType().equals("model-result")
                        && row.ownerKey().equals(ownerKey(command.guard().invocation().owner()))
                        && row.invocationKey().equals(hash(id(invocation))) && row.attemptKey().equals(hash(attempt.attemptId()))
                        && row.schemaVersion() == ref.schemaVersion() && row.payloadDigest().equals(ref.contentDigest())
                        && row.payloadDigest().equals(CanonicalJson.sha256(row.workspaceSnapshot()));
                if (verifiedOutput) {
                    var value = codec.decode(row.workspaceSnapshot(), InvocationResult.class);
                    verifiedOutput = value instanceof InvocationResult.Generation generation && !generation.value().complete()
                            && generation.value().usage().equals(command.usage());
                }
            }
            require(terminal.error() != null && terminal.error().sideEffect() == ExecutionError.SideEffect.NONE
                    || verifiedOutput, RECONCILIATION_REQUIRED);
        }
        verifyToolCompletion(invocation, attempt, command.terminal());
        var completed = state(invocation, command.terminal().state(), attempt.attemptId(), command.terminal().result(), command.terminal().error());
        var attemptState = Attempt.State.valueOf(completed.state().name());
        var dispatch = completed.state() == Invocation.State.SUCCEEDED ? Attempt.Dispatch.CONFIRMED : attempt.dispatch();
        save(changed(attempt, attemptState, dispatch, attempt.remoteRequestId(), attempt.budgetReservationId(),
                command.usage(), completed.error()));
        save(completed);
        var terminal = event(completed, attempt.attemptId(), command.terminal());
        execution.insertVerifiedCompletion(hash(id(invocation)), key, digest, terminal.sequence(), 1, codec.encode(completed), command.evidenceRef());
        releaseConversationIfUnblocked(completed);
        if (completed.state() == Invocation.State.SUCCEEDED && completed.replacesInvocationId() != null) {
            selectCompletedCandidate(completed);
        }
        // 费用结算有独立证据与去重键；执行结束不能隐式释放预算。
        return StoreOutcome.applied(completed);
    }

    /**
     * 只给同库核对工作项使用：沿用原 Attempt，禁止借收尾生成新的执行资格。
     */
    Attempt claimToolOutcomeInCurrentTransaction(Invocation expected, String worker, Duration lease) {
        var current = invocation(new Version(ExecutionOwners.from(expected.request().context()), id(expected), expected.version()));
        require(current.state() == Invocation.State.UNKNOWN && current.request().kind() == CapabilityDescriptor.Kind.TOOL
                && current.activeAttemptId() != null, INVALID_STATE);
        version(current, new Version(ExecutionOwners.from(expected.request().context()), id(expected), expected.version()));
        var old = workspaceSnapshot(execution.attemptSnapshot(hash(current.activeAttemptId()), true), Attempt.class);
        require(old != null && old.state() == Attempt.State.UNKNOWN && old.dispatch() != Attempt.Dispatch.NOT_STARTED, INVALID_STATE);
        require(purpose(old) != LeasePurpose.RECONCILE || !old.leaseExpiresAt().isAfter(now()), LEASE_LOST);
        long fence = Math.addExact(execution.nextFence(hash(id(current))), 1);
        var claimed = changed(old, old.state(), old.dispatch(), old.remoteRequestId(), old.budgetReservationId(), old.usage(), old.error(), worker, fence, now().plus(lease));
        save(claimed);
        execution.savePurpose(LeasePurpose.RECONCILE.name(), hash(old.attemptId()));
        execution.saveNextFence(fence, hash(id(current)));
        return claimed;
    }

    StoreOutcome<Invocation> completeToolOutcomeInCurrentTransaction(Complete command) {
        var current = invocation(command.guard().invocation());
        require(current.state() == Invocation.State.UNKNOWN && current.request().kind() == CapabilityDescriptor.Kind.TOOL, INVALID_STATE);
        return completeLocked(command);
    }

    /**
     * 恢复只关联原 Attempt 的固定结果槽；工作项、过期租约、fencing 与终态事件同事务收敛，不授予新派发权。
     * 与取消串行：已经完成的工具事实保持原义，取消意图不能抹掉已保存的成功结果。
     */
    @Override
    public Mono<StoreOutcome<Invocation>> completeStoredToolResult(ToolRecoveryStore.CompleteStored command) {
        Objects.requireNonNull(command);
        return outcome(() -> {
            var invocation = invocation(command.invocation());
            version(invocation, command.invocation());
            require(invocation.request().kind() == CapabilityDescriptor.Kind.TOOL
                    && !invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
            var messages = outbox.lockMessage(command.claim().messageId());
            require(!messages.isEmpty() && command.claim().kind() == OutboxMessage.Kind.DISPATCH
                    && command.claim().owner().equals(command.invocation().owner())
                    && command.claim().invocationId().equals(id(invocation)), INVALID_STATE);
            claimed(command.claim(), messages.getFirst());
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
            require(attempt != null && attempt.invocationId().equals(id(invocation)), INVALID_STATE);
            require(!attempt.leaseExpiresAt().isAfter(now()), LEASE_LOST);
            require(attempt.dispatch() != Attempt.Dispatch.NOT_STARTED, INVALID_STATE);
            var terminal = Objects.requireNonNull(command.terminal());
            require(terminal.result() != null && terminal.result().resultId().equals(CanonicalJson.key(
                    ownerKey(command.invocation().owner()), id(invocation), attempt.attemptId(), "tool-result"))
                    && invocation.state().canTransitionTo(terminal.state()), INVALID_STATE);
            verifyToolCompletion(invocation, attempt, terminal);
            long fence = Math.addExact(execution.nextFence(hash(id(invocation))), 1);
            var completed = state(invocation, terminal.state(), attempt.attemptId(), terminal.result(), terminal.error());
            save(changed(attempt, Attempt.State.valueOf(terminal.state().name()), terminal.state() == Invocation.State.SUCCEEDED
                            ? Attempt.Dispatch.CONFIRMED : attempt.dispatch(), attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(), terminal.error(),
                    command.claim().workerId(), fence, attempt.leaseExpiresAt()));
            execution.saveNextFence(fence, hash(id(invocation)));
            save(completed);
            var event = event(completed, attempt.attemptId(), terminal);
            execution.insertVerifiedCompletion(hash(id(invocation)), operationKey("completion", "tool-stored-recovery"),
                    hash(attempt.attemptId(), terminal.toString()), event.sequence(), 1, codec.encode(completed),
                    "tool-result:" + terminal.result().resultId());
            return StoreOutcome.applied(completed);
        });
    }

    /**
     * TOOL 终态引用必须指向本次尝试的真实结果字节，不能用错类型、跨 owner 或伪造摘要宣称成功。
     */
    private void verifyToolCompletion(Invocation invocation, Attempt attempt, ExecutionPayload.Terminal terminal) {
        if (invocation.request().kind() != CapabilityDescriptor.Kind.TOOL || terminal.result() == null) return;
        var ref = terminal.result();
        require(ref.resultType().equals("tool-result") && ref.schemaVersion() == 1, INVALID_STATE);
        var row = payload.result(ref.resultId());
        require(row != null && row.ownerKey().equals(ownerKey(ExecutionOwners.from(invocation.request().context())))
                && row.invocationKey().equals(hash(id(invocation))) && row.attemptKey().equals(hash(attempt.attemptId()))
                && row.resultType().equals(ref.resultType()) && row.schemaVersion() == ref.schemaVersion()
                && (row.partial() == 1) == ref.partial() && row.payloadDigest().equals(ref.contentDigest()), INVALID_STATE);
        if (!CanonicalJson.sha256(row.workspaceSnapshot()).equals(row.payloadDigest()))
            throw new IllegalStateException("Tool result bytes are corrupt");
        var decoded = codec.decode(row.workspaceSnapshot(), InvocationResult.class);
        require(decoded instanceof InvocationResult.Tool && invocation.request().input() instanceof ToolInvocation, INVALID_STATE);
        var value = ((InvocationResult.Tool) decoded).value();
        var input = (ToolInvocation) invocation.request().input();
        require(value.callId().equals(input.callId()) && Objects.equals(value.error(), terminal.error())
                && ref.partial() == (value.outcome() != ToolResult.Outcome.SUCCEEDED), INVALID_STATE);
        require(switch (terminal.state()) {
            case SUCCEEDED -> value.outcome() == ToolResult.Outcome.SUCCEEDED;
            case UNKNOWN -> value.outcome() == ToolResult.Outcome.UNKNOWN;
            default -> value.outcome() == ToolResult.Outcome.FAILED;
        }, INVALID_STATE);
    }

    private void selectCompletedCandidate(Invocation completed) {
        var link = completed.conversation();
        // 与 accept 相同顺序：先会话，再轮次；完整成功后才替换历史中采用的答案。
        var conversation = workspaceSnapshot(admission.conversationSnapshot(hash(link.conversationId()), true), Conversation.class);
        var turn = workspaceSnapshot(admission.turnSnapshot(hash(link.turnId()), true), Turn.class);
        require(turn != null && turn.candidates().getLast().equals(AnswerCandidate.invocation(id(completed))), INVALID_STATE);
        admission.saveTurn(codec.encode(Turn.typed(turn.turnId(), turn.conversationId(), turn.sequence(), turn.parentTurnId(),
                turn.supersedesTurnId(), turn.userMessage(), turn.candidates(), AnswerCandidate.invocation(id(completed)), turn.version() + 1,
                turn.createdAt(), updateTime(turn.updatedAt()))), hash(turn.turnId()));
        var updated = new Conversation(conversation.conversationId(), conversation.owner(), conversation.title(),
                conversation.version() + 1, conversation.chatProfile(), conversation.resources(), conversation.state(),
                conversation.createdAt(), conversationUpdateTime(conversation));
        var gate = admission.conversationGate(hash(link.conversationId()));
        admission.advanceTypedConversation(updated.version(), gate.activeInvocation(), gate.activeKind(), codec.encode(updated), hash(link.conversationId()));
    }

    private ExecutionEvent<?> event(Invocation invocation, String attemptId, ExecutionPayload payload) {
        return event(invocation, attemptId, payload, now());
    }

    private ExecutionEvent<?> event(Invocation invocation, String attemptId, ExecutionPayload payload, Instant at) {
        long sequence = Math.addExact(event.nextSequence(hash(id(invocation))), 1);
        String type = switch (payload) {
            case ExecutionPayload.OutputBatch ignored -> "output-batch";
            case ExecutionPayload.Status ignored -> "status";
            case ExecutionPayload.Control ignored -> "control";
            case ExecutionPayload.Terminal ignored -> "terminal";
            case ExecutionPayload.BudgetChanged ignored -> "budget-changed";
        };
        var event = new ExecutionEvent<>(1, id(invocation), attemptId, sequence, payload.eventKind(), at, type, 1, payload);
        persistEvent(invocation, event, codec.encode(event));
        return event;
    }

    private void persistEvent(Invocation invocation, ExecutionEvent<?> event, String encoded) {
        this.event.insertEvent(hash(id(invocation)), event.sequence(), encoded);
        this.event.saveNextSequence(event.sequence(), hash(id(invocation)));
        outbox(invocation, OutboxMessage.Kind.EVENT, event.sequence());
    }

    /**
     * 新 TOOL 行的首个序号已随 Invocation 初始化；事件和两份 Outbox 仍在同一受理事务提交。
     */
    private void initialToolEvents(Invocation invocation) {
        var payload = new ExecutionPayload.Status(Invocation.State.ACCEPTED);
        var initial = new ExecutionEvent<>(1, id(invocation), null, 1, payload.eventKind(), now(), "status", 1, payload);
        require(event.insertEvent(hash(id(invocation)), 1, codec.encode(initial)) == 1, INVALID_STATE);
        var owner = ExecutionOwners.from(invocation.request().context());
        var messages = List.of(
                new OutboxMapper.NewMessage(hash(id(invocation), "EVENT", "1"), "EVENT", 1),
                new OutboxMapper.NewMessage(hash(id(invocation), "DISPATCH", "0"), "DISPATCH", 0));
        require(outbox.insertMessages(hash(id(invocation)), id(invocation), owner.tenantId(), owner.workspaceId(),
                owner.subjectId(), messages) == messages.size(), INVALID_STATE);
        notifyOutboxAfterCommit(invocation, OutboxMessage.Kind.EVENT, 1);
        notifyOutboxAfterCommit(invocation, OutboxMessage.Kind.DISPATCH, 0);
    }

    private void outbox(Invocation invocation, OutboxMessage.Kind kind, long sequence) {
        var key = hash(id(invocation), kind.name(), Long.toString(sequence));
        var owner = ExecutionOwners.from(invocation.request().context());
        outbox.insertMessage(key, hash(id(invocation)), id(invocation), owner.tenantId(), owner.workspaceId(), owner.subjectId(), kind.name(), sequence);
        notifyOutboxAfterCommit(invocation, kind, sequence);
    }

    private void notifyOutboxAfterCommit(Invocation invocation, OutboxMessage.Kind kind, long sequence) {
        if (kind == OutboxMessage.Kind.EVENT || kind == OutboxMessage.Kind.DISPATCH) {
            // 回滚不通知。唤醒失败不改变已提交的业务结果，由统一 Outbox 恢复扫描兜底。
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            try {
                                (kind == OutboxMessage.Kind.EVENT ? eventWakeup : dispatchWakeup).run();
                            } catch (RuntimeException error) {
                                log.warn("AI outbox wakeup failed; outbox scan will recover, invocationId={}, kind={}, sequence={}, type={}",
                                        id(invocation), kind, sequence, error.getClass().getName());
                            }
                        }
                    });
        }
    }

    @Override
    public Mono<StoreOutcome<List<ExecutionEvent<?>>>> appendBatch(Append command) {
        return outcome(() -> {
            var invocation = invocation(command.guard().invocation());
            var key = operationKey("append", command.batchKey());
            var fingerprint = new ArrayList<String>();
            fingerprint.add(command.guard().attemptId());
            for (var batch : command.batches()) {
                fingerprint.add(codec.encode(new ExecutionEvent<>(1, id(invocation), command.guard().attemptId(), 1,
                        ExecutionEvent.Kind.OUTPUT, Instant.EPOCH, "output-batch", 1, batch)));
            }
            var digest = hash(fingerprint.toArray(String[]::new));
            var previous = operation(invocation, key);
            if (previous != null) {
                require(digest.equals(previous.digest()), IDEMPOTENCY_CONFLICT);
                long first = previous.firstSequence();
                int count = previous.eventCount();
                var values = events(invocation, first - 1, count);
                require(values.size() == count && values.getFirst().sequence() == first, CURSOR_EXPIRED);
                return StoreOutcome.replayed(values);
            }
            var attempt = guarded(invocation, command.guard());
            require(!invocation.state().terminal() && purpose(attempt) == LeasePurpose.EXECUTE
                    && attempt.state() == Attempt.State.RUNNING && attempt.dispatch() != Attempt.Dispatch.NOT_STARTED, INVALID_STATE);
            long sequence = event.nextSequence(hash(id(invocation)));
            var saved = new ArrayList<ExecutionEvent<?>>();
            var encoded = new ArrayList<String>();
            for (var batch : command.batches()) {
                sequence = Math.addExact(sequence, 1);
                var event = new ExecutionEvent<>(1, id(invocation), attempt.attemptId(), sequence, ExecutionEvent.Kind.OUTPUT,
                        now(), "output-batch", 1, batch);
                saved.add(event);
                encoded.add(codec.encode(event));
            }
            long bytes = encoded.stream().mapToLong(v -> v.getBytes(StandardCharsets.UTF_8).length).sum();
            long written = event.writtenBytes(hash(id(invocation)));
            require(bytes <= invocation.request().options().maxOutputBytes() - written, INVALID_STATE);
            for (int i = 0; i < saved.size(); i++) {
                persistEvent(invocation, saved.get(i), encoded.get(i));
            }
            conversationMetadata.assistantMessage(invocation, saved);
            event.addWrittenBytes(bytes, hash(id(invocation)));
            execution.insertAppend(hash(id(invocation)), key, digest, saved.getFirst().sequence(), saved.size());
            return StoreOutcome.applied(List.copyOf(saved));
        });
    }

    private List<ExecutionEvent<?>> events(Invocation invocation, long after, int limit) {
        return event.events(hash(id(invocation)), after, limit).stream().<ExecutionEvent<?>>map(value -> codec.decode(value, ExecutionEvent.class)).toList();
    }

    @Override
    public Mono<StoreOutcome<ExecutionEventStore.Page>> replay(ExecutionOwner owner, ExecutionEvent.Cursor cursor, int limit) {
        ContractChecks.range(limit, "limit", 1, 256);
        return outcome(() -> {
            var invocation = invocation(new Version(owner, cursor.executionId(), 0));
            long retained = event.retainedAfter(hash(id(invocation)));
            require(cursor.afterSequence() >= retained, CURSOR_EXPIRED);
            var events = events(invocation, cursor.afterSequence(), limit);
            long next = events.isEmpty() ? cursor.afterSequence() : events.getLast().sequence();
            return StoreOutcome.applied(new ExecutionEventStore.Page(events, new ExecutionEvent.Cursor(id(invocation), next), retained));
        });
    }

    @Override
    public Mono<List<OutboxMessage>> claim(OutboxMessage.Kind kind, String workerId, Duration lease, int limit) {
        Objects.requireNonNull(kind, "kind");
        ContractChecks.id(workerId, "workerId");
        validLease(lease);
        ContractChecks.range(limit, "limit", 1, 256);
        if (kind == OutboxMessage.Kind.DISPATCH && scheduling.enabled())
            return Mono.error(new IllegalStateException("Classified dispatch requires claimClass"));
        return tx(() -> {
            lock(hash("outbox", kind.name()));
            long current = now().toEpochMilli();
            long expiry = current + lease.toMillis();
            var messages = outbox.pendingMessages(kind.name(), current, limit).stream().map(row -> new OutboxMessage(row.messageKey(), row.invocationId(),
                    new ExecutionOwner(row.ownerTenant(), row.ownerWorkspace(), row.ownerSubject()), kind, row.sequenceNo(),
                    workerId, Math.addExact(row.token(), 1), Instant.ofEpochMilli(expiry))).toList();
            for (var message : messages) {
                outbox.claimMessage(workerId, message.fencingToken(), expiry, message.messageId());
            }
            return List.copyOf(messages);
        });
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> acknowledge(OutboxMessage message) {
        Objects.requireNonNull(message, "message");
        return outcome(() -> {
            var rows = outbox.lockMessage(message.messageId());
            require(!rows.isEmpty(), NOT_FOUND);
            var row = rows.getFirst();
            require(message.workerId().equals(row.workerId())
                    && message.fencingToken() == row.token()
                    && hash(message.executionId()).equals(row.invocationKey())
                    && message.owner().equals(new ExecutionOwner(row.ownerTenant(), row.ownerWorkspace(),
                    row.ownerSubject()))
                    && message.kind().name().equals(row.kind())
                    && message.eventSequence() == row.sequenceNo(), LEASE_LOST);
            if (row.delivered() == 1) {
                return StoreOutcome.replayed(message);
            }
            require(row.leaseUntil() > now().toEpochMilli(), LEASE_LOST);
            scheduling.validate(message, row);
            outbox.deliverMessage(message.messageId());
            scheduling.release(message);
            return StoreOutcome.applied(message);
        });
    }

    private void claimed(OutboxMessage message, OutboxRow row) {
        require(message.workerId().equals(row.workerId()) && message.fencingToken() == row.token()
                && hash(message.executionId()).equals(row.invocationKey())
                && message.owner().equals(new ExecutionOwner(row.ownerTenant(), row.ownerWorkspace(), row.ownerSubject()))
                && message.kind().name().equals(row.kind()) && message.eventSequence() == row.sequenceNo()
                && row.delivered() == 0 && row.leaseUntil() > now().toEpochMilli(), LEASE_LOST);
        scheduling.validate(message, row);
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> validateClaim(OutboxMessage message) {
        Objects.requireNonNull(message, "message");
        return outcome(() -> {
            var rows = outbox.lockMessage(message.messageId());
            require(!rows.isEmpty(), NOT_FOUND);
            claimed(message, rows.getFirst());
            return StoreOutcome.applied(message);
        });
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> renewClaim(OutboxMessage message, Duration lease) {
        Objects.requireNonNull(message, "message");
        validLease(lease);
        return outcome(() -> {
            var rows = outbox.lockMessage(message.messageId());
            require(!rows.isEmpty(), NOT_FOUND);
            claimed(message, rows.getFirst());
            var expiry = now().plus(lease);
            outbox.claimMessage(message.workerId(), message.fencingToken(), expiry.toEpochMilli(), message.messageId());
            scheduling.renew(message, expiry.toEpochMilli());
            // 限流表随 DDL 一起部署；不存在 Permit 时 UPDATE 不产生行。
            if (message.kind() == OutboxMessage.Kind.DISPATCH) {
                dispatchLimits.renew(message.messageId(), message.fencingToken(), expiry.toEpochMilli());
            }
            return StoreOutcome.applied(new OutboxMessage(message.messageId(), message.executionId(), message.owner(), message.kind(),
                    message.eventSequence(), message.workerId(), message.fencingToken(), expiry, message.workClass()));
        });
    }

    @Override
    public Mono<StoreOutcome<OutboxMessage>> defer(OutboxMessage message, Duration delay) {
        Objects.requireNonNull(delay, "delay");
        ContractChecks.require(!delay.isNegative() && delay.compareTo(Duration.ofHours(1)) <= 0, "Invalid dispatch delay");
        return outcome(() -> {
            var rows = outbox.lockMessage(message.messageId());
            require(!rows.isEmpty(), NOT_FOUND);
            claimed(message, rows.getFirst());
            outbox.claimMessage(null, message.fencingToken(), now().plus(delay).toEpochMilli(), message.messageId());
            scheduling.release(message);
            return StoreOutcome.applied(message);
        });
    }

    @Override
    public Mono<DispatchLimitStore.Decision> acquireDispatchPermit(OutboxMessage message, String modelKey,
                                                                   DispatchLimits limits) {
        return tx(() -> {
            require(message.kind() == OutboxMessage.Kind.DISPATCH, INVALID_STATE);
            lock(hash("dispatch-limits", "global"));
            var rows = outbox.lockMessage(message.messageId());
            require(!rows.isEmpty(), NOT_FOUND);
            var row = rows.getFirst();
            claimed(message, row);
            long current = now().toEpochMilli();
            dispatchLimits.expire(current);
            var existing = dispatchLimits.permit(message.messageId());
            if (!existing.isEmpty()) {
                require(existing.getFirst().token() == message.fencingToken(), LEASE_LOST);
                return new DispatchLimitStore.Decision(true, Duration.ZERO);
            }
            String tenant = hash(message.owner().tenantId());
            String user = hash(message.owner().tenantId(), message.owner().subjectId());
            String model = hash(modelKey);
            String[] dimensions = {"global", "tenant", "user", "model"};
            String[] scopes = {"global", tenant, user, model};
            int[] concurrency = {limits.globalConcurrency(), limits.tenantConcurrency(), limits.userConcurrency(), limits.modelConcurrency()};
            int[] rates = {limits.globalRequests(), limits.tenantRequests(), limits.userRequests(), limits.modelRequests()};
            long delay = 0;
            var windows = new ArrayList<DispatchLimitMapper.Window>();
            for (int i = 0; i < dimensions.length; i++) {
                if (dispatchLimits.active(dimensions[i], scopes[i], current) >= concurrency[i])
                    delay = Math.max(delay, 250);
                String bucket = hash("dispatch-rate", dimensions[i], scopes[i]);
                var stored = dispatchLimits.window(bucket);
                var window = stored.isEmpty() || stored.getFirst().startsAt() + limits.window().toMillis() <= current
                        ? new DispatchLimitMapper.Window(current, 0) : stored.getFirst();
                windows.add(window);
                if (window.requests() >= rates[i])
                    delay = Math.max(delay, window.startsAt() + limits.window().toMillis() - current);
            }
            if (delay > 0) return new DispatchLimitStore.Decision(false, Duration.ofMillis(delay));
            for (int i = 0; i < dimensions.length; i++) {
                String bucket = hash("dispatch-rate", dimensions[i], scopes[i]);
                if (dispatchLimits.window(bucket).isEmpty()) dispatchLimits.insertWindow(bucket, current);
                var window = windows.get(i);
                dispatchLimits.saveWindow(bucket, window.startsAt(), window.requests() + 1);
            }
            dispatchLimits.insertPermit(message.messageId(), message.fencingToken(), tenant, user, model, row.leaseUntil());
            return new DispatchLimitStore.Decision(true, Duration.ZERO);
        }).onErrorMap(Rejected.class, error -> AdmissionException.fromStoreRejection(error.code));
    }

    @Override
    public Mono<Void> releaseDispatchPermit(OutboxMessage message) {
        return tx(() -> dispatchLimits.release(message.messageId(), message.fencingToken())).then();
    }

    @Override
    public Mono<BudgetCommands.Account> account(ExecutionOwner owner, String budgetRef) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(budgetRef, "budgetRef");
        return tx(() -> {
            var account = workspaceSnapshot(budget.accountSnapshot(hash(budgetRef), false), BudgetCommands.Account.class);
            return account != null && account.owner().equals(owner) ? account : null;
        });
    }

    @Override
    public Mono<BudgetReservation> reservation(ExecutionOwner owner, String reservationId) {
        Objects.requireNonNull(owner, "owner");
        ContractChecks.id(reservationId, "reservationId");
        return tx(() -> {
            var reservation = workspaceSnapshot(budget.reservationSnapshot(hash(reservationId), false), BudgetReservation.class);
            if (reservation == null) {
                return null;
            }
            var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(reservation.invocationId()), false), Invocation.class);
            return invocation != null && ExecutionOwners.from(invocation.request().context()).equals(owner) ? reservation : null;
        });
    }

    @Override
    public Mono<BudgetSettlement> finalSettlement(ExecutionOwner owner, String reservationId) {
        return reservation(owner, reservationId).filter(value -> value.state() == BudgetReservation.State.SETTLED
                || value.state() == BudgetReservation.State.RELEASED).flatMap(value -> tx(() ->
                budget.settlementSnapshots(hash(value.reservationId())).stream().map(row -> codec.decode(row, BudgetSettlement.class))
                        .filter(settlement -> settlement.state() != BudgetSettlement.State.PENDING_RECONCILIATION)
                        .findFirst().orElseThrow()));
    }

    private void save(BudgetCommands.Account account) {
        budget.saveAccount(codec.encode(account), hash(account.budgetRef()));
    }

    private void save(BudgetReservation reservation) {
        budget.saveReservation(codec.encode(reservation), hash(reservation.reservationId()));
    }

    @Override
    public Mono<StoreOutcome<BudgetReservation>> reserve(BudgetCommands.Reserve command) {
        return outcome(() -> {
            var invocation = invocation(command.guard().invocation());
            require(invocation.request().context().parentExecutionId() == null, INVALID_STATE);
            var budgetRef = invocation.request().context().budgetRef();
            require(budgetRef != null, NOT_FOUND);
            var account = workspaceSnapshot(budget.accountSnapshot(hash(budgetRef), true), BudgetCommands.Account.class);
            require(account != null, NOT_FOUND);
            require(account.owner().equals(command.guard().invocation().owner()), OWNER_MISMATCH);
            var duplicates = budget.reservationForAttempt(hash(command.guard().attemptId()), hash(id(invocation))).stream().map(value -> codec.decode(value, BudgetReservation.class)).toList();
            if (!duplicates.isEmpty()) {
                var previous = duplicates.getFirst();
                require(previous.reservationId().equals(command.reservationId()) && previous.reserved().equals(command.amount())
                        && previous.rateVersion().equals(command.rateVersion())
                        && Duration.between(previous.reservedAt(), previous.expiresAt()).equals(command.retention()), IDEMPOTENCY_CONFLICT);
                return StoreOutcome.replayed(previous);
            }
            var attempt = guarded(invocation, command.guard());
            return StoreOutcome.applied(reserveLocked(command, invocation, attempt, account).reservation());
        });
    }

    private record ReservedAttempt(Attempt attempt, BudgetReservation reservation) {
    }

    private ReservedAttempt reserveLocked(BudgetCommands.Reserve command, Invocation invocation, Attempt attempt, BudgetCommands.Account account) {
        return reserveLocked(command, invocation, attempt, account, null, null);
    }

    private ReservedAttempt reserveLocked(BudgetCommands.Reserve command, Invocation invocation, Attempt attempt,
                                          BudgetCommands.Account account, LeasePurpose knownPurpose, ToolChatBudgetPersistence.Guard runGuard) {
        var budgetRef = invocation.request().context().budgetRef();
        require(!invocation.state().terminal() && (knownPurpose == null ? purpose(attempt) : knownPurpose) == LeasePurpose.EXECUTE
                && attempt.dispatch() == Attempt.Dispatch.NOT_STARTED
                && (attempt.state() == Attempt.State.CREATED || attempt.state() == Attempt.State.RUNNING)
                && invocation.request().options().deadline().isAfter(now()), INVALID_STATE);
        require(account.limit().currency().equals(command.amount().currency()), CURRENCY_MISMATCH);
        require(account.rateVersion().equals(command.rateVersion()), RATE_MISMATCH);
        runBudgets.capacity(runGuard, command.amount());
        require(account.available().compareTo(command.amount().amount()) >= 0, INSUFFICIENT_BUDGET);
        lock(hash("reservation-id", command.reservationId()));
        require(workspaceSnapshot(budget.reservationSnapshot(hash(command.reservationId()), false), BudgetReservation.class) == null,
                IDEMPOTENCY_CONFLICT);
        var reservedAt = now();
        var reservation = new BudgetReservation(command.reservationId(), budgetRef, id(invocation), attempt.attemptId(),
                command.amount(), command.rateVersion(), BudgetReservation.State.RESERVED, 0, reservedAt,
                reservedAt.plus(command.retention()));
        budget.insertReservation(hash(reservation.reservationId()), hash(budgetRef), hash(id(invocation)), hash(attempt.attemptId()), codec.encode(reservation));
        runBudgets.hold(runGuard, invocation, attempt, reservation);
        save(new BudgetCommands.Account(account.budgetRef(), account.owner(), account.limit(),
                new Money(account.held().amount().add(command.amount().amount()), account.held().currency()),
                account.charged(), account.rateVersion(), account.version() + 1));
        var updated = new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(),
                attempt.fencingToken(), attempt.leaseExpiresAt(), attempt.version() + 1, attempt.state(), attempt.dispatch(),
                attempt.remoteRequestId(), reservation.reservationId(), attempt.usage(), attempt.error(), attempt.createdAt(), reservedAt);
        save(updated);
        event(invocation, attempt.attemptId(), new ExecutionPayload.BudgetChanged(InvocationBudgetState.RESERVED,
                reservation.version(), account.version() + 1), reservedAt);
        return new ReservedAttempt(updated, reservation);
    }

    @Override
    public Mono<Boolean> toolPriceBlocked(com.arte.core.pojo.reference.DefinitionRef rate) {
        return tx(() -> Boolean.TRUE.equals(budget.toolPriceBlocked(hash(rate.toString()))));
    }

    @Override
    public Mono<Void> recordToolCharge(ExecutionOwner owner, String invocationId, String attemptId, com.arte.ainew.pojo.tool.ToolCharge charge) {
        return tx(() -> {
            var invocation = invocation(new Version(owner, invocationId, 0));
            require(invocation.request().kind() == CapabilityDescriptor.Kind.TOOL && invocation.request().context().budgetRef() != null, INVALID_STATE);
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(attemptId), true), Attempt.class);
            require(attempt != null && attempt.invocationId().equals(invocationId) && attempt.budgetReservationId() != null, INVALID_STATE);
            var reservation = workspaceSnapshot(budget.reservationSnapshot(hash(attempt.budgetReservationId()), false), BudgetReservation.class);
            require(reservation != null && charge.amount().currency().equals(reservation.reserved().currency()), CURRENCY_MISMATCH);
            var previous = budget.toolBill(hash(attemptId));
            String bytes = codec.encode(charge);
            if (previous != null) {
                require(previous.digest().equals(CanonicalJson.sha256(bytes)), IDEMPOTENCY_CONFLICT);
                return true;
            }
            budget.insertToolBill(new BudgetMapper.ToolBill(ownerKey(owner), hash(invocationId), hash(attemptId), CanonicalJson.sha256(bytes), bytes));
            return true;
        }).then();
    }

    @Override
    public Mono<com.arte.ainew.pojo.tool.ToolCharge> toolCharge(ExecutionOwner owner, String invocationId, String attemptId) {
        return tx(() -> {
            var row = budget.toolBill(hash(attemptId));
            if (row == null || !row.ownerKey().equals(ownerKey(owner)) || !row.invocationKey().equals(hash(invocationId)))
                return null;
            if (!row.digest().equals(CanonicalJson.sha256(row.snapshot())))
                throw new IllegalStateException("Tool bill checksum mismatch");
            return codec.decode(row.snapshot(), com.arte.ainew.pojo.tool.ToolCharge.class);
        });
    }

    @Override
    public Mono<StoreOutcome<BudgetReservation>> settle(BudgetCommands.Settle command) {
        return outcome(() -> settleLocked(command));
    }

    private StoreOutcome<BudgetReservation> settleLocked(BudgetCommands.Settle command) {
        var settlement = command.settlement();
        // 先只读定位，再按统一顺序锁 Invocation -> Run 按币种预算 -> Account -> Reservation。
        var pointer = workspaceSnapshot(budget.reservationSnapshot(hash(settlement.reservationId()), false), BudgetReservation.class);
        require(pointer != null, NOT_FOUND);
        var invocation = invocation(new Version(command.owner(), pointer.invocationId(), 0));
        var runSettlement = runBudgets.settlementLocks(invocation, pointer);
        boolean paidTool = invocation.request().kind() == CapabilityDescriptor.Kind.TOOL;
        if (paidTool) {
            budget.ensureToolPriceGuard(hash(pointer.rateVersion().toString()));
            budget.toolPriceBlocked(hash(pointer.rateVersion().toString()));
        }
        var account = workspaceSnapshot(budget.accountSnapshot(hash(pointer.budgetRef()), true), BudgetCommands.Account.class);
        require(account != null && account.owner().equals(command.owner()), OWNER_MISMATCH);
        var reservation = workspaceSnapshot(budget.reservationSnapshot(hash(pointer.reservationId()), true), BudgetReservation.class);
        var key = hash(settlement.settlementKey());
        var digest = hash(codec.encode(settlement), command.evidence().name(), Objects.toString(command.evidenceRef(), ""));
        var previous = budget.settlement(hash(reservation.reservationId()), key);
        if (!previous.isEmpty()) {
            require(digest.equals(previous.getFirst().digest()), IDEMPOTENCY_CONFLICT);
            return StoreOutcome.replayed(codec.decode(previous.getFirst().resultSnapshot(), BudgetReservation.class));
        }
        require(reservation.version() == command.expectedReservationVersion(), VERSION_CONFLICT);
        require(reservation.state() == BudgetReservation.State.RESERVED
                || reservation.state() == BudgetReservation.State.PENDING_RECONCILIATION, INVALID_STATE);
        require(settlement.charge() == null || settlement.charge().currency().equals(reservation.reserved().currency()), CURRENCY_MISMATCH);
        if (command.evidence() == BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED) {
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(reservation.attemptId()), true), Attempt.class);
            require(attempt != null && attempt.dispatch() == Attempt.Dispatch.NOT_STARTED, RECONCILIATION_REQUIRED);
        }
        if (command.evidence() == BudgetCommands.Evidence.PROVEN_NO_EXECUTION) {
            var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(reservation.attemptId()), true), Attempt.class);
            require(attempt != null && safelyRejected(attempt) && event.writtenBytes(hash(id(invocation))) == 0
                    && settlement.state() == BudgetSettlement.State.RELEASED
                    && settlement.charge().amount().signum() == 0, RECONCILIATION_REQUIRED);
        }
        runBudgets.settle(runSettlement, invocation, reservation, settlement);
        if (paidTool && settlement.charge() != null && settlement.charge().amount().compareTo(reservation.reserved().amount()) > 0)
            budget.blockToolPrice(hash(reservation.rateVersion().toString()), command.evidenceRef());
        boolean finalSettlement = settlement.state() != BudgetSettlement.State.PENDING_RECONCILIATION;
        if (finalSettlement) {
            require(account.held().amount().compareTo(reservation.reserved().amount()) >= 0, INVALID_STATE);
            save(new BudgetCommands.Account(account.budgetRef(), account.owner(), account.limit(),
                    new Money(account.held().amount().subtract(reservation.reserved().amount()), account.held().currency()),
                    new Money(account.charged().amount().add(settlement.charge().amount()), account.charged().currency()),
                    account.rateVersion(), account.version() + 1));
        }
        var updated = new BudgetReservation(reservation.reservationId(), reservation.budgetRef(), reservation.invocationId(),
                reservation.attemptId(), reservation.reserved(), reservation.rateVersion(),
                BudgetReservation.State.valueOf(settlement.state().name()), reservation.version() + 1,
                reservation.reservedAt(), reservation.expiresAt());
        save(updated);
        budget.insertSettlement(hash(reservation.reservationId()), key, digest, codec.encode(settlement), codec.encode(updated), command.evidence().name(), command.evidenceRef());
        // 只有首次应用结算才写事件；幂等重放在上面返回，不重复扣费、释放或发布。
        event(invocation, updated.attemptId(), new ExecutionPayload.BudgetChanged(InvocationBudgetState.valueOf(updated.state().name()),
                updated.version(), account.version() + (finalSettlement ? 1 : 0)));
        return StoreOutcome.applied(updated);
    }

    @Override
    public Mono<ConversationPage<Reconciliation.Pending>> pendingReconciliations(ExecutionOwner owner, String budgetRef, long current, long size) {
        pageOffset(current, size);
        return tx(() -> pendingReconciliationsLocked(owner, budgetRef, current, size));
    }

    private ConversationPage<Reconciliation.Pending> pendingReconciliationsLocked(ExecutionOwner owner, String budgetRef, long current, long size) {
        long offset = pageOffset(current, size);
            var account = workspaceSnapshot(budget.accountSnapshot(hash(budgetRef), false), BudgetCommands.Account.class);
            require(account != null && account.owner().equals(owner), OWNER_MISMATCH);
        var reservations = budget.pendingSnapshots(hash(budgetRef), ownerKey(owner), size, offset).stream()
                .map(encoded -> codec.decode(encoded, BudgetReservation.class)).toList();
        var pendingTimes = new HashMap<String, Instant>();
        if (!reservations.isEmpty())
            for (String encoded : budget.pendingSettlementSnapshots(reservations.stream().map(r -> hash(r.reservationId())).toList())) {
                var settlement = codec.decode(encoded, BudgetSettlement.class);
                if (settlement.state() == BudgetSettlement.State.PENDING_RECONCILIATION)
                    pendingTimes.merge(settlement.reservationId(), settlement.recordedAt(), (a, b) -> a.isBefore(b) ? a : b);
            }
        var records = reservations.stream().map(reservation -> {
                var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(reservation.invocationId()), false), Invocation.class);
                var attempt = workspaceSnapshot(execution.attemptSnapshot(hash(reservation.attemptId()), false), Attempt.class);
                return new Reconciliation.Pending(id(invocation), invocation.conversation() == null ? null : invocation.conversation().conversationId(),
                        invocation.state(), invocation.version(), reservation.reservationId(), reservation.version(), reservation.budgetRef(),
                        reservation.reserved(), attempt == null ? null : attempt.remoteRequestId(), invocation.acceptedAt(),
                        pendingTimes.getOrDefault(reservation.reservationId(), invocation.updatedAt()));
            }).toList();
            return new ConversationPage<>(current, size, budget.countPending(hash(budgetRef), ownerKey(owner)), records);
    }

    @Override
    public Mono<StoreOutcome<Reconciliation.Receipt>> confirmReconciliation(Reconciliation.Confirm command) {
        return confirmReconciliation(command, null);
    }

    @Override
    public Mono<StoreOutcome<Reconciliation.Receipt>> confirmReconciliation(Reconciliation.Confirm command,
                                                                            com.arte.ainew.spi.auth.BudgetReconciliationAccess.Permit permit) {
        return outcome(() -> {
            String authority = "self:ai:budget:admin";
            if (permit == null) {
                require(command.owner().subjectId().equals(command.reviewer().subjectId()), OWNER_MISMATCH);
            } else {
                require(permit.allowsConfirmation(), INVALID_STATE);
                require(permit.account().owner().equals(command.owner()) && permit.account().budgetRef().equals(command.budgetRef()), OWNER_MISMATCH);
                permit.lockScopeInCurrentTransaction();
            }
            var invocation = invocation(new Version(command.owner(), command.invocationId(), command.invocationVersion()));
            Attempt authorizedAttempt = null;
            if (permit != null) {
                // 公共门控已经取得；沿用调用→Attempt→账户的业务锁顺序，不能让账户授权倒置账本锁序。
                if (invocation.activeAttemptId() != null)
                    authorizedAttempt = workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class);
                authority = permit.requireInCurrentTransaction();
            }
            var key = operationKey("manual-bill", command.key());
            var digest = hash(command.budgetRef(), command.invocationId(), Long.toString(command.invocationVersion()), command.reservationId(),
                    Long.toString(command.reservationVersion()), command.charge().toString(), command.evidenceRef(), command.note(),
                    Boolean.toString(command.executionEnded()));
            var previous = operation(invocation, key);
            if (previous != null) {
                require(digest.equals(previous.digest()), IDEMPOTENCY_CONFLICT);
                return StoreOutcome.replayed(codec.decode(previous.resultSnapshot(), Reconciliation.Receipt.class));
            }
            version(invocation, new Version(command.owner(), command.invocationId(), command.invocationVersion()));
            require((invocation.request().kind() == CapabilityDescriptor.Kind.GENERATION || invocation.request().kind() == CapabilityDescriptor.Kind.TOOL)
                    && invocation.state().terminal() && invocation.activeAttemptId() != null, INVALID_STATE);
            var reservation = workspaceSnapshot(budget.reservationSnapshot(hash(command.reservationId()), false), BudgetReservation.class);
            require(reservation != null && reservation.invocationId().equals(id(invocation))
                    && reservation.attemptId().equals(invocation.activeAttemptId())
                    && reservation.budgetRef().equals(command.budgetRef())
                    && reservation.budgetRef().equals(invocation.request().context().budgetRef()), OWNER_MISMATCH);
            var recordedAttempt = permit == null ? workspaceSnapshot(execution.attemptSnapshot(hash(invocation.activeAttemptId()), true), Attempt.class) : authorizedAttempt;
            require(recordedAttempt != null && command.reservationId().equals(recordedAttempt.budgetReservationId()), INVALID_STATE);
            long firstSequence = event.nextSequence(hash(id(invocation))) + 1;
            // 实际账单可以高于预留：保留真实费用，余额不足时后续请求由预留入口拒绝。
            var settled = settleLocked(new BudgetCommands.Settle(command.owner(), command.reservationVersion(),
                    new BudgetSettlement("manual-" + hash(command.key()), reservation.reservationId(), BudgetSettlement.State.SETTLED,
                            recordedAttempt.usage(), command.charge(), now()), BudgetCommands.Evidence.MANUAL_PROVIDER_BILL, command.evidenceRef()));
            if (invocation.state() == Invocation.State.UNKNOWN && invocation.request().kind() == CapabilityDescriptor.Kind.GENERATION) {
                var oldError = invocation.error();
                var stopped = userStoppedGeneration(invocation);
                var knownError = new ExecutionError(stopped ? "INVOCATION_CANCELLED" : "GENERATION_RECONCILED",
                        oldError.phase(), false, command.charge().amount().signum() > 0
                        ? ExecutionError.SideEffect.CONFIRMED : oldError.sideEffect(), ExecutionError.Certainty.KNOWN, command.traceId());
                var completed = state(invocation, stopped ? Invocation.State.CANCELLED : Invocation.State.FAILED,
                        invocation.activeAttemptId(), invocation.result(), knownError);
                var attempt = recordedAttempt;
                long fence = Math.addExact(execution.nextFence(hash(id(invocation))), 1);
                save(new Attempt(attempt.attemptId(), attempt.invocationId(), attempt.attemptNumber(), attempt.workerId(), fence,
                        attempt.leaseExpiresAt(), attempt.version() + 1, Attempt.State.valueOf(completed.state().name()), attempt.dispatch(),
                        attempt.remoteRequestId(), attempt.budgetReservationId(), attempt.usage(), knownError, attempt.createdAt(), now()));
                execution.saveNextFence(fence, hash(id(invocation)));
                save(completed);
                event(completed, completed.activeAttemptId(), new ExecutionPayload.Terminal(completed.state(), completed.result(), completed.error()));
                releaseConversationIfUnblocked(completed);
                invocation = completed;
            }
            var receipt = new Reconciliation.Receipt(command.key(), id(invocation), reservation.reservationId(), reservation.budgetRef(), command.charge(),
                    command.evidenceRef(), command.note(), command.reviewer(), command.traceId(), invocation.state(), invocation.version(),
                    settled.value().version(), now(), command.owner(), authority);
            execution.insertVerifiedCompletion(hash(id(invocation)), key, digest, firstSequence,
                    Math.toIntExact(event.nextSequence(hash(id(invocation))) - firstSequence + 1), codec.encode(receipt), command.evidenceRef());
            if (permit != null) permit.auditInCurrentTransaction(receipt);
            return StoreOutcome.applied(receipt);
        });
    }

    @Override
    public Mono<ConversationPage<Reconciliation.Pending>> pendingReconciliations(
            com.arte.ainew.spi.auth.BudgetReconciliationAccess.Permit permit, long current, long size) {
        return tx(() -> {
            permit.requireInCurrentTransaction();
            return pendingReconciliationsLocked(permit.account().owner(), permit.account().budgetRef(), current, size);
        });
    }

    @Override
    public Mono<Reconciliation.Receipt> reconciliationReceipt(
            com.arte.ainew.spi.auth.BudgetReconciliationAccess.Permit permit, String invocationId, String key) {
        return tx(() -> {
            permit.requireInCurrentTransaction();
            var account = permit.account();
            var value = reconciliationReceiptLocked(account.owner(), invocationId, key);
            return value != null && value.budgetRef().equals(account.budgetRef()) ? value : null;
        });
    }

    @Override
    public Mono<Reconciliation.Receipt> reconciliationReceipt(ExecutionOwner owner, String invocationId, String key) {
        return tx(() -> reconciliationReceiptLocked(owner, invocationId, key));
    }

    private Reconciliation.Receipt reconciliationReceiptLocked(ExecutionOwner owner, String invocationId, String key) {
        var invocation = workspaceSnapshot(execution.invocationSnapshot(hash(invocationId), false), Invocation.class);
        if (invocation == null || !ExecutionOwners.from(invocation.request().context()).equals(owner)) return null;
        var saved = operation(invocation, operationKey("manual-bill", key));
        return saved == null ? null : codec.decode(saved.resultSnapshot(), Reconciliation.Receipt.class);
    }

    /**
     * 仅裁剪已确认发布的、已知终态历史；调用者根据保留策略选边界，所有裁剪与游标检查同一行锁。
     */
    @Override
    public Mono<StoreOutcome<ExecutionEvent.Cursor>> discardThrough(ExecutionOwner owner, String invocationId, long throughSequence) {
        ContractChecks.range(throughSequence, "throughSequence", 0, Long.MAX_VALUE);
        return outcome(() -> {
            var invocation = invocation(new Version(owner, invocationId, 0));
            require(invocation.state().terminal() && invocation.state() != Invocation.State.UNKNOWN, INVALID_STATE);
            long next = event.nextSequence(hash(invocationId));
            long retained = event.retainedAfter(hash(invocationId));
            require(throughSequence >= retained && throughSequence <= next, VERSION_CONFLICT);
            require(outbox.countUndelivered(hash(invocationId), OutboxMessage.Kind.EVENT.name(), throughSequence) == 0,
                    INVALID_STATE);
            event.discardEvents(hash(invocationId), throughSequence);
            event.saveRetainedAfter(throughSequence, hash(invocationId));
            return StoreOutcome.applied(new ExecutionEvent.Cursor(invocationId, throughSequence));
        });
    }
}
