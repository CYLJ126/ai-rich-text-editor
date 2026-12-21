package com.arte.app.platform.ai;

import com.arte.ai.application.auth.AdmissionAuthorization;
import com.arte.ai.application.execution.DispatchDeferredException;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.AcceptedExecution;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.execution.ExecutionError;
import com.arte.ai.common.execution.ExecutionOwners;
import com.arte.ai.context.ExecutionRuntimeContext;
import com.arte.ai.pojo.budget.BudgetCommands;
import com.arte.ai.pojo.budget.BudgetSettlement;
import com.arte.ai.pojo.budget.Money;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.conversation.AnswerCandidate;
import com.arte.ai.pojo.conversation.Turn;
import com.arte.ai.pojo.entry.ChatCommands.Intent;
import com.arte.ai.pojo.execution.*;
import com.arte.ai.pojo.generation.ChatMessage;
import com.arte.ai.pojo.media.ImageRate;
import com.arte.ai.pojo.media.MediaRequest;
import com.arte.ai.pojo.media.MediaResult;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.control.AiResourceEntitlementService;
import com.arte.ai.spi.control.PublishedAiCatalog;
import com.arte.ai.spi.gateway.ChatMedia;
import com.arte.ai.spi.persistence.ExecutionLookupStore;
import com.arte.app.platform.ai.image.AiGeneratedImages;
import com.arte.app.platform.article.R2dbcArticleAiOperations;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.reference.ArtifactRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.arte.ai.serialization.CanonicalJson.key;

/**
 * 媒体命令共享受理和账本。每次 Qwen 查询用完即释放 Outbox 领取，恢复只查询原任务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 13:25 ✾
 */
@Service
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
final class R2dbcChatImageGeneration implements ChatMedia {
    private static final Duration ATTEMPT_LEASE = Duration.ofMinutes(5);
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(5);
    private static final Duration RECONCILE_INTERVAL = Duration.ofSeconds(30);
    private static final Duration TASK_WINDOW = Duration.ofHours(24);
    private static final long RESULT_METADATA_LIMIT = 16 * 1024;
    private final R2dbcGenerationAdmissionStore admissions;
    private final R2dbcConversationStateStore conversations;
    private final R2dbcExecutionAttemptStore attempts;
    private final R2dbcExecutionOutboxStore outbox;
    private final ExecutionLookupStore lookups;
    private final R2dbcExecutionCompletionStore completions;
    private final R2dbcBudgetSettlementService budgets;
    private final R2dbcExecutionResultStore results;
    private final AiGeneratedImages images;
    private final ImageGenerationHttp remote;
    private final AdmissionAuthorization authorization;
    private final AiResourceEntitlementService entitlements;
    private final PublishedAiCatalog catalog;
    private final ObjectProvider<R2dbcArticleAiOperations> articles;
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final Clock clock;
    private final boolean enabled;

    R2dbcChatImageGeneration(R2dbcGenerationAdmissionStore admissions, R2dbcConversationStateStore conversations,
                             R2dbcExecutionAttemptStore attempts, R2dbcExecutionOutboxStore outbox, ExecutionLookupStore lookups,
                             R2dbcExecutionCompletionStore completions, R2dbcBudgetSettlementService budgets,
                             R2dbcExecutionResultStore results, AiGeneratedImages images, ImageGenerationHttp remote,
                             AdmissionAuthorization authorization, AiResourceEntitlementService entitlements, PublishedAiCatalog catalog,
                             ObjectProvider<R2dbcArticleAiOperations> articles, DatabaseClient database, PublicTransactionRunner transactions,
                             @Qualifier("aiClock") Clock clock, @Value("${arte.ai.image-generation.enabled:false}") boolean enabled) {
        this.admissions = admissions;
        this.conversations = conversations;
        this.attempts = attempts;
        this.outbox = outbox;
        this.lookups = lookups;
        this.completions = completions;
        this.budgets = budgets;
        this.results = results;
        this.images = images;
        this.remote = remote;
        this.authorization = authorization;
        this.entitlements = entitlements;
        this.catalog = catalog;
        this.articles = articles;
        this.database = database;
        this.transactions = transactions;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Override
    public boolean supports(ResolvedBinding binding, ConnectionDefinition connection) {
        return enabled && ImageGenerationHttp.supports(binding, connection);
    }

    @Override
    public Mono<AcceptedExecution> accept(Intent intent, String turnId, ExecutionContext actor, String provider,
                                          ExecutionOptions.SpendLimit spend, Invocation original) {
        ExecutionOwner owner = ExecutionOwners.from(actor);
        String budgetRef = original == null ? intent.modelBudgetRef() : original.request().context().budgetRef();
        ExecutionContext context = new ExecutionContext(actor.executionId(), actor.traceId(), actor.authorization(), actor.deadline(),
                null, budgetRef, actor.releaseRef(), actor.idempotencyKey());
        MediaRequest input = original == null ? intent.mediaRequest() : (MediaRequest) original.request().input();
        ExecutionOptions options = new ExecutionOptions(actor.deadline(), 1, RESULT_METADATA_LIMIT, 0, 0,
                Duration.ofHours(1), spend);
        InvocationRequest<MediaRequest> request = new InvocationRequest<>(original == null ? intent.capability() : original.request().capability(),
                original == null ? intent.binding() : original.request().binding(), input.kind(), input, options, context);
        String digest = CanonicalJson.digest(CanonicalJson.fields("intent", intent, "spend", spend, "turn", turnId));
        Instant now = clock.instant();
        Invocation candidate = new Invocation(request, digest, new Invocation.ConversationLink(intent.conversationId(),
                intent.conversationVersion(), turnId), null, intent.originalInvocationId(), Invocation.State.ACCEPTED, 0, null, null, null, now, now);
        Mono<Turn> turn = original == null ? conversations.nextTurnSequence(owner, intent.conversationId())
                .map(sequence -> {
                    ChatMessage user = new ChatMessage(turnId, ChatMessage.Role.USER, List.of(new ChatMessage.Text(input.prompt())), List.of(), null);
                    return new Turn(turnId, intent.conversationId(), sequence, null, null, user,
                            List.of(actor.executionId()), null, 0, now, now);
                }) : conversations.findTurn(owner, intent.conversationId(), turnId).map(previous -> {
            List<AnswerCandidate> candidates = new java.util.ArrayList<>(previous.candidates());
            candidates.add(AnswerCandidate.invocation(actor.executionId()));
            return Turn.typed(turnId, previous.conversationId(), previous.sequence(), previous.parentTurnId(), previous.supersedesTurnId(),
                    previous.userMessage(), candidates, previous.effectiveCandidate(), Math.incrementExact(previous.version()),
                    previous.createdAt(), now.isBefore(previous.updatedAt()) ? previous.updatedAt() : now);
        });
        return turn.switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_CONVERSATION_NOT_FOUND)))
                .flatMap(confirmed -> admissions.acceptMedia(new ExecutionCommands.Accept(candidate, confirmed, new DispatchPlan(OutboxMessage.WorkClass.MEDIA, provider)),
                        () -> authorization.requireInReactiveTransaction(context, AdmissionAuthorization.CONVERSATION)
                                .then(article(owner, intent.conversationId())))).flatMap(R2dbcChatImageGeneration::applied)
                .map(value -> new AcceptedExecution(value.request().context().executionId(), AcceptedExecution.Kind.INVOCATION, value.acceptedAt()));
    }

    @Override
    public Mono<Invocation> original(Intent intent, ExecutionContext context) {
        ExecutionOwner owner = ExecutionOwners.from(context);
        return article(owner, intent.conversationId()).then(lookups.find(owner, intent.originalInvocationId()))
                .filter(original -> original.request().input() instanceof MediaRequest media && media.image() != null
                        && original.state().terminal() && original.conversation() != null
                        && intent.conversationId().equals(original.conversation().conversationId()) && original.request().context().parentExecutionId() == null)
                .flatMap(original -> conversations.findTurn(owner, intent.conversationId(), original.conversation().turnId())
                        .filter(turn -> turn.invocationIds().contains(intent.originalInvocationId()))
                        .flatMap(turn -> conversations.nextTurnSequence(owner, intent.conversationId())
                                .filter(next -> next == Math.incrementExact(turn.sequence())).map(next -> original)));
    }

    @Override
    public Mono<Void> dispatch(OutboxMessage work, ExecutionRuntimeContext runtime) {
        return load(work).flatMap(invocation -> {
            if (invocation.state().terminal()) {
                return Mono.empty();
            }
            if (invocation.activeAttemptId() != null) {
                return attempts.resumeMedia(work, ATTEMPT_LEASE)
                        .flatMap(attempt -> run(work, invocation, attempt, runtime));
            }
            return queued(work, invocation).flatMap(open -> {
                if (!open) {
                    return beforeAttempt(work, invocation, Invocation.State.TIMED_OUT, "MEDIA_QUEUE_TIMED_OUT");
                }
                return verify(invocation, runtime.execution()).singleOptional().flatMap(target -> {
                    if (target.isEmpty()) {
                        return beforeAttempt(work, invocation, Invocation.State.FAILED, "MEDIA_AUTHORIZATION_CHANGED");
                    }
                    return attempts.createAttempt(new ExecutionCommands.CreateAttempt(version(work, invocation),
                                    key(work.invocationId(), "image-attempt"), work.workerId(), ATTEMPT_LEASE))
                            .flatMap(R2dbcChatImageGeneration::applied).flatMap(attempt ->
                                    load(work).flatMap(running -> send(work, running, attempt, target.get())));
                });
            });
        });
    }

    private Mono<Void> run(OutboxMessage work, Invocation invocation, Attempt attempt, ExecutionRuntimeContext runtime) {
        if (attempt.dispatch() == Attempt.Dispatch.NOT_STARTED) {
            return queued(work, invocation).flatMap(open -> {
                if (!open) {
                    return complete(work, invocation, attempt, Invocation.State.TIMED_OUT, "MEDIA_QUEUE_TIMED_OUT", Usage.unknown(), null, null);
                }
                return verify(invocation, runtime.execution()).singleOptional().flatMap(target -> target.isPresent()
                        ? send(work, invocation, attempt, target.get())
                        : complete(work, invocation, attempt, Invocation.State.FAILED, "MEDIA_AUTHORIZATION_CHANGED", Usage.unknown(), null, null));
            });
        }
        return results.staged(work.owner(), work.invocationId(), attempt.attemptId(), "image-output").singleOptional()
                .flatMap(staged -> {
                    if (staged.isPresent() && staged.get().result() instanceof InvocationResult.Media result) {
                        return historicalPrice(work, invocation)
                                .flatMap(rate -> finish(work, invocation, attempt, result.value(), staged.get().reference(), rate.orElse(null)));
                    }
                    return findTask(work, attempt).singleOptional().flatMap(task -> task.isPresent()
                            ? poll(work, invocation, attempt, task.get(), runtime.execution())
                            : complete(work, invocation, attempt, Invocation.State.UNKNOWN, "MEDIA_RESULT_UNKNOWN", Usage.unknown(), null, null));
                });
    }

    private Mono<Void> send(OutboxMessage work, Invocation invocation, Attempt attempt, Target target) {
        ExecutionOptions.SpendLimit spend = invocation.request().options().spendLimit();
        Mono<Attempt> reserved = attempt.budgetReservationId() != null ? Mono.just(attempt)
                : budgets.reserve(new BudgetCommands.Reserve(ExecutionCommands.Guard.from(work.owner(), invocation, attempt),
                        key(attempt.attemptId(), "image-reservation"), spend.maximum(), spend.rate(), Duration.ofDays(2)))
                .flatMap(outcome -> outcome.successful() ? lookups.findAttempt(work.owner(), work.invocationId(), attempt.attemptId())
                        : Mono.empty());
        return reserved.singleOptional().flatMap(held -> {
            if (held.isEmpty()) {
                return complete(work, invocation, attempt, Invocation.State.FAILED, "MEDIA_BUDGET_UNAVAILABLE", Usage.unknown(), null, null);
            }
            Attempt current = held.get();
            return attempts.markGenerationDispatch(new ExecutionCommands.Dispatch(
                                    ExecutionCommands.Guard.from(work.owner(), invocation, current), key(current.attemptId(), "image-send")),
                            () -> outbox.requireClaim(work).then(authorization.requireInReactiveTransaction(target.context(), AdmissionAuthorization.INVOKE)))
                    .flatMap(mark -> {
                        if (!mark.successful()) {
                            return complete(work, invocation, current, Invocation.State.FAILED, "MEDIA_DISPATCH_REJECTED", Usage.unknown(), null, null);
                        }
                        Attempt started = mark.value();
                        return remote.start(target.connection(), target.binding().remoteOperation(), (MediaRequest) invocation.request().input(), target.context())
                                .materialize().flatMap(signal -> {
                                    if (!signal.isOnNext()) {
                                        Throwable error = signal.getThrowable();
                                        if (error instanceof ImageGenerationHttp.Rejected rejected
                                                && ("MEDIA_RESULT_LIMIT_EXCEEDED".equals(rejected.getMessage())
                                                || "MEDIA_EMPTY_RESPONSE".equals(rejected.getMessage()))
                                                && "openai".equals(target.connection().providerId())) {
                                            return complete(work, invocation, started, Invocation.State.FAILED,
                                                    "MEDIA_RESULT_UNAVAILABLE", Usage.unknown(), null, null);
                                        }
                                        boolean unknown = !(error instanceof ImageGenerationHttp.Rejected rejected) || rejected.uncertain;
                                        return complete(work, invocation, started, unknown ? Invocation.State.UNKNOWN : Invocation.State.FAILED,
                                                unknown ? "MEDIA_RESULT_UNKNOWN" : "MEDIA_PROVIDER_REJECTED", Usage.unknown(), null, null);
                                    }
                                    ImageGenerationHttp.Reply reply = signal.get();
                                    if (reply.taskId() == null) {
                                        return output(work, invocation, started, target.rate(), reply, null);
                                    }
                                    return recordTask(work, invocation, started, reply).then(delay(POLL_INTERVAL));
                                });
                    });
        });
    }

    private Mono<java.util.Optional<ImageRate>> historicalPrice(OutboxMessage work, Invocation invocation) {
        var spend = invocation.request().options().spendLimit();
        return catalog.historicalRate(work.owner().tenantId(), spend.rate())
                .filter(rate -> rate.image() != null && rate.image().maximum().equals(spend.maximum()))
                .map(rate -> rate.image())
                .onErrorResume(AdmissionException.class, error -> error.getResultCode() == ResultCodeEnum.AI_RATE_MISMATCH
                        ? Mono.empty() : Mono.error(error))
                .singleOptional();
    }

    private Mono<Void> poll(OutboxMessage work, Invocation invocation, Attempt attempt, Task task, ExecutionContext actor) {
        Instant now = clock.instant();
        if (task.saveUntil() != null && !now.isBefore(task.saveUntil())) {
            return historicalPrice(work, invocation)
                    .flatMap(rate -> complete(work, invocation, attempt, Invocation.State.FAILED, "MEDIA_RESULT_UNAVAILABLE",
                            Usage.unknown(), charge(rate.orElse(null), Usage.unknown(), task.images()), null));
        }
        if (!now.isBefore(task.reconcileUntil())) {
            return complete(work, invocation, attempt, Invocation.State.UNKNOWN, "MEDIA_REMOTE_RECONCILIATION_EXPIRED", Usage.unknown(), null, null);
        }
        Instant deadline = now.isBefore(task.observeUntil()) ? task.observeUntil() : task.reconcileUntil();
        ExecutionContext read = new ExecutionContext(actor.executionId(), actor.traceId(), actor.authorization(), deadline,
                null, actor.budgetRef(), actor.releaseRef(), actor.idempotencyKey());
        Duration interval = now.isBefore(task.observeUntil()) ? POLL_INTERVAL : RECONCILE_INTERVAL;
        return verify(invocation, read, task).singleOptional().flatMap(target -> {
            if (target.isEmpty()) {
                return deferQuery(work, task, ResultEgress.QUERY_AUTHORIZATION, RECONCILE_INTERVAL);
            }
            return remote.poll(target.get().connection(), task.id(), target.get().context()).materialize().flatMap(signal -> {
                if (!signal.isOnNext()) {
                    String code = signal.getThrowable() instanceof ImageGenerationHttp.Rejected rejected ? rejected.getMessage() : "";
                    if (task.saveUntil() == null && "MEDIA_PROVIDER_HTTP_404".equals(code)) {
                        return complete(work, invocation, attempt, Invocation.State.UNKNOWN, "MEDIA_RESULT_UNKNOWN", Usage.unknown(), null, null);
                    }
                    return switch (code) {
                        case "MEDIA_CREDENTIAL_UNAVAILABLE", "MEDIA_PROVIDER_HTTP_401", "MEDIA_PROVIDER_HTTP_403" ->
                                deferQuery(work, task, ResultEgress.QUERY_CREDENTIAL, RECONCILE_INTERVAL);
                        default -> deferQuery(work, task, ResultEgress.QUERY_RETRY, interval);
                    };
                }
                ImageGenerationHttp.Reply reply = signal.get();
                return observe(work, task, reply).flatMap(observed -> {
                    if (observed.saveUntil() != null && !"SUCCEEDED".equals(reply.phase())) {
                        return deferQuery(work, observed, ResultEgress.QUERY_RETRY, interval);
                    }
                    return switch (reply.phase()) {
                        case "FAILED", "CANCELED" -> complete(work, invocation, attempt,
                                "CANCELED".equals(reply.phase()) ? Invocation.State.CANCELLED : Invocation.State.FAILED,
                                "MEDIA_PROVIDER_" + reply.phase(), Usage.unknown(), null, null);
                        case "SUCCEEDED" -> output(work, invocation, attempt, target.get().rate(), reply, observed);
                        default -> delay(interval);
                    };
                });
            });
        });
    }

    private Mono<Void> output(OutboxMessage work, Invocation invocation, Attempt attempt, ImageRate rate, ImageGenerationHttp.Reply reply, Task task) {
        Integer reported = task == null ? reply.images() : task.images();
        Mono<byte[]> bytes = reply.bytes() != null ? Mono.just(reply.bytes())
                : reply.url() != null ? remote.download(reply.url())
                : Mono.error(new ImageGenerationHttp.Rejected("MEDIA_DOWNLOAD_TARGET_REJECTED", true));
        Mono<ArtifactRef> stage = bytes.flatMap(content -> images.stage(work.owner(), invocation, content));
        if (task != null && task.saveUntil() != null) {
            Duration remaining = Duration.between(clock.instant(), task.saveUntil());
            stage = remaining.isNegative() || remaining.isZero()
                    ? Mono.error(new IllegalArgumentException("Image save deadline reached")) : stage.timeout(remaining);
        }
        return stage.materialize().flatMap(signal -> {
            if (!signal.isOnNext()) {
                if (signal.getThrowable() instanceof ImageGenerationHttp.Rejected rejected
                        && ("MEDIA_DOWNLOAD_TARGET_REJECTED".equals(rejected.getMessage())
                        || "MEDIA_RESULT_LIMIT_EXCEEDED".equals(rejected.getMessage())
                        || rejected.getMessage().startsWith("MEDIA_PROVIDER_HTTP_3"))) {
                    return complete(work, invocation, attempt, Invocation.State.FAILED, "MEDIA_DOWNLOAD_TARGET_REJECTED",
                            reply.usage(), charge(rate, reply.usage(), reported), null);
                }
                if (task != null && task.saveUntil() != null && clock.instant().isBefore(task.saveUntil())) {
                    return park(work, task.saveUntil(), "RETRYING", RECONCILE_INTERVAL,
                            signal.getThrowable() instanceof ResultEgress.Blocked blocked ? blocked : null);
                }
                return complete(work, invocation, attempt, Invocation.State.FAILED, "MEDIA_RESULT_UNAVAILABLE", reply.usage(),
                        charge(rate, reply.usage(), reported), null);
            }
            MediaResult.Completed image = new MediaResult.Completed(List.of(signal.get()), reply.usage(), reported);
            return transactions.required(() -> outbox.requireClaim(work)
                            .then(results.put(work.owner(), work.invocationId(), attempt.attemptId(), "image-output", new InvocationResult.Media(image)))
                            .flatMap(R2dbcChatImageGeneration::applied))
                    .flatMap(ref -> finish(work, invocation, attempt, image, ref, rate));
        });
    }

    private Mono<Void> deferQuery(OutboxMessage work, Task task, String state, Duration interval) {
        Instant until = task.saveUntil() == null ? task.reconcileUntil() : task.saveUntil();
        return park(work, until, state, interval, null);
    }

    /** 保存等待原因和归还执行槽必须一起提交，放行只提前下一次原任务领取。 */
    private Mono<Void> park(OutboxMessage work, Instant until, String retryState, Duration interval, ResultEgress.Blocked blocked) {
        Mono<Long> policy = blocked == null ? Mono.just(-1L) : ResultEgress.lockVersion(database);
        return transactions.required(() -> policy.flatMap(version -> outbox.requireClaim(work).then(Mono.defer(() -> {
            boolean wait = blocked != null && blocked.version == version;
            Instant due = wait ? until : sooner(until, clock.instant().plus(blocked == null ? interval : Duration.ZERO));
            var update = database.sql("""
                    INSERT INTO arte_ai_media_delivery (invocation_key, provider_id, delivery_state, origin, policy_version)
                    VALUES (:call, 'qwen', :state, :origin, :version) AS incoming
                    ON DUPLICATE KEY UPDATE delivery_state = incoming.delivery_state, origin = incoming.origin,
                                            policy_version = incoming.policy_version
                    """).bind("call", key(work.invocationId())).bind("state", wait ? "WAITING_POLICY" : retryState);
            update = wait ? update.bind("origin", blocked.origin).bind("version", version)
                    : update.bindNull("origin", String.class).bindNull("version", Long.class);
            return update.then().then(outbox.deferUntil(work, due)).flatMap(R2dbcChatImageGeneration::applied);
        })))).then(Mono.error(new DispatchDeferredException.Persisted()));
    }

    private Mono<Void> finish(OutboxMessage work, Invocation invocation, Attempt attempt, MediaResult.Completed result,
                              ResultRef reference, ImageRate rate) {
        return transactions.required(() -> outbox.requireClaim(work)
                .then(images.publish(work.owner(), invocation, result.artifacts().getFirst()))
                .then(complete(work, invocation, attempt, Invocation.State.SUCCEEDED, null, result.usage(),
                        charge(rate, result.usage(), result.reportedImages()), reference)));
    }

    private Mono<Void> beforeAttempt(OutboxMessage work, Invocation invocation, Invocation.State state, String code) {
        ExecutionPayload.Terminal terminal = new ExecutionPayload.Terminal(state, null,
                error(invocation, code, false, false));
        return completions.commitCompletion(new ExecutionCommands.CompleteBeforeAttempt(version(work, invocation),
                key(work.invocationId(), "image-terminal"), terminal)).flatMap(R2dbcChatImageGeneration::applied).then();
    }

    private Mono<Void> complete(OutboxMessage work, Invocation invocation, Attempt attempt, Invocation.State state, String code,
                                Usage usage, Money reported, ResultRef result) {
        boolean unknown = state == Invocation.State.UNKNOWN;
        boolean effect = "MEDIA_RESULT_UNAVAILABLE".equals(code) || "MEDIA_DOWNLOAD_TARGET_REJECTED".equals(code)
                || "MEDIA_PROVIDER_FAILED".equals(code) || "MEDIA_PROVIDER_CANCELED".equals(code);
        ExecutionError failure = code == null ? null : error(invocation, code, unknown, effect);
        ExecutionPayload.Terminal event = new ExecutionPayload.Terminal(state, result, failure);
        String evidence = effect ? "media-outcome:" + attempt.attemptId() : null;
        return transactions.required(() -> outbox.requireClaim(work)
                .then(completions.commitCompletion(new ExecutionCommands.Complete(ExecutionCommands.Guard.from(work.owner(), invocation, attempt),
                        key(attempt.attemptId(), "image-terminal"), event, usage, evidence))).flatMap(R2dbcChatImageGeneration::applied)
                .then(settle(work, invocation, attempt, usage, reported, failure))
                .then(database.sql("DELETE FROM arte_ai_media_delivery WHERE invocation_key = :id")
                        .bind("id", key(work.invocationId())).then()));
    }

    private Mono<Void> settle(OutboxMessage work, Invocation invocation, Attempt attempt, Usage usage,
                              Money reported, ExecutionError failure) {
        if (attempt.budgetReservationId() == null) {
            return Mono.empty();
        }
        return budgets.reservation(work.owner(), attempt.budgetReservationId()).flatMap(reserved -> {
            boolean noExecution = attempt.dispatch() == Attempt.Dispatch.NOT_STARTED || failure != null
                    && failure.certainty() == ExecutionError.Certainty.KNOWN && failure.sideEffect() == ExecutionError.SideEffect.NONE;
            BudgetSettlement.State settlementState = noExecution ? BudgetSettlement.State.RELEASED
                    : reported == null ? BudgetSettlement.State.PENDING_RECONCILIATION : BudgetSettlement.State.SETTLED;
            Money amount = noExecution ? new Money(BigDecimal.ZERO, reserved.reserved().currency()) : reported == null ? null
                    : new Money(reported.amount().min(invocation.request().options().spendLimit().maximum().amount())
                    .min(reserved.reserved().amount()), reported.currency());
            BudgetCommands.Evidence evidence = noExecution
                    ? attempt.dispatch() == Attempt.Dispatch.NOT_STARTED ? BudgetCommands.Evidence.PROVEN_NOT_DISPATCHED : BudgetCommands.Evidence.PROVEN_NO_EXECUTION
                    : reported == null ? BudgetCommands.Evidence.UNKNOWN_COST : BudgetCommands.Evidence.PROVIDER_BILL;
            BudgetSettlement receipt = new BudgetSettlement(key(attempt.attemptId(), "image-settlement"),
                    reserved.reservationId(), settlementState, usage, amount, clock.instant(), reported);
            return budgets.settle(new BudgetCommands.Settle(work.owner(), reserved.version(), receipt, evidence,
                            evidence == BudgetCommands.Evidence.UNKNOWN_COST ? null : "image-attempt:" + attempt.attemptId()))
                    .flatMap(R2dbcChatImageGeneration::applied).then();
        });
    }

    private Mono<Target> verify(Invocation invocation, ExecutionContext actor) {
        return verify(invocation, actor, null);
    }

    private Mono<Target> verify(Invocation invocation, ExecutionContext actor, Task original) {
        if (!enabled || !clock.instant().isBefore(actor.deadline())) {
            return Mono.empty();
        }
        ExecutionOptions.SpendLimit spend = invocation.request().options().spendLimit();
        return authorization.requireWrite(actor, AdmissionAuthorization.INVOKE)
                .flatMap(current -> article(ExecutionOwners.from(current), invocation.conversation().conversationId())
                        .then(entitlements.resolve(invocation.request().binding(), invocation.request().capability(), current))
                        .filter(entitlement -> ImageGenerationHttp.supports(entitlement.binding(), entitlement.connection())
                                && spend.rate().equals(entitlement.binding().rate())
                                && spend.destinationDigest().equals(ExecutionOptions.SpendLimit.destination(entitlement.binding(), entitlement.connection())))
                        .flatMap(entitlement -> catalog.rate(spend.rate(), current)
                                .filter(rate -> rate.image() != null && spend.maximum().equals(rate.image().maximum()))
                                .flatMap(rate -> (original == null ? remote.authorized(entitlement.connection(), spend.egressRevision())
                                        : remote.authorizedForPoll(entitlement.connection())).filter(Boolean::booleanValue)
                                        .map(allowed -> new Target(current, entitlement.binding(), entitlement.connection(), rate.image())))))
                .onErrorResume(AdmissionException.class, rejected -> Mono.empty())
                .onErrorResume(org.springframework.security.access.AccessDeniedException.class, rejected -> Mono.empty())
                .onErrorResume(com.arte.article.contract.ArticleFailure.class, rejected -> Mono.empty())
                .onErrorResume(ImageGenerationHttp.Rejected.class, rejected -> Mono.empty());
    }

    private Mono<Void> article(ExecutionOwner owner, String chat) {
        R2dbcArticleAiOperations current = articles.getIfAvailable();
        if (current != null) {
            return current.requireChatImageExecution(owner, chat);
        }
        return database.sql("""
                        SELECT 1 FROM arte_article_ai_conversation WHERE tenant_id = :tenant AND workspace_id = :space
                            AND subject_id = :owner AND conversation_id = :chat LIMIT 1
                        """).bind("tenant", owner.tenantId()).bind("space", owner.workspaceId()).bind("owner", owner.subjectId())
                .bind("chat", chat).mapValue(Integer.class).one()
                .flatMap(ignored -> Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    private Mono<Void> recordTask(OutboxMessage work, Invocation invocation, Attempt attempt, ImageGenerationHttp.Reply reply) {
        return transactions.required(() -> outbox.requireClaim(work).then(budgets.databaseTime()).flatMap(now ->
                database.sql("""
                                INSERT INTO arte_ai_media_remote_task (invocation_key, attempt_key, task_id, phase,
                                    observed_at, observe_until, reconcile_until, save_until, reported_images)
                                VALUES (:call, :attempt, :task, :phase, :at, :until, :retain,
                                    IF(:success = 1, :until, NULL), NULLIF(:images, 0))
                                """).bind("call", key(work.invocationId())).bind("attempt", key(attempt.attemptId())).bind("task", reply.taskId())
                        .bind("phase", reply.phase()).bind("at", now.toEpochMilli())
                        .bind("until", sooner(now.plus(Duration.ofMinutes(30)), invocation.request().options().deadline()).toEpochMilli())
                        .bind("retain", now.plus(TASK_WINDOW).toEpochMilli())
                        .bind("success", "SUCCEEDED".equals(reply.phase()) ? 1 : 0)
                        .bind("images", reply.images() == null ? 0 : reply.images()).then()
                        .then(outbox.updateQueue(work.invocationId(), false))));
    }

    private Mono<Task> observe(OutboxMessage work, Task previous, ImageGenerationHttp.Reply reply) {
        return transactions.required(() -> outbox.requireClaim(work).then(budgets.databaseTime()).flatMap(now -> {
            Instant saveUntil = previous.saveUntil();
            if (saveUntil == null && "SUCCEEDED".equals(reply.phase())) {
                Instant stageDeadline = now.isBefore(previous.observeUntil()) ? previous.executionDeadline() : previous.reconcileUntil();
                saveUntil = sooner(now.plus(Duration.ofMinutes(30)), stageDeadline);
            }
            Integer reported = previous.images() == null ? reply.images() : previous.images();
            Task next = new Task(previous.id(), previous.observeUntil(), previous.reconcileUntil(), saveUntil, previous.executionDeadline(), reported);
            DatabaseClient.GenericExecuteSpec update = database.sql("""
                            UPDATE arte_ai_media_remote_task SET phase = :phase, observed_at = :time, save_until = :save, reported_images = :images
                            WHERE invocation_key = :call AND task_id = :task
                            """).bind("phase", saveUntil == null ? reply.phase() : "SUCCEEDED").bind("time", now.toEpochMilli())
                    .bind("call", key(work.invocationId())).bind("task", previous.id());
            update = reported == null ? update.bindNull("images", Integer.class) : update.bind("images", reported);
            return (saveUntil == null ? update.bindNull("save", Long.class) : update.bind("save", saveUntil.toEpochMilli())).then()
                    .then(database.sql("""
                            DELETE FROM arte_ai_media_delivery WHERE invocation_key = :id
                              AND delivery_state IN (:states)
                            """).bind("id", key(work.invocationId())).bind("states", ResultEgress.QUERY_STATES).then())
                    .thenReturn(next);
        }));
    }

    private Mono<Task> findTask(OutboxMessage work, Attempt attempt) {
        return load(work).flatMap(invocation -> database.sql("""
                SELECT task_id, observe_until, reconcile_until, save_until, reported_images FROM arte_ai_media_remote_task
                WHERE invocation_key = :call AND attempt_key = :attempt
                """).bind("call", key(work.invocationId())).bind("attempt", key(attempt.attemptId())).map((row, metadata) -> {
            Long save = row.get("save_until", Long.class);
            return new Task(row.get("task_id", String.class), Instant.ofEpochMilli(row.get("observe_until", Long.class)),
                    Instant.ofEpochMilli(row.get("reconcile_until", Long.class)), save == null ? null : Instant.ofEpochMilli(save),
                    invocation.request().options().deadline(), row.get("reported_images", Integer.class));
        }).one());
    }

    private Mono<Boolean> queued(OutboxMessage work, Invocation invocation) {
        return outboxQueueDeadline(work).flatMap(queue -> budgets.databaseTime().map(now ->
                now.isBefore(queue) && now.isBefore(invocation.request().options().deadline())));
    }

    private Mono<Instant> outboxQueueDeadline(OutboxMessage work) {
        return database.sql("SELECT queue_deadline FROM arte_ai_outbox WHERE message_key = :id")
                .bind("id", work.messageId()).mapValue(Long.class).one().map(Instant::ofEpochMilli);
    }

    private Mono<Invocation> load(OutboxMessage work) {
        return lookups.find(work.owner(), work.invocationId()).switchIfEmpty(Mono.error(new AdmissionException(ResultCodeEnum.AI_NOT_FOUND)));
    }

    private static ExecutionCommands.Version version(OutboxMessage work, Invocation invocation) {
        return new ExecutionCommands.Version(work.owner(), work.invocationId(), invocation.version());
    }

    private static ExecutionError error(Invocation invocation, String code, boolean unknown, boolean effect) {
        return new ExecutionError(code, ExecutionError.Phase.DISPATCH, false,
                unknown ? ExecutionError.SideEffect.POSSIBLE : effect ? ExecutionError.SideEffect.CONFIRMED : ExecutionError.SideEffect.NONE,
                unknown ? ExecutionError.Certainty.UNKNOWN : ExecutionError.Certainty.KNOWN, invocation.request().context().traceId());
    }

    private static Instant sooner(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Money charge(ImageRate rate, Usage usage, Integer images) {
        if (rate == null) return null;
        if (rate.perImage() != null) {
            return images != null && images == 1 ? rate.perImage() : null;
        }
        return usage.inputTokens() == null || usage.outputTokens() == null ? null : rate.tokens(usage.inputTokens(), usage.outputTokens());
    }

    private static <T> Mono<T> applied(StoreOutcome<T> outcome) {
        return outcome.successful() ? Mono.just(outcome.value()) : Mono.error(AdmissionException.fromStoreRejection(outcome.code()));
    }

    private static Mono<Void> delay(Duration duration) {
        return Mono.error(new DispatchDeferredException(duration));
    }

    private record Target(ExecutionContext context, ResolvedBinding binding, ConnectionDefinition connection,
                          ImageRate rate) {
    }

    private record Task(String id, Instant observeUntil, Instant reconcileUntil, Instant saveUntil,
                        Instant executionDeadline, Integer images) {
    }
}
