package com.arte.app.platform.ai;

import com.arte.ainew.application.tool.binding.ToolBindingConstraints;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.pojo.execution.StoreOutcome;
import com.arte.ainew.pojo.tool.*;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.serialization.ToolBindingDigests;
import com.arte.ainew.spi.auth.ToolManagementAccess.Permit;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.ainew.spi.persistence.ToolBindingStore;
import com.arte.ainew.spi.persistence.ToolCatalogStore;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.ExecutionOwner;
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
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.arte.ainew.pojo.tool.ToolBindingResult.Rejection.*;
import static com.arte.ainew.serialization.CanonicalJson.key;
import static com.arte.app.platform.ai.R2dbcToolBindingCurrentReader.MAX_CHAIN_LENGTH;
import static com.arte.app.platform.ai.R2dbcToolCatalogStore.MAX_RECORD_BYTES;

/**
 * 使用 R2DBC 管理私有工具绑定的指针、不可变修订、升级预览及生效版本。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 14:08 ✾
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-tool.enabled"}, havingValue = "true")
public final class R2dbcToolBindingStore implements ToolBindingStore {
    private static final JsonMapper ACTIVE_JSON = JsonMapper.builder().build();
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final ExecutionRecordCodec codec;
    private final R2dbcToolBindingCurrentReader current;
    private final R2dbcToolCatalogStore catalog;
    private final R2dbcToolReleaseStore releases;
    private final Clock clock;

    public R2dbcToolBindingStore(DatabaseClient database, PublicTransactionRunner transactions, ExecutionRecordCodec codec,
                                 R2dbcToolBindingCurrentReader current, R2dbcToolCatalogStore catalog, R2dbcToolReleaseStore releases,
                                 @Qualifier("newAiClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.codec = codec;
        this.current = current;
        this.catalog = catalog;
        this.releases = releases;
        this.clock = clock;
    }

    @Override
    public Mono<ToolBindingDefinition> find(ExecutionOwner owner, String bindingId) {
        require(owner, bindingId);
        return current.header(bindingId, false).filter(header -> header.owner().equals(owner));
    }

    @Override
    public Mono<ToolBindingRevision> revision(ExecutionOwner owner, DefinitionRef ref) {
        requireRevision(ref);
        Objects.requireNonNull(owner);
        return transactions.readOnly(() -> find(owner, ref.id()).flatMap(header -> current.revision(ref, header, false)));
    }

    @Override
    public Mono<ToolCatalogStore.Page<ToolBindingDefinition>> list(ExecutionOwner owner, String afterKey, int limit) {
        Objects.requireNonNull(owner);
        page(afterKey, limit);
        var query = database.sql("""
                SELECT binding_key,owner_key,tool_id,row_version,payload_digest,snapshot FROM arte_ai_tool_binding WHERE owner_key=:owner
                """ + (afterKey == null ? "" : " AND binding_key > :after") + " ORDER BY binding_key LIMIT :limit")
                .bind("owner", ownerKey(owner)).bind("limit", limit + 1);
        if (afterKey != null) query = query.bind("after", afterKey);
        return query.map((row, metadata) -> current.readHeader(row)).all().collectList().map(rows -> {
            boolean more = rows.size() > limit;
            var items = more ? rows.subList(0, limit) : rows;
            if (items.stream().anyMatch(value -> !value.owner().equals(owner))) throw new IllegalStateException("Binding list ownership mismatch");
            return new ToolCatalogStore.Page<>(items, more ? bindingKey(items.getLast().bindingId()) : null);
        });
    }

    @Override
    public Mono<StoreOutcome<ToolBindingReceipt>> execute(TrustedActor actor, ExecutionOwner owner, ToolBindingCommand command) {
        return save(actor, owner, command, Mono.empty());
    }

    @Override
    public Mono<StoreOutcome<ToolBindingReceipt>> executeGuarded(TrustedActor actor, ExecutionOwner owner, ToolBindingCommand command,
                                                                  Runnable authorization) {
        return save(actor, owner, command, Mono.fromRunnable(authorization));
    }

    @Override
    public Mono<StoreOutcome<ToolBindingReceipt>> executeAuthorized(Permit permit, ToolBindingCommand command, Set<String> requiredScopes) {
        return save(permit.actor(), permit.owner(), command, Mono.defer(() -> permit.requireInReactiveTransaction(requiredScopes)));
    }

    private Mono<StoreOutcome<ToolBindingReceipt>> save(TrustedActor actor, ExecutionOwner owner, ToolBindingCommand command,
                                                          Mono<Void> authorization) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(owner);
        Objects.requireNonNull(command);
        ContractChecks.require(actor.principal().status() == PrincipalStatusEnum.ACTIVE
                && actor.principal().subjectId().equals(owner.subjectId()), "Only the active personal owner can manage bindings");
        var kind = actor.principal().kind();
        String token = commandKey(owner, kind.name(), command.idempotencyKey());
        boolean ensure = command.action() == ToolBindingCommand.Action.ENSURE_DEFAULT;
        String bindingId = ensure ? "default-tool-" + key(ownerKey(owner), command.settings().tool().id())
                : command.bindingId() == null ? "tool-" + token : command.bindingId();
        String hash = requestDigest(kind.name(), owner, command);
        ContractChecks.require(CanonicalJson.encode(command).getBytes(StandardCharsets.UTF_8).length <= MAX_RECORD_BYTES,
                "Binding command exceeds byte limit");
        return transactions.required(() -> authorization.then(lockBoth(token, bindingKey(bindingId)))
                .then(database.sql("""
                        SELECT command_key,owner_key,binding_key,request_digest,payload_digest,snapshot
                        FROM arte_ai_tool_binding_command WHERE command_key=:id FOR UPDATE
                        """).bind("id", token).map((row, metadata) -> receipt(row)).one())
                .map(prior -> prior.owner().equals(owner) && prior.actorKind() == kind
                        && requestDigest(prior.actorKind().name(), prior.owner(), prior.command()).equals(hash)
                        ? StoreOutcome.replayed(prior) : StoreOutcome.<ToolBindingReceipt>rejected(StoreOutcome.Code.IDEMPOTENCY_CONFLICT))
                .switchIfEmpty(Mono.defer(() -> current.header(bindingId, true).map(Optional::of).defaultIfEmpty(Optional.empty())
                        .flatMap(previous -> {
                            var now = PlatformTimes.businessNow(clock);
                            return change(owner, command, bindingId, previous.orElse(null), now).flatMap(result -> {
                                var receipt = new ToolBindingReceipt(token, owner.subjectId(), kind, owner, bindingId, command, result, now);
                                return insertReceipt(receipt, hash).thenReturn(StoreOutcome.applied(receipt));
                            });
                        }))));
    }

    private Mono<ToolBindingResult<ToolBindingDefinition>> change(ExecutionOwner owner, ToolBindingCommand command, String bindingId,
                                                                    ToolBindingDefinition before, Instant now) {
        if (before != null && !before.owner().equals(owner)) return Mono.just(ToolBindingResult.rejected(OWNER_MISMATCH, null));
        if (before == null && command.bindingId() != null) return Mono.just(ToolBindingResult.rejected(NOT_FOUND, null));
        if (before != null && command.action() == ToolBindingCommand.Action.ENSURE_DEFAULT)
            return Mono.just(ToolBindingResult.success(before, before.version()));
        if (before != null && before.version() != command.expectedVersion())
            return Mono.just(ToolBindingResult.rejected(VERSION_CONFLICT, before.version()));
        String toolId = before == null ? command.settings().tool().id() : before.toolId();
        return catalog.lock(key("tool-release-identity", toolId)).then(before == null
                ? Mono.defer(() -> changeSettings(owner, command, bindingId, toolId, null, null, now))
                : current.revision(before.revision(), before, true)
                        .switchIfEmpty(Mono.error(new IllegalStateException("Missing current binding revision")))
                        .flatMap(previous -> changeSettings(owner, command, bindingId, toolId, before, previous, now)));
    }

    private Mono<ToolBindingResult<ToolBindingDefinition>> changeSettings(ExecutionOwner owner, ToolBindingCommand command, String bindingId,
                                                                            String toolId, ToolBindingDefinition before, ToolBindingRevision previous,
                                                                            Instant now) {
        var settings = command.action() == ToolBindingCommand.Action.SET_ENABLED
                ? previous.settings().withEnabled(command.enabled()) : command.settings();
        long version = before == null ? 0 : before.version();
        if (!toolId.equals(settings.tool().id())) return rejected(TOOL_ID_MISMATCH, version);
        if (previous != null && command.action() == ToolBindingCommand.Action.SAVE && !settings.tool().equals(previous.settings().tool()))
            return rejected(USE_UPGRADE, version);
        if (previous != null && previous.settings().equals(settings)) return rejected(NO_CHANGE, version);
        long updated = Math.incrementExact(version);
        var revision = new DefinitionRef("binding", bindingId, "r" + updated);
        return validateChange(owner, command, before, previous, settings, revision, version, now).flatMap(failure -> {
            if (failure != NONE) return rejected(failure, version);
            var time = before != null && now.isBefore(before.updatedAt()) ? before.updatedAt() : now;
            var header = new ToolBindingDefinition(bindingId, owner, toolId, updated, settings.name(), settings.enabled(),
                    before == null ? now : before.createdAt(), time);
            return persist(header, new ToolBindingRevision(revision, owner, settings, time), version)
                    .thenReturn(ToolBindingResult.success(header, updated));
        });
    }

    private Mono<ToolBindingResult.Rejection> validateChange(ExecutionOwner owner, ToolBindingCommand command, ToolBindingDefinition before,
                                                               ToolBindingRevision previous, ToolBindingSettings settings, DefinitionRef revision,
                                                               long version, Instant now) {
        if (command.action() == ToolBindingCommand.Action.SET_ENABLED && !command.enabled()) return Mono.just(NONE);
        if (command.action() != ToolBindingCommand.Action.UPGRADE)
            return propose(owner, revision, version, settings, before == null, now).map(ToolBindingResult::rejection);
        return preview(before, previous, version, settings, now).map(preview -> {
            if (!preview.proposed().successful()) return preview.proposed().rejection();
            if (!preview.digest().equals(command.expectedPreviewDigest())) return PREVIEW_CHANGED;
            if (!preview.compatible() && !command.acceptIncompatible()) return INCOMPATIBLE;
            return NONE;
        });
    }

    private static Mono<ToolBindingResult<ToolBindingDefinition>> rejected(ToolBindingResult.Rejection reason, long version) {
        return Mono.just(ToolBindingResult.rejected(reason, version == 0 ? null : version));
    }

    @Override
    public Mono<ToolBindingUpgradePreview> preview(ExecutionOwner owner, String bindingId, long expectedVersion, ToolBindingSettings settings) {
        require(owner, bindingId);
        ContractChecks.range(expectedVersion, "expectedVersion", 1, Long.MAX_VALUE - 1);
        Objects.requireNonNull(settings);
        return transactions.required(() -> catalog.lock(bindingKey(bindingId)).then(current.header(bindingId, true))
                .filter(header -> header.owner().equals(owner))
                .flatMap(header -> catalog.lock(key("tool-release-identity", header.toolId()))
                        .then(current.revision(header.revision(), header, true))
                        .switchIfEmpty(Mono.error(new IllegalStateException("Missing current binding revision")))
                        .flatMap(prior -> preview(header, prior, expectedVersion, settings, PlatformTimes.businessNow(clock)))));
    }

    private Mono<ToolBindingUpgradePreview> preview(ToolBindingDefinition before, ToolBindingRevision previous, long expectedVersion,
                                                     ToolBindingSettings settings, Instant now) {
        var old = previous.settings();
        return current.select(old, now, true).map(ToolRelease::tool).defaultIfEmpty(old.tool())
                .onErrorReturn(R2dbcToolBindingCurrentReader.InvalidChain.class, old.tool())
                .flatMap(actual -> {
                    var changes = changes(old, settings);
                    if (before.version() != expectedVersion) return Mono.just(unavailable(before, expectedVersion, old, actual, changes, VERSION_CONFLICT));
                    if (!before.toolId().equals(settings.tool().id()))
                        return Mono.just(unavailable(before, expectedVersion, old, actual, changes, TOOL_ID_MISMATCH));
                    var ref = new DefinitionRef("binding", before.bindingId(), "r" + Math.incrementExact(expectedVersion));
                    return propose(before.owner(), ref, before.version(), settings, !settings.tool().equals(old.tool()), now)
                            .flatMap(result -> {
                                if (!result.successful()) return Mono.just(unavailable(before, expectedVersion, old, actual, changes, result.rejection()));
                                var plan = result.value();
                                return compatible(actual, plan.tool().tool().definition(), new LinkedHashSet<>()).flatMap(compatible ->
                                        catalog.findArtifacts(actual).doOnNext(original -> addMaterialChanges(changes, old, original.tools().getFirst().tool(), plan)).then(
                                                previewDigest(before, actual, settings, plan, compatible, changes)).map(digest ->
                                                new ToolBindingUpgradePreview(before.bindingId(), expectedVersion, old.tool(), actual, compatible,
                                                        changes, result, digest)));
                            }).onErrorResume(R2dbcToolBindingCurrentReader.InvalidChain.class,
                                    failure -> Mono.just(unavailable(before, expectedVersion, old, actual, changes, failure.reason)));
                });
    }

    private Mono<Boolean> compatible(DefinitionRef from, DefinitionRef to, Set<DefinitionRef> seen) {
        if (seen.size() >= MAX_CHAIN_LENGTH) return Mono.error(new R2dbcToolBindingCurrentReader.InvalidChain(CHAIN_LIMIT_EXCEEDED));
        if (from.equals(to)) return Mono.just(true);
        if (!seen.add(from)) return Mono.error(new R2dbcToolBindingCurrentReader.InvalidChain(CHAIN_INVALID));
        return releases.successor(from, true).flatMap(next -> {
            if (!next.tool().id().equals(to.id()) || !from.equals(next.publication().review().compatibleFrom()))
                return Mono.error(new R2dbcToolBindingCurrentReader.InvalidChain(CHAIN_INVALID));
            return compatible(next.tool(), to, seen);
        }).defaultIfEmpty(false);
    }

    private Mono<String> previewDigest(ToolBindingDefinition header, DefinitionRef original, ToolBindingSettings settings, ToolBindingResolution plan,
                                       boolean compatible, List<ToolBindingUpgradePreview.Change> changes) {
        return releaseFact(settings.tool()).flatMap(baseline -> releaseFact(plan.tool().tool().definition()).flatMap(target ->
                releaseFact(original).map(prior -> CanonicalJson.digest(CanonicalJson.fields("format", "tool-binding-upgrade-v1",
                        "owner", header.owner(), "binding", header.bindingId(), "expectedVersion", header.version(),
                        "settings", ToolBindingDigests.settings(settings), "plan", plan.definition(), "baselineRelease", baseline.orElse(null),
                        "targetRelease", target.orElse(null), "originalRelease", prior.orElse(null), "compatible", compatible, "changes", changes)))));
    }

    private Mono<Optional<ToolRelease>> releaseFact(DefinitionRef tool) {
        return releases.current(tool, true).map(Optional::of).defaultIfEmpty(Optional.empty());
    }

    private static ToolBindingUpgradePreview unavailable(ToolBindingDefinition header, long expected, ToolBindingSettings old, DefinitionRef actual,
                                                          List<ToolBindingUpgradePreview.Change> changes, ToolBindingResult.Rejection reason) {
        return new ToolBindingUpgradePreview(header.bindingId(), expected, old.tool(), actual, false, changes,
                ToolBindingResult.rejected(reason, header.version()), null);
    }

    private static void addMaterialChanges(List<ToolBindingUpgradePreview.Change> changes, ToolBindingSettings old,
                                          ToolDefinition original, ToolBindingResolution plan) {
        var next = plan.tool().tool();
        if (!Objects.equals(original.price(), next.price())) changes.add(ToolBindingUpgradePreview.Change.PRICE);
        if (!original.risk().equals(next.risk())) changes.add(ToolBindingUpgradePreview.Change.RISK);
        if (!original.capabilities().equals(next.capabilities())) changes.add(ToolBindingUpgradePreview.Change.CAPABILITIES);
        if (!original.defaultPolicy().equals(next.defaultPolicy()) && !changes.contains(ToolBindingUpgradePreview.Change.EXECUTION_POLICY))
            changes.add(ToolBindingUpgradePreview.Change.EXECUTION_POLICY);
        if (!ToolBindingConstraints.merge(original.defaultConfiguration(), old.configuration()).equals(plan.effectiveConfiguration())
                && !changes.contains(ToolBindingUpgradePreview.Change.CONFIGURATION))
            changes.add(ToolBindingUpgradePreview.Change.CONFIGURATION);
        var oldOrigins = old.networkOrigins() == null ? original.risk().allowedNetworkOrigins() : old.networkOrigins();
        if (!oldOrigins.equals(plan.networkOrigins()) && !changes.contains(ToolBindingUpgradePreview.Change.NETWORK_ORIGINS))
            changes.add(ToolBindingUpgradePreview.Change.NETWORK_ORIGINS);
    }

    private Mono<ToolBindingResult<ToolBindingResolution>> propose(ExecutionOwner owner, DefinitionRef ref, long version,
                                                                  ToolBindingSettings settings, boolean creating, Instant now) {
        return current.propose(owner, ref, version, settings, creating, now, true, ignored -> {});
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> inspect(ExecutionOwner owner, String bindingId) {
        return current.inspect(owner, bindingId);
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> inspect(ExecutionOwner owner, String bindingId, Consumer<ToolCatalogStore.Batch> artifacts) {
        return current.inspect(owner, bindingId, artifacts);
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> resolve(ExecutionOwner owner, String bindingId) {
        return current.resolve(owner, bindingId);
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref) {
        return current.fixed(owner, ref);
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> fixed(ExecutionOwner owner, DefinitionRef ref, Consumer<ToolCatalogStore.Batch> artifacts) {
        return current.fixed(owner, ref, artifacts);
    }

    @Override
    public Mono<ToolBindingResult<ToolBindingResolution>> inspectActive(ExecutionOwner owner, DefinitionRef binding) {
        return current.inspectActive(owner, binding);
    }


    @Override
    public Mono<List<ActiveToolBinding>> active(ExecutionOwner owner, List<String> toolIds) {
        Objects.requireNonNull(owner);
        var ids = ContractChecks.list(toolIds, "tool IDs", 0, 100);
        ContractChecks.unique(ids, "tool IDs");
        ids.forEach(tool -> ContractChecks.id(tool, "toolId"));
        if (ids.isEmpty()) return Mono.just(List.of());
        var slots = ids.stream().map(tool -> activeSlot(owner, tool)).toList();
        return database.sql("""
                SELECT r.slot_key,r.row_version,r.snapshot FROM arte_ai_tool_active_binding r
                JOIN (SELECT slot_key,MAX(row_version) AS latest_version FROM arte_ai_tool_active_binding
                      WHERE slot_key IN (:slots) GROUP BY slot_key) latest
                  ON r.slot_key=latest.slot_key AND r.row_version=latest.latest_version
                """).bind("slots", slots).map((row, metadata) -> activeValue(row, owner)).all().collectList();
    }

    @Override
    public Mono<StoreOutcome<ActiveToolBinding>> activate(ExecutionOwner owner, String toolId, DefinitionRef revision,
                                                          long expectedVersion, String operationKey, Runnable authorization,
                                                          Consumer<Set<String>> scopes) {
        return activate(owner, toolId, revision, expectedVersion, operationKey, Mono.fromRunnable(authorization),
                required -> Mono.fromRunnable(() -> scopes.accept(required)));
    }

    @Override
    public Mono<StoreOutcome<ActiveToolBinding>> activateAuthorized(Permit permit, String toolId, DefinitionRef revision,
                                                                      long expectedVersion, String operationKey) {
        return activate(permit.owner(), toolId, revision, expectedVersion, operationKey,
                Mono.defer(() -> permit.requireInReactiveTransaction(Set.of())), permit::requireInReactiveTransaction);
    }

    private Mono<StoreOutcome<ActiveToolBinding>> activate(ExecutionOwner owner, String toolId, DefinitionRef ref, long expected,
                                                            String operationKey, Mono<Void> authorize, Function<Set<String>, Mono<Void>> scopes) {
        ContractChecks.id(toolId, "toolId");
        ContractChecks.id(operationKey, "operationKey");
        ContractChecks.range(expected, "expectedVersion", 0, Long.MAX_VALUE - 1);
        requireRevision(ref);
        require(owner, ref.id());
        String slot = activeSlot(owner, toolId);
        String command = key("activate-tool-binding", ownerKey(owner), operationKey);
        String digest = CanonicalJson.digest(CanonicalJson.fields("slot", slot, "revision", ref, "expected", expected));
        return transactions.required(() -> authorize.then(lockBoth(command, slot))
                .then(database.sql("""
                        SELECT slot_key,row_version,request_digest,snapshot FROM arte_ai_tool_active_binding WHERE operation_key=:id FOR UPDATE
                        """).bind("id", command).map((row, metadata) ->
                        digest.equals(row.get("request_digest", String.class)) ? StoreOutcome.replayed(activeValue(row, owner))
                                : StoreOutcome.<ActiveToolBinding>rejected(StoreOutcome.Code.IDEMPOTENCY_CONFLICT)).one())
                .switchIfEmpty(Mono.defer(() -> database.sql("""
                        SELECT row_version FROM arte_ai_tool_active_binding WHERE slot_key=:slot ORDER BY row_version DESC LIMIT 1 FOR UPDATE
                        """).bind("slot", slot).mapValue(Long.class).one().defaultIfEmpty(0L)
                        .flatMap(version -> version != expected ? Mono.just(StoreOutcome.rejected(StoreOutcome.Code.VERSION_CONFLICT))
                                : activateVersion(owner, toolId, ref, slot, command, digest, Math.incrementExact(version), scopes)))));
    }

    private Mono<StoreOutcome<ActiveToolBinding>> activateVersion(ExecutionOwner owner, String toolId, DefinitionRef ref, String slot,
                                                                   String command, String digest, long version,
                                                                   Function<Set<String>, Mono<Void>> scopes) {
        return catalog.lock(bindingKey(ref.id())).then(current.header(ref.id(), true))
                .filter(header -> header.owner().equals(owner) && header.toolId().equals(toolId))
                .flatMap(header -> current.revision(ref, header, true).flatMap(revision -> {
                    if (!header.enabled() || !revision.settings().enabled()) return Mono.just(StoreOutcome.<ActiveToolBinding>rejected(StoreOutcome.Code.INVALID_STATE));
                    return catalog.lock(key("tool-release-identity", toolId)).then(Mono.defer(() ->
                            propose(owner, ref, header.version(), revision.settings(), false, PlatformTimes.businessNow(clock))))
                            .flatMap(result -> {
                                if (!result.successful()) return Mono.just(StoreOutcome.<ActiveToolBinding>rejected(StoreOutcome.Code.INVALID_STATE));
                                var plan = result.value();
                                var tool = plan.tool().tool();
                                var active = new ActiveToolBinding(tool.definition(), ref, plan.definition(), tool.title(), Long.toString(version));
                                return Mono.defer(() -> scopes.apply(tool.risk().requiredScopes())).then(current.recordPlan(plan))
                                        .then(insertActive(active, slot, command, digest, version)).thenReturn(StoreOutcome.applied(active));
                            });
                })).defaultIfEmpty(StoreOutcome.rejected(StoreOutcome.Code.NOT_FOUND));
    }

    private Mono<Void> insertActive(ActiveToolBinding active, String slot, String command, String digest, long version) {
        return one(database.sql("""
                INSERT INTO arte_ai_tool_active_binding(slot_key,row_version,operation_key,request_digest,snapshot)
                VALUES (:slot,:version,:command,:digest,:snapshot)
                """).bind("slot", slot).bind("version", version).bind("command", command)
                .bind("digest", digest).bind("snapshot", CanonicalJson.encode(active)), "Active binding was not recorded");
    }

    private ActiveToolBinding activeValue(Row row, ExecutionOwner owner) {
        var active = ACTIVE_JSON.readValue(row.get("snapshot", String.class), ActiveToolBinding.class);
        if (!activeSlot(owner, active.tool().id()).equals(row.get("slot_key", String.class))
                || !active.version().equals(Long.toString(row.get("row_version", Long.class))))
            throw new IllegalStateException("Active tool binding index integrity failure");
        return active;
    }

    @Override
    public Mono<ToolCatalogStore.Page<ToolBindingReceipt>> history(ExecutionOwner owner, String bindingId, String afterKey, int limit) {
        require(owner, bindingId);
        page(afterKey, limit);
        var query = database.sql("""
                SELECT command_key,owner_key,binding_key,request_digest,payload_digest,snapshot
                FROM arte_ai_tool_binding_command WHERE owner_key=:owner AND binding_key=:binding
                """ + (afterKey == null ? "" : " AND command_key > :after") + " ORDER BY command_key LIMIT :limit")
                .bind("owner", ownerKey(owner)).bind("binding", bindingKey(bindingId)).bind("limit", limit + 1);
        if (afterKey != null) query = query.bind("after", afterKey);
        return query.map((row, metadata) -> receipt(row)).all().collectList().map(rows -> {
            boolean more = rows.size() > limit;
            var items = more ? rows.subList(0, limit) : rows;
            if (items.stream().anyMatch(value -> !value.owner().equals(owner) || !value.bindingId().equals(bindingId)))
                throw new IllegalStateException("Binding history identity mismatch");
            return new ToolCatalogStore.Page<>(items, more ? items.getLast().commandId() : null);
        });
    }

    private Mono<Void> persist(ToolBindingDefinition header, ToolBindingRevision revision, long expected) {
        String snapshot = encode(header);
        var query = expected == 0 ? database.sql("""
                INSERT INTO arte_ai_tool_binding(binding_key,owner_key,tool_id,row_version,payload_digest,snapshot)
                VALUES (:id,:owner,:tool,:version,:digest,:snapshot)
                """) : database.sql("""
                UPDATE arte_ai_tool_binding SET row_version=:version,payload_digest=:digest,snapshot=:snapshot
                WHERE binding_key=:id AND owner_key=:owner AND tool_id=:tool AND row_version=:expected
                """).bind("expected", expected);
        String binding = bindingKey(header.bindingId());
        String artifact = id(revision.definition());
        String revisionSnapshot = encode(revision);
        return one(query.bind("id", binding).bind("owner", ownerKey(header.owner())).bind("tool", header.toolId())
                .bind("version", header.version()).bind("digest", CanonicalJson.sha256(snapshot)).bind("snapshot", snapshot),
                "Binding update was not applied").then(one(database.sql("""
                INSERT INTO arte_ai_tool_binding_revision(artifact_key,binding_key,revision_key,tool_key,payload_digest,snapshot)
                VALUES (:id,:binding,:id,:tool,:digest,:snapshot)
                """).bind("id", artifact).bind("binding", binding).bind("tool", id(revision.settings().tool()))
                .bind("digest", CanonicalJson.sha256(revisionSnapshot)).bind("snapshot", revisionSnapshot), "Binding revision was not recorded"));
    }

    private Mono<Void> insertReceipt(ToolBindingReceipt receipt, String digest) {
        String snapshot = encode(receipt);
        return one(database.sql("""
                INSERT INTO arte_ai_tool_binding_command(command_key,owner_key,binding_key,request_digest,payload_digest,snapshot)
                VALUES (:id,:owner,:binding,:request,:digest,:snapshot)
                """).bind("id", receipt.commandId()).bind("owner", ownerKey(receipt.owner()))
                .bind("binding", bindingKey(receipt.bindingId())).bind("request", digest)
                .bind("digest", CanonicalJson.sha256(snapshot)).bind("snapshot", snapshot), "Binding audit was not recorded");
    }

    private ToolBindingReceipt receipt(Row row) {
        String snapshot = row.get("snapshot", String.class);
        if (snapshot.getBytes(StandardCharsets.UTF_8).length > MAX_RECORD_BYTES
                || !CanonicalJson.sha256(snapshot).equals(row.get("payload_digest", String.class)))
            throw new IllegalStateException("Binding snapshot integrity failure");
        var value = codec.decode(snapshot, ToolBindingReceipt.class);
        if (!value.commandId().equals(row.get("command_key", String.class))
                || !commandKey(value.owner(), value.actorKind().name(), value.command().idempotencyKey()).equals(value.commandId())
                || !ownerKey(value.owner()).equals(row.get("owner_key", String.class))
                || !bindingKey(value.bindingId()).equals(row.get("binding_key", String.class))
                || !requestDigest(value.actorKind().name(), value.owner(), value.command()).equals(row.get("request_digest", String.class)))
            throw new IllegalStateException("Binding receipt index integrity failure");
        return value;
    }

    private String encode(Object value) {
        String json = CanonicalJson.normalize(codec.encode(value));
        ContractChecks.require(json.getBytes(StandardCharsets.UTF_8).length <= MAX_RECORD_BYTES, "Binding record exceeds byte limit");
        return json;
    }

    private Mono<Void> lockBoth(String first, String second) {
        return Flux.fromIterable(new TreeSet<>(Set.of(first, second))).concatMap(catalog::lock).then();
    }

    private static Mono<Void> one(DatabaseClient.GenericExecuteSpec statement, String message) {
        return statement.fetch().rowsUpdated().doOnNext(count -> {
            if (count != 1) throw new IllegalStateException(message);
        }).then();
    }

    private static String activeSlot(ExecutionOwner owner, String toolId) {
        return key("active-tool-binding", ownerKey(owner), toolId);
    }

    private static String requestDigest(String kind, ExecutionOwner owner, ToolBindingCommand command) {
        return CanonicalJson.digest(CanonicalJson.fields("owner", owner, "kind", kind, "action", command.action(), "binding", command.bindingId(),
                "version", command.expectedVersion(), "key", command.idempotencyKey(), "reason", command.reason(), "enabled", command.enabled(),
                "settings", command.settings() == null ? null : ToolBindingDigests.settings(command.settings()),
                "preview", command.expectedPreviewDigest(), "acceptIncompatible", command.acceptIncompatible()));
    }

    private static List<ToolBindingUpgradePreview.Change> changes(ToolBindingSettings a, ToolBindingSettings b) {
        var changes = new ArrayList<ToolBindingUpgradePreview.Change>();
        if (!a.tool().equals(b.tool())) changes.add(ToolBindingUpgradePreview.Change.TOOL_VERSION);
        if (a.versionPolicy() != b.versionPolicy()) changes.add(ToolBindingUpgradePreview.Change.VERSION_POLICY);
        if (!a.configuration().equals(b.configuration())) changes.add(ToolBindingUpgradePreview.Change.CONFIGURATION);
        if (!a.secrets().equals(b.secrets())) changes.add(ToolBindingUpgradePreview.Change.SECRET_REFERENCES);
        if (!Objects.equals(a.policy(), b.policy())) changes.add(ToolBindingUpgradePreview.Change.EXECUTION_POLICY);
        if (!Objects.equals(a.networkOrigins(), b.networkOrigins()))
            changes.add(ToolBindingUpgradePreview.Change.NETWORK_ORIGINS);
        if (a.enabled() != b.enabled()) changes.add(ToolBindingUpgradePreview.Change.ENABLED);
        if (!a.name().equals(b.name())) changes.add(ToolBindingUpgradePreview.Change.NAME);
        return changes;
    }

    private static String bindingKey(String id) {
        return key("tool-binding", id);
    }

    private static String ownerKey(ExecutionOwner owner) {
        return key("tool-binding-owner", owner.tenantId(), owner.workspaceId(), owner.subjectId());
    }

    private static String commandKey(ExecutionOwner owner, String kind, String command) {
        return key("tool-binding-command", ownerKey(owner), kind, owner.subjectId(), command);
    }

    private static String id(DefinitionRef ref) {
        return key(ref.type(), ref.id(), ref.version());
    }

    private static void require(ExecutionOwner owner, String id) {
        Objects.requireNonNull(owner);
        ContractChecks.id(id, "bindingId");
    }

    private static void requireRevision(DefinitionRef ref) {
        Objects.requireNonNull(ref).requireType("binding");
        ContractChecks.require(ref.version().matches("r[1-9][0-9]{0,18}"), "Expected binding revision");
    }

    private static void page(String after, int limit) {
        if (after != null) ContractChecks.digest(after, "afterKey");
        ContractChecks.range(limit, "limit", 1, 100);
    }

}
