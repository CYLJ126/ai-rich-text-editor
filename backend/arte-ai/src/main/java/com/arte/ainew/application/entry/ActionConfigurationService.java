package com.arte.ainew.application.entry;

import com.arte.ainew.api.entry.ActionConfigurations.*;
import com.arte.ainew.api.entry.ActionPresetDefinition;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.validation.ContractChecks;
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore;
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore.History;
import com.arte.ainew.persistence.jdbc.JdbcActionConfigurationStore.State;
import com.arte.ainew.serialization.CanonicalJson;
import com.arte.ainew.spi.auth.ActionConfigurationAccess.Session;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * 保存不可变修订，串行更新单一生效指向，并在同一事务内登记命令回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
public final class ActionConfigurationService {

    private static final int PAGE_SIZE = 20;

    private final TreeMap<String, ActionPresetDefinition> definitions = new TreeMap<>();
    private final JdbcActionConfigurationStore store;
    private final PublicTransactionRunner transactions;
    private final Scheduler scheduler;

    public ActionConfigurationService(List<ActionPresetDefinition> published, JdbcActionConfigurationStore store,
                                      PublicTransactionRunner transactions, Scheduler scheduler) {
        for (var definition : published) {
            if (definitions.putIfAbsent(definition.definitionRef().id(), definition) != null)
                throw new IllegalArgumentException("Duplicate configurable action");
        }
        this.store = store;
        this.transactions = transactions;
        this.scheduler = scheduler;
    }

    public Mono<Page<Summary>> list(Session session, Scope scope, String cursor, String keyword, VersionFilter versionFilter) {
        if (cursor != null) ContractChecks.id(cursor, "cursor");
        String query = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        return inScope(session, scope, owner -> {
            var matches = (cursor == null ? definitions : definitions.tailMap(cursor, false)).entrySet().stream()
                    .filter(item -> item.getKey().toLowerCase(Locale.ROOT).contains(query)
                            || item.getValue().title().toLowerCase(Locale.ROOT).contains(query))
                    .map(item -> new Summary(item.getKey(), item.getValue().title(),
                            active(item.getValue(), store.state(id(owner, item.getKey())))))
                    .filter(summary -> matchesVersion(summary.active(), versionFilter))
                    .limit(PAGE_SIZE + 1).toList();
            if (matches.size() <= PAGE_SIZE) return new Page<>(matches, null);
            var records = matches.subList(0, PAGE_SIZE);
            return new Page<>(records, records.getLast().entryId());
        });
    }

    private static boolean matchesVersion(Active active, VersionFilter filter) {
        if (filter == null) return true;
        return switch (filter) {
            case SYSTEM_DEFAULT -> active.selection() == Selection.SYSTEM_DEFAULT;
            case PERSONAL -> active.selection() == Selection.PERSONAL;
            case UNAVAILABLE -> !active.available();
        };
    }

    public Mono<Detail> detail(Session session, Scope scope, String entryId, String cursor) {
        Long before = cursor == null ? null : version(cursor, false);
        return inScope(session, scope, owner -> {
            var definition = definition(entryId);
            String id = id(owner, entryId);
            var state = store.state(id);
            var history = store.history(id, entryId, before, PAGE_SIZE + 1);
            var page = history.stream().limit(PAGE_SIZE).map(History::revision).toList();
            String next = history.size() > PAGE_SIZE ? Long.toString(history.get(PAGE_SIZE - 1).position()) : null;
            var active = active(definition, state);
            var activeRevision = active.available() && active.ref() != null
                    ? page.stream().filter(revision -> active.ref().equals(revision.ref())).findFirst()
                            .orElseGet(() -> store.revision(id, entryId, active.ref()))
                    : null;
            return new Detail(definition, Long.toString(state.version()), active, new Page<>(page, next), activeRevision);
        });
    }

    public Mono<Receipt> save(Session session, Scope scope, String entryId, String key, Save command) {
        long expected = version(command.expectedVersion(), true);
        if (command.presetId() != null) ContractChecks.id(command.presetId(), "presetId");
        if (command.fromPresetRevision() != null) {
            ContractChecks.require(command.presetId() != null, "Missing preset identifier");
            version(command.fromPresetRevision(), false);
        }
        ContractChecks.require(command.overrides() != null && command.overrides().size() <= 16, "Invalid action overrides");
        command.overrides().forEach((name, value) -> {
            ContractChecks.id(name, "override field");
            if (value == null || !(value.isBoolean() || value.isIntegralNumber() && value.canConvertToInt()
                    || value.isString() && value.asString().length() <= 4096))
                throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        });
        return inScope(session, scope, owner -> {
            var definition = definition(entryId);
            return write(id(owner, entryId), key, "save", command, expected, (id, state) -> {
                if (!definition.definitionRef().equals(command.definitionRef()))
                    throw new AdmissionException(AI_VERSION_CONFLICT);
                validateOverrides(definition, command.overrides());
                String presetId = command.presetId();
                long next = 1;
                if (presetId == null) {
                    presetId = UUID.randomUUID().toString();
                } else {
                    Long latest = store.latestRevision(id, presetId);
                    if (latest == null || command.fromPresetRevision() != null
                            && store.revision(id, entryId, new RevisionRef(presetId, command.fromPresetRevision())) == null)
                        throw new AdmissionException(AI_NOT_FOUND);
                    next = Math.incrementExact(latest);
                }
                var revision = new Revision(new RevisionRef(presetId, Long.toString(next)), definition.definitionRef(), command.overrides());
                var updated = new State(Math.incrementExact(state.version()), state.active(), state.definitionVersion());
                store.append(id, updated.version(), revision);
                store.update(id, updated);
                return new Receipt(key, Long.toString(updated.version()), active(definition, updated), revision);
            });
        });
    }

    public Mono<Receipt> activate(Session session, Scope scope, String entryId, String key, Activate command) {
        long expected = version(command.expectedVersion(), true);
        ContractChecks.require(command.selection() != null
                && (command.selection() == Selection.PERSONAL) == (command.revision() != null), "Invalid selection");
        if (command.revision() != null) {
            ContractChecks.id(command.revision().presetId(), "presetId");
            version(command.revision().presetRevision(), false);
        }
        return inScope(session, scope, owner -> {
            var definition = definition(entryId);
            return write(id(owner, entryId), key, "activate", command, expected, (id, state) -> {
                RevisionRef ref = command.revision();
                if (ref != null) {
                    var revision = store.revision(id, entryId, ref);
                    if (revision == null) throw new AdmissionException(AI_NOT_FOUND);
                    if (!revision.definitionRef().equals(definition.definitionRef()))
                        throw new AdmissionException(AI_VERSION_CONFLICT);
                }
                var updated = new State(Math.incrementExact(state.version()), ref, ref == null ? null : definition.definitionRef().version());
                store.update(id, updated);
                return new Receipt(key, Long.toString(updated.version()), active(definition, updated), null);
            });
        });
    }

    public Mono<Receipt> receipt(Session session, Scope scope, String entryId, String key) {
        ContractChecks.id(key, "operationKey");
        ContractChecks.id(entryId, "entryId");
        return inScope(session, scope, owner -> {
            var previous = store.command(id(owner, entryId), key);
            if (previous == null) throw new AdmissionException(AI_NOT_FOUND);
            return previous.receipt();
        });
    }

    public record Effective(Active active, Map<String, JsonNode> values) {
    }

    public Mono<Effective> effective(ExecutionOwner owner, String entryId, Map<String, JsonNode> overrides) {
        return Mono.fromCallable(() -> {
            var definition = definition(entryId);
            String id = id(owner, entryId);
            var active = active(definition, store.state(id));
            if (!active.available()) throw new AdmissionException(AI_VERSION_CONFLICT);
            var values = new TreeMap<String, JsonNode>();
            if (active.ref() != null) {
                var revision = store.revision(id, entryId, active.ref());
                if (revision == null || !revision.definitionRef().equals(active.definitionRef()))
                    throw new AdmissionException(AI_VERSION_CONFLICT);
                values.putAll(revision.overrides());
            }
            values.putAll(overrides);
            validateOverrides(definition, values);
            definition.fields().forEach((name, field) -> values.putIfAbsent(name, field.defaultValue()));
            return new Effective(active, Map.copyOf(values));
        }).subscribeOn(scheduler);
    }

    public void requireActiveInCurrentTransaction(ExecutionOwner owner, Active expected) {
        transactions.requireWritable();
        String entryId = expected.definitionRef().id();
        if (!active(definition(entryId), store.lock(id(owner, entryId))).equals(expected))
            throw new AdmissionException(AI_VERSION_CONFLICT);
    }

    private Receipt write(String id, String key, String operation, Object intent, long expected,
                          java.util.function.BiFunction<String, State, Receipt> work) {
        ContractChecks.id(key, "operationKey");
        String digest = CanonicalJson.digest(CanonicalJson.fields("operation", operation, "command", intent));
        var state = store.lock(id);
        var previous = store.command(id, key);
        if (previous != null) {
            if (!previous.digest().equals(digest)) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
            return previous.receipt();
        }
        if (state.version() != expected) throw new AdmissionException(AI_VERSION_CONFLICT);
        var receipt = work.apply(id, state);
        store.record(id, digest, receipt);
        return receipt;
    }

    private ActionPresetDefinition definition(String entryId) {
        ContractChecks.id(entryId, "entryId");
        var definition = definitions.get(entryId);
        if (definition == null) throw new AdmissionException(AI_ACTION_NOT_FOUND);
        return definition;
    }

    private static void validateOverrides(ActionPresetDefinition definition, Map<String, JsonNode> overrides) {
        overrides.forEach((name, value) -> {
            var field = definition.fields().get(name);
            if (field == null || !field.accepts(value)) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        });
        for (var range : definition.ranges()) {
            int lower = overrides.getOrDefault(range.lower(), definition.fields().get(range.lower()).defaultValue()).asInt();
            int upper = overrides.getOrDefault(range.upper(), definition.fields().get(range.upper()).defaultValue()).asInt();
            if (lower > upper) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        }
    }

    private static Active active(ActionPresetDefinition definition, State state) {
        var system = definition.definitionRef();
        if (state.active() == null) return new Active(Selection.SYSTEM_DEFAULT, system, null, true);
        var base = new DefinitionRef("action", system.id(), state.definitionVersion());
        return new Active(Selection.PERSONAL, base, state.active(), system.equals(base));
    }

    private static String id(ExecutionOwner owner, String entryId) {
        return CanonicalJson.key("action-configuration", owner.tenantId(), owner.workspaceId(), owner.subjectId(), entryId);
    }

    private static long version(String text, boolean initial) {
        if (text == null || !text.matches("0|[1-9][0-9]{0,18}")) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        long version = Long.parseLong(text);
        if (version == 0 && !initial) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        return version;
    }

    private <T> Mono<T> inScope(Session session, Scope scope, Function<ExecutionOwner, T> operation) {
        return Mono.fromCallable(() -> transactions.required(() -> session.inCurrentTransaction(scope, operation))).subscribeOn(scheduler);
    }
}
