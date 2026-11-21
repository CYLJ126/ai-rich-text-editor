package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.release.ToolReleaseRules;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.*;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolReleaseDigests;
import com.arte.ainew.spi.auth.ToolManagementAccess.Permit;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.ainew.spi.persistence.ToolReleaseStore;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static com.arte.ainew.pojo.execution.StoreOutcome.Code.*;
import static com.arte.ainew.pojo.tool.ToolRelease.State.*;
import static com.arte.ainew.pojo.tool.ToolReleaseReceipt.Rejection.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcToolCatalogStore.MAX_RECORD_BYTES;

/**
 * 使用 R2DBC 提交工具发布状态、固定兼容边及命令回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 14:04 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolReleaseStore implements ToolReleaseStore {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcToolCatalogStore catalog;
    private final ExecutionRecordCodec codec;
    private final Clock clock;

    public R2dbcToolReleaseStore(DatabaseClient database, PublicTransactionRunner transactions, R2dbcToolCatalogStore catalog,
                                 ExecutionRecordCodec codec, @Qualifier("newAiClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.catalog = catalog;
        this.codec = codec;
        this.clock = clock;
    }

    @Override
    public Mono<ToolRelease> find(DefinitionRef tool) {
        Objects.requireNonNull(tool).requireType("tool");
        return current(tool, false).switchIfEmpty(Mono.defer(() -> catalog.findTool(tool).map(ignored -> ToolRelease.draft(tool))));
    }

    @Override
    public Mono<Map<DefinitionRef, ToolRelease>> findKnown(List<DefinitionRef> tools) {
        var refs = ContractChecks.list(tools, "known tools", 0, 100);
        refs.forEach(ref -> ref.requireType("tool"));
        if (refs.isEmpty()) return Mono.just(Map.of());
        return database.sql("SELECT * FROM arte_ai_tool_release WHERE tool_key IN (:ids)")
                .bind("ids", refs.stream().map(R2dbcToolReleaseStore::id).distinct().toList())
                .map((row, metadata) -> release(row)).all().collectList().map(releases -> {
                    var result = new HashMap<DefinitionRef, ToolRelease>();
                    refs.forEach(ref -> result.put(ref, ToolRelease.draft(ref)));
                    for (var release : releases) {
                        if (result.replace(release.tool(), release) == null) throw new IllegalStateException("Tool release page identity mismatch");
                    }
                    return Map.copyOf(result);
                });
    }

    @Override
    public Mono<ToolCatalogStore.Page<ToolReleaseReceipt>> history(DefinitionRef tool, String afterKey, int limit) {
        Objects.requireNonNull(tool).requireType("tool");
        if (afterKey != null) ContractChecks.digest(afterKey, "afterKey");
        ContractChecks.range(limit, "limit", 1, 100);
        var query = database.sql("SELECT * FROM arte_ai_tool_release_command WHERE tool_key=:tool"
                + (afterKey == null ? "" : " AND command_key > :after") + " ORDER BY command_key LIMIT :limit")
                .bind("tool", id(tool)).bind("limit", limit + 1);
        if (afterKey != null) query = query.bind("after", afterKey);
        return query.map((row, metadata) -> receipt(row)).all().collectList().map(rows -> {
            boolean more = rows.size() > limit;
            var page = more ? rows.subList(0, limit) : rows;
            if (page.stream().anyMatch(r -> !r.command().tool().equals(tool))) throw new IllegalStateException("Release history identity mismatch");
            return new ToolCatalogStore.Page<>(page, more ? page.getLast().commandId() : null);
        });
    }

    @Override
    public Mono<StoreOutcome<ToolReleaseReceipt>> execute(TrustedActor actor, ToolReleaseCommand command, ToolPublicationValidation validation) {
        return save(actor, command, validation, Mono.empty());
    }

    @Override
    public Mono<StoreOutcome<ToolReleaseReceipt>> executeGuarded(TrustedActor actor, ToolReleaseCommand command,
                                                                 ToolPublicationValidation validation, Runnable authorization) {
        return save(actor, command, validation, Mono.fromRunnable(authorization));
    }

    @Override
    public Mono<StoreOutcome<ToolReleaseReceipt>> executeAuthorized(Permit permit, ToolReleaseCommand command,
                                                                    ToolPublicationValidation validation) {
        return save(permit.actor(), command, validation, Mono.defer(() -> permit.requireInReactiveTransaction(Set.of())));
    }

    private Mono<StoreOutcome<ToolReleaseReceipt>> save(TrustedActor actor, ToolReleaseCommand command,
                                                         ToolPublicationValidation validation, Mono<Void> authorization) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(command);
        ContractChecks.require(actor.principal().status() == PrincipalStatusEnum.ACTIVE, "Inactive release actor");
        boolean checked = command.action() == ToolReleaseCommand.Action.PUBLISH || command.action() == ToolReleaseCommand.Action.REENABLE;
        ContractChecks.require(checked || validation == null, "Revocation must not depend on publication validation");
        String subject = actor.principal().subjectId();
        var kind = actor.principal().kind();
        String token = commandKey(subject, kind, command.idempotencyKey());
        String request = requestDigest(subject, kind, command);
        var locks = new TreeSet<>(Set.of(token, key("tool-release-identity", command.tool().id())));
        return transactions.required(() -> authorization.thenMany(Flux.fromIterable(locks).concatMap(lock -> catalog.lock(lock).thenReturn(lock)))
                .then(database.sql("SELECT * FROM arte_ai_tool_release_command WHERE command_key=:id FOR UPDATE")
                        .bind("id", token).map((row, metadata) -> receipt(row)).one())
                .map(prior -> requestDigest(prior.actorSubjectId(), prior.actorKind(), prior.command()).equals(request)
                        && prior.actorSubjectId().equals(subject) && prior.actorKind() == kind
                        ? StoreOutcome.replayed(prior) : StoreOutcome.<ToolReleaseReceipt>rejected(IDEMPOTENCY_CONFLICT))
                .switchIfEmpty(Mono.defer(() -> {
                    var now = PlatformTimes.businessNow(clock);
                    return current(command.tool(), true)
                            .switchIfEmpty(Mono.defer(() -> catalog.findTool(command.tool()).map(ignored -> ToolRelease.draft(command.tool()))))
                            .map(Optional::of).defaultIfEmpty(Optional.empty())
                            .flatMap(before -> decide(actor, command, validation, before.orElse(null), now).flatMap(decision -> {
                                var result = new ToolReleaseReceipt(token, subject, kind, command,
                                        decision.code(), decision.rejection(), decision.release(), validation, now);
                                var mutation = decision.code() == APPLIED ? mutate(decision.release(), before.orElseThrow().version()) : Mono.<Void>empty();
                                return mutation.then(insertReceipt(result, request)).thenReturn(StoreOutcome.applied(result));
                            }));
                })));
    }

    Mono<ToolRelease> current(DefinitionRef ref, boolean lock) {
        return database.sql("SELECT * FROM arte_ai_tool_release WHERE tool_key=:id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", id(ref)).map((row, metadata) -> release(row)).one();
    }

    Mono<ToolRelease> successor(DefinitionRef ref, boolean lock) {
        return database.sql("SELECT * FROM arte_ai_tool_release WHERE compatible_from_key=:id" + (lock ? " FOR UPDATE" : ""))
                .bind("id", id(ref)).map((row, metadata) -> release(row)).one();
    }

    /** 同一事务依据现状和固定材料计算的发布结果。 */
    private record Decision(StoreOutcome.Code code, ToolReleaseReceipt.Rejection rejection, ToolRelease release) {}

    private Mono<Decision> decide(TrustedActor actor, ToolReleaseCommand command, ToolPublicationValidation validation,
                                  ToolRelease before, Instant now) {
        if (before == null) return Mono.just(new Decision(NOT_FOUND, TOOL_NOT_FOUND, null));
        if (before.version() != command.expectedVersion()) return Mono.just(new Decision(StoreOutcome.Code.VERSION_CONFLICT,
                ToolReleaseReceipt.Rejection.VERSION_CONFLICT, before));
        return switch (command.action()) {
            case PUBLISH, REENABLE -> publish(actor, command, validation, before, now);
            case DEPRECATE -> {
                var deadline = command.existingBindingsUntil();
                if (before.state() != PUBLISHED) yield Mono.just(rejected(INVALID_TRANSITION, before));
                if (deadline != null && !now.isBefore(deadline)) yield Mono.just(rejected(EXPIRED, before));
                yield Mono.just(applied(before, DEPRECATED, before.publication(), null, deadline, now));
            }
            case DISABLE -> Mono.just(before.state() != PUBLISHED && before.state() != DEPRECATED
                    ? rejected(INVALID_TRANSITION, before) : applied(before, DISABLED, before.publication(), before.state(), before.existingBindingsUntil(), now));
        };
    }

    private Mono<Decision> publish(TrustedActor actor, ToolReleaseCommand command, ToolPublicationValidation validation,
                                   ToolRelease before, Instant now) {
        boolean first = command.action() == ToolReleaseCommand.Action.PUBLISH;
        if (first ? before.state() != DRAFT : before.state() != DISABLED) return Mono.just(rejected(INVALID_TRANSITION, before));
        if (validation == null || !validation.valid() || validation.checkedAt().isAfter(now)
                || validation.checkedAt().isBefore(now.minus(Duration.ofMinutes(1)))) return Mono.just(rejected(VALIDATION_FAILED, before));
        return catalog.findArtifacts(command.tool()).switchIfEmpty(Mono.error(new IllegalStateException("Missing release artifacts"))).flatMap(artifacts -> {
            String digest = ToolReleaseDigests.contract(artifacts.tools().getFirst(), artifacts.providers().getFirst(), artifacts.schemas());
            var publication = before.publication();
            if (!digest.equals(validation.contractDigest()) || publication != null && !digest.equals(publication.contractDigest()))
                return Mono.just(rejected(CONTRACT_CHANGED, before));
            var review = publication == null ? command.review() : publication.review();
            if (!ToolReleaseRules.validProduct(artifacts, review)) return Mono.just(rejected(VALIDATION_FAILED, before));
            var deadline = before.existingBindingsUntil();
            if (publication != null) return Mono.just(deadline != null && !now.isBefore(deadline) ? rejected(EXPIRED, before)
                    : applied(before, before.resumeState(), publication, null, deadline, now));
            return compatibility(artifacts, review).map(result -> result == NONE
                    ? applied(before, PUBLISHED, new ToolRelease.Publication(digest, validation.discoveryChecksum(), review,
                            actor.principal().subjectId(), now), null, deadline, now) : rejected(result, before));
        });
    }

    private Mono<ToolReleaseReceipt.Rejection> compatibility(ToolCatalogStore.Batch target, ToolReleaseCommand.Review review) {
        var from = review.compatibleFrom();
        if (from == null) return Mono.just(NONE);
        return current(from, true).filter(value -> value.state() == PUBLISHED || value.state() == DEPRECATED)
                .flatMap(ignored -> successor(from, true).hasElement().flatMap(found -> found ? Mono.just(AMBIGUOUS_COMPATIBILITY)
                        : catalog.findArtifacts(from).switchIfEmpty(Mono.error(new IllegalStateException("Missing compatibility predecessor")))
                                .map(original -> ToolReleaseRules.compatibility(original, target)))).defaultIfEmpty(INCOMPATIBLE);
    }

    private static Decision rejected(ToolReleaseReceipt.Rejection reason, ToolRelease before) {
        return new Decision(INVALID_STATE, reason, before);
    }

    private static Decision applied(ToolRelease before, ToolRelease.State state, ToolRelease.Publication publication,
                                    ToolRelease.State resume, Instant deadline, Instant now) {
        return new Decision(APPLIED, NONE, new ToolRelease(before.tool(), state, before.version() + 1, publication, resume, deadline, now));
    }

    private Mono<Void> mutate(ToolRelease release, long expected) {
        String data = encode(release);
        var predecessor = release.publication().review().compatibleFrom();
        var query = expected == 0 ? database.sql("""
                INSERT INTO arte_ai_tool_release(tool_key, compatible_from_key, row_version, state, payload_digest, release_snapshot, updated_micros)
                VALUES (:tool, :from, :version, :state, :digest, :snapshot, :updated)
                """) : database.sql("""
                UPDATE arte_ai_tool_release SET row_version=:version, state=:state, payload_digest=:digest,
                     release_snapshot=:snapshot, updated_micros=:updated WHERE tool_key=:tool AND row_version=:expected
                """).bind("expected", expected);
        if (expected == 0) query = predecessor == null ? query.bindNull("from", String.class) : query.bind("from", id(predecessor));
        return query.bind("tool", id(release.tool())).bind("version", release.version()).bind("state", release.state().name())
                .bind("digest", CanonicalJson.sha256(data)).bind("snapshot", data).bind("updated", micros(release.changedAt()))
                .fetch().rowsUpdated().doOnNext(count -> {
                    if (count != 1) throw new IllegalStateException("Release update was not applied");
                }).then();
    }

    private Mono<Void> insertReceipt(ToolReleaseReceipt receipt, String request) {
        String data = encode(receipt);
        return database.sql("""
                INSERT INTO arte_ai_tool_release_command(command_key, actor_key, tool_key, request_digest, outcome, action,
                                                         payload_digest, receipt_snapshot, recorded_micros)
                VALUES (:id, :actor, :tool, :request, :outcome, :action, :digest, :snapshot, :recorded)
                """).bind("id", receipt.commandId()).bind("actor", actorKey(receipt.actorSubjectId(), receipt.actorKind()))
                .bind("tool", id(receipt.command().tool())).bind("request", request).bind("outcome", receipt.outcome().name())
                .bind("action", receipt.command().action().name()).bind("digest", CanonicalJson.sha256(data))
                .bind("snapshot", data).bind("recorded", micros(receipt.recordedAt())).fetch().rowsUpdated().doOnNext(count -> {
                    if (count != 1) throw new IllegalStateException("Release audit was not recorded");
                }).then();
    }

    private ToolRelease release(Row row) {
        var value = decode(row.get("release_snapshot", String.class), row.get("payload_digest", String.class), ToolRelease.class);
        var from = value.publication() == null ? null : value.publication().review().compatibleFrom();
        if (value.state() == DRAFT || !id(value.tool()).equals(row.get("tool_key", String.class))
                || value.version() != row.get("row_version", Long.class) || !value.state().name().equals(row.get("state", String.class))
                || micros(value.changedAt()) != row.get("updated_micros", Long.class)
                || !Objects.equals(row.get("compatible_from_key", String.class), from == null ? null : id(from)))
            throw new IllegalStateException("Release index integrity failure");
        return value;
    }

    private ToolReleaseReceipt receipt(Row row) {
        var value = decode(row.get("receipt_snapshot", String.class), row.get("payload_digest", String.class), ToolReleaseReceipt.class);
        if (!value.commandId().equals(row.get("command_key", String.class))
                || !value.commandId().equals(commandKey(value.actorSubjectId(), value.actorKind(), value.command().idempotencyKey()))
                || !actorKey(value.actorSubjectId(), value.actorKind()).equals(row.get("actor_key", String.class))
                || !id(value.command().tool()).equals(row.get("tool_key", String.class))
                || !requestDigest(value.actorSubjectId(), value.actorKind(), value.command()).equals(row.get("request_digest", String.class))
                || !value.command().action().name().equals(row.get("action", String.class))
                || !value.outcome().name().equals(row.get("outcome", String.class))
                || micros(value.recordedAt()) != row.get("recorded_micros", Long.class))
            throw new IllegalStateException("Release receipt index integrity failure");
        return value;
    }

    private String encode(Object value) {
        String json = CanonicalJson.normalize(codec.encode(value));
        ContractChecks.require(json.getBytes(StandardCharsets.UTF_8).length <= MAX_RECORD_BYTES, "Release record exceeds byte limit");
        return json;
    }

    private <T> T decode(String json, String digest, Class<T> type) {
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_RECORD_BYTES || !CanonicalJson.sha256(json).equals(digest))
            throw new IllegalStateException("Release snapshot integrity failure");
        return Objects.requireNonNull(codec.decode(json, type), "Missing release snapshot");
    }

    private static String requestDigest(String actor, PrincipalKindEnum kind, ToolReleaseCommand command) {
        return CanonicalJson.digest(CanonicalJson.fields("actor", actor, "kind", kind, "command", command));
    }

    private static String commandKey(String actor, PrincipalKindEnum kind, String idempotencyKey) {
        return key("tool-release-command", kind.name(), actor, idempotencyKey);
    }

    private static String actorKey(String actor, PrincipalKindEnum kind) {
        return key("tool-release-actor", kind.name(), actor);
    }

    private static String id(DefinitionRef ref) {
        return key(ref.type(), ref.id(), ref.version());
    }

    private static long micros(Instant value) {
        return Math.addExact(Math.multiplyExact(value.getEpochSecond(), 1_000_000L), value.getNano() / 1000);
    }
}
