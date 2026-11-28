package com.arte.ai.application.entry;

import com.arte.ai.api.entry.ActionConfigurations.*;
import com.arte.ai.api.entry.ActionMessageTemplate;
import com.arte.ai.api.entry.ActionPresetDefinition;
import com.arte.ai.api.entry.ActionTemplateTrial;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.validation.ContractChecks;
import com.arte.ai.serialization.CanonicalJson;
import com.arte.ai.spi.auth.ActionConfigurationAccess.Session;
import com.arte.ai.spi.persistence.ActionConfigurationStore;
import com.arte.ai.spi.persistence.ActionConfigurationStore.Command;
import com.arte.ai.spi.persistence.ActionConfigurationStore.History;
import com.arte.ai.spi.persistence.ActionConfigurationStore.State;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.JdbcTransactionRunner;
import com.arte.core.spi.platform.PublicTransactionRunner;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.arte.core.enums.ResultCodeEnum.*;

/**
 * 保存不可变修订，串行更新单一生效指向，并在同一事务内登记命令回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
public final class ActionConfigurationService {

    public interface SynchronousConfigurationStore {
        ActionConfigurationStore reactiveView();

        State lock(String id);
    }

    private static final int PAGE_SIZE = 20;

    private final TreeMap<String, ActionPresetDefinition> definitions = new TreeMap<>();
    private final ActionConfigurationStore store;
    private final PublicTransactionRunner transactions;
    private final SynchronousConfigurationStore legacyStore;
    private final JdbcTransactionRunner legacyTransactions;
    private final Scheduler legacyScheduler;

    public ActionConfigurationService(List<ActionPresetDefinition> published, ActionConfigurationStore store,
                                      PublicTransactionRunner transactions) {
        this(published, store, transactions, null, null, null);
    }

    public ActionConfigurationService(List<ActionPresetDefinition> published, SynchronousConfigurationStore store,
                                      JdbcTransactionRunner transactions, Scheduler scheduler) {
        this(published, store.reactiveView(), null, store, transactions, scheduler);
    }

    private ActionConfigurationService(List<ActionPresetDefinition> published, ActionConfigurationStore store,
                                       PublicTransactionRunner transactions, SynchronousConfigurationStore legacyStore,
                                       JdbcTransactionRunner legacyTransactions, Scheduler legacyScheduler) {
        for (var definition : published) {
            if (definitions.putIfAbsent(definition.definitionRef().id(), definition) != null)
                throw new IllegalArgumentException("Duplicate configurable action");
        }
        this.store = store;
        this.transactions = transactions;
        this.legacyStore = legacyStore;
        this.legacyTransactions = legacyTransactions;
        this.legacyScheduler = legacyScheduler;
    }

    boolean hasReactiveLock() {
        return transactions != null;
    }

    public Mono<Page<Summary>> list(Session session, Scope scope, String cursor, String keyword, VersionFilter versionFilter) {
        if (cursor != null) ContractChecks.id(cursor, "cursor");
        String query = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        return inScope(session, scope, owner -> Flux.fromIterable(
                        (cursor == null ? definitions : definitions.tailMap(cursor, false)).entrySet())
                .filter(item -> item.getKey().toLowerCase(Locale.ROOT).contains(query)
                        || item.getValue().title().toLowerCase(Locale.ROOT).contains(query))
                .concatMap(item -> store.state(id(owner, item.getKey())).map(state ->
                        new Summary(item.getKey(), item.getValue().title(), active(item.getValue(), state),
                                Long.toString(state.version()))), 1)
                .filter(summary -> matchesVersion(summary.active(), versionFilter))
                .take(PAGE_SIZE + 1L).collectList().map(matches -> {
                    if (matches.size() <= PAGE_SIZE) return new Page<>(matches, null);
                    var records = matches.subList(0, PAGE_SIZE);
                    return new Page<>(records, records.getLast().entryId());
                }));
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
            return store.state(id).flatMap(state -> store.history(id, entryId, before, PAGE_SIZE + 1).flatMap(history -> {
                var page = history.stream().limit(PAGE_SIZE).map(History::revision).toList();
                String next = history.size() > PAGE_SIZE ? Long.toString(history.get(PAGE_SIZE - 1).position()) : null;
                var active = active(definition, state);
                if (!active.available() || active.ref() == null) {
                    return Mono.just(new Detail(definition, Long.toString(state.version()), active, new Page<>(page, next),
                            null, definition.templateEditor()));
                }
                return Mono.justOrEmpty(page.stream().filter(revision -> active.ref().equals(revision.ref())).findFirst())
                        .switchIfEmpty(Mono.defer(() -> store.revision(id, entryId, active.ref())))
                        .singleOptional().map(revision -> new Detail(definition, Long.toString(state.version()), active, new Page<>(page, next),
                                revision.orElse(null), definition.templateEditor()));
            }));
        });
    }

    public Mono<ActionMessageTemplate.Validation> validateTemplate(Session session, Scope scope, String entryId,
                                                                    DefinitionRef base, Map<String, JsonNode> overrides,
                                                                    ActionMessageTemplate.Personal template) {
        return inScope(session, scope, owner -> {
            var definition = templateDefinition(entryId, base);
            return Mono.fromSupplier(() -> ActionTemplateRenderer.validate(definition.templateEditor(), template, values(definition, overrides)));
        });
    }

    private ActionPresetDefinition templateDefinition(String entryId, DefinitionRef base) {
        var definition = definition(entryId);
        if (definition.templateEditor() == null)
            throw new AdmissionException(AI_ACTION_NOT_FOUND);
        if (!definition.definitionRef().equals(base)) throw new AdmissionException(AI_VERSION_CONFLICT);
        return definition;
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
                Mono<RevisionRef> next = presetId == null ? Mono.fromSupplier(() -> new RevisionRef(UUID.randomUUID().toString(), "1"))
                        : store.latestRevision(id, presetId).switchIfEmpty(Mono.error(() -> new AdmissionException(AI_NOT_FOUND)))
                        .flatMap(latest -> {
                            var parent = command.fromPresetRevision() == null ? Long.toString(latest) : command.fromPresetRevision();
                            return store.revision(id, entryId, new RevisionRef(presetId, parent))
                                    .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_NOT_FOUND)))
                                    .map(base -> {
                                        if (base.messageTemplate() != null && command.templateMode() == null)
                                            throw new AdmissionException(AI_VERSION_CONFLICT);
                                        return new RevisionRef(presetId, Long.toString(Math.incrementExact(latest)));
                                    });
                        });
                return next.flatMap(ref -> {
                    if ((command.templateMode() == ActionMessageTemplate.Mode.OVERRIDE) != (command.messageTemplate() != null))
                        throw new AdmissionException(AI_INVALID_ACTION_INPUT);
                    if (command.templateMode() != null) {
                        templateDefinition(entryId, command.definitionRef());
                        ActionTemplateRenderer.require(ActionTemplateRenderer.validate(definition.templateEditor(), command.messageTemplate(),
                                values(definition, command.overrides())));
                    }
                    var revision = new Revision(ref, definition.definitionRef(), command.overrides(), command.messageTemplate());
                    var updated = new State(Math.incrementExact(state.version()), state.active(), state.definitionVersion(), state.enabled());
                    return store.append(id, updated.version(), revision).then(store.update(id, updated))
                            .thenReturn(new Receipt(key, Long.toString(updated.version()), active(definition, updated), revision));
                });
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
                Mono<Void> verify = ref == null ? Mono.empty()
                        : store.revision(id, entryId, ref).switchIfEmpty(Mono.error(() -> new AdmissionException(AI_NOT_FOUND)))
                        .doOnNext(revision -> {
                            if (!revision.definitionRef().equals(definition.definitionRef()))
                                throw new AdmissionException(AI_VERSION_CONFLICT);
                            if (revision.messageTemplate() != null) {
                                templateDefinition(entryId, revision.definitionRef());
                                ActionTemplateRenderer.require(ActionTemplateRenderer.validate(definition.templateEditor(),
                                        revision.messageTemplate(), values(definition, revision.overrides())));
                            }
                        }).then();
                var updated = new State(Math.incrementExact(state.version()), ref,
                        ref == null ? null : definition.definitionRef().version(), state.enabled());
                return verify.then(store.update(id, updated))
                        .thenReturn(new Receipt(key, Long.toString(updated.version()), active(definition, updated), null));
            });
        });
    }

    public Mono<Receipt> receipt(Session session, Scope scope, String entryId, String key) {
        ContractChecks.id(key, "operationKey");
        ContractChecks.id(entryId, "entryId");
        return inScope(session, scope, owner -> store.command(id(owner, entryId), key)
                .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_NOT_FOUND))).map(Command::receipt));
    }

    public Mono<Receipt> enable(Session session, Scope scope, String entryId, String key, Enable command) {
        long expected = version(command.expectedVersion(), true);
        return inScope(session, scope, owner -> {
            var definition = definition(entryId);
            return write(id(owner, entryId), key, "enable", command, expected, (id, state) -> {
                var updated = new State(Math.incrementExact(state.version()), state.active(), state.definitionVersion(), command.enabled());
                return store.update(id, updated)
                        .thenReturn(new Receipt(key, Long.toString(updated.version()), active(definition, updated), null));
            });
        });
    }

    public Mono<Void> requireEnabled(ExecutionOwner owner, String entryId) {
        return independentRead(() -> store.state(id(owner, entryId)).doOnNext(ActionConfigurationService::checkEnabled).then());
    }

    public void requireEnabledInCurrentTransaction(ExecutionOwner owner, String entryId) {
        legacyTransactions.requireWritable();
        checkEnabled(legacyStore.lock(id(owner, entryId)));
    }

    Mono<Void> requireEnabledInReactiveTransaction(ExecutionOwner owner, String entryId) {
        return store.lock(id(owner, entryId)).doOnNext(ActionConfigurationService::checkEnabled).then();
    }

    private static void checkEnabled(State state) {
        if (!state.enabled()) {
            throw new AdmissionException(AI_CAPABILITY_DISABLED);
        }
    }

    public record Effective(Active active, Map<String, JsonNode> values, ActionMessageTemplate.Editor editor,
                            ActionMessageTemplate.Personal messageTemplate) {
    }

    public Mono<Effective> effective(ExecutionOwner owner, String entryId, Map<String, JsonNode> overrides) {
        return independentRead(() -> {
            var definition = definition(entryId);
            String id = id(owner, entryId);
            return store.state(id).flatMap(state -> {
                var active = active(definition, state);
                if (!active.available()) throw new AdmissionException(AI_VERSION_CONFLICT);
                if (active.ref() == null)
                    return Mono.just(new Effective(active, values(definition, overrides), definition.templateEditor(), null));
                return store.revision(id, entryId, active.ref())
                        .filter(revision -> revision.definitionRef().equals(active.definitionRef()))
                        .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_VERSION_CONFLICT)))
                        .map(revision -> new Effective(active, values(definition, merged(revision.overrides(), overrides)),
                                definition.templateEditor(), revision.messageTemplate()));
            });
        });
    }

    Mono<Effective> trial(ExecutionOwner owner, String entryId, ActionTemplateTrial.Variant variant,
                          Map<String, JsonNode> contextOverrides) {
        return independentRead(() -> {
            if (variant == null || variant.kind() == null) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
            var definition = templateDefinition(entryId, variant.definitionRef());
            var ref = variant.revision();
            var active = new Active(ref == null ? Selection.SYSTEM_DEFAULT : Selection.PERSONAL, definition.definitionRef(), ref, true);
            return switch (variant.kind()) {
                case SYSTEM_DEFAULT -> {
                    if (ref != null || variant.messageTemplate() != null || variant.overrides() != null)
                        throw new AdmissionException(AI_INVALID_ACTION_INPUT);
                    yield Mono.just(new Effective(active, values(definition, contextOverrides), definition.templateEditor(), null));
                }
                case PERSONAL -> {
                    if (ref == null || variant.messageTemplate() != null || variant.overrides() != null)
                        throw new AdmissionException(AI_INVALID_ACTION_INPUT);
                    ContractChecks.id(ref.presetId(), "presetId");
                    version(ref.presetRevision(), false);
                    yield store.revision(id(owner, entryId), entryId, ref)
                            .switchIfEmpty(Mono.error(() -> new AdmissionException(AI_NOT_FOUND)))
                            .map(revision -> {
                                if (!revision.definitionRef().equals(variant.definitionRef()))
                                    throw new AdmissionException(AI_VERSION_CONFLICT);
                                return new Effective(active, values(definition, merged(revision.overrides(), contextOverrides)),
                                        definition.templateEditor(), revision.messageTemplate());
                            });
                }
                case DRAFT -> {
                    if (ref != null || variant.overrides() == null || variant.overrides().size() > 16)
                        throw new AdmissionException(AI_INVALID_ACTION_INPUT);
                    var template = variant.messageTemplate() == null ? null : variant.messageTemplate().normalized();
                    yield Mono.just(new Effective(active, values(definition, merged(variant.overrides(), contextOverrides)),
                            definition.templateEditor(), template));
                }
            };
        });
    }

    private static Map<String, JsonNode> merged(Map<String, JsonNode> base, Map<String, JsonNode> overrides) {
        var merged = new TreeMap<>(base);
        merged.putAll(overrides);
        return merged;
    }

    public void requireActiveInCurrentTransaction(ExecutionOwner owner, Active expected) {
        legacyTransactions.requireWritable();
        checkActive(legacyStore.lock(id(owner, expected.definitionRef().id())), expected);
    }

    Mono<Void> requireActiveInReactiveTransaction(ExecutionOwner owner, Active expected) {
        return store.lock(id(owner, expected.definitionRef().id())).doOnNext(state -> checkActive(state, expected)).then();
    }

    private void checkActive(State state, Active expected) {
        checkEnabled(state);
        if (!active(definition(expected.definitionRef().id()), state).equals(expected))
            throw new AdmissionException(AI_VERSION_CONFLICT);
    }

    private Mono<Receipt> write(String id, String key, String operation, Object intent, long expected,
                                BiFunction<String, State, Mono<Receipt>> work) {
        ContractChecks.id(key, "operationKey");
        String digest = CanonicalJson.digest(CanonicalJson.fields("operation", operation, "command", intent));
        return store.lock(id).flatMap(state -> store.command(id, key).map(previous -> {
            if (!previous.digest().equals(digest)) throw new AdmissionException(AI_IDEMPOTENCY_CONFLICT);
            return previous.receipt();
        }).switchIfEmpty(Mono.defer(() -> {
            if (state.version() != expected) throw new AdmissionException(AI_VERSION_CONFLICT);
            return work.apply(id, state).flatMap(receipt -> store.record(id, digest, receipt).thenReturn(receipt));
        })));
    }

    private ActionPresetDefinition definition(String entryId) {
        ContractChecks.id(entryId, "entryId");
        var definition = definitions.get(entryId);
        if (definition == null) throw new AdmissionException(AI_ACTION_NOT_FOUND);
        return definition;
    }

    private static Map<String, JsonNode> values(ActionPresetDefinition definition, Map<String, JsonNode> overrides) {
        validateOverrides(definition, overrides);
        var values = new TreeMap<String, JsonNode>();
        definition.fields().forEach((name, field) -> values.put(name, field.defaultValue()));
        values.putAll(overrides);
        return Map.copyOf(values);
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
        Boolean enabled = state.enabled() ? null : false;
        if (state.active() == null) return new Active(Selection.SYSTEM_DEFAULT, system, null, true, enabled);
        var base = new DefinitionRef("action", system.id(), state.definitionVersion());
        return new Active(Selection.PERSONAL, base, state.active(), system.equals(base), enabled);
    }

    private static String id(ExecutionOwner owner, String entryId) {
        return CanonicalJson.key("action-configuration", owner.tenantId(), owner.workspaceId(), owner.subjectId(), entryId);
    }

    private static long version(String text, boolean initial) {
        if (text == null || !text.matches("0|[1-9][0-9]{0,18}")) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        long version;
        try {
            version = Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        }
        if (version == 0 && !initial) throw new AdmissionException(AI_INVALID_ACTION_INPUT);
        return version;
    }

    private <T> Mono<T> inScope(Session session, Scope scope, Function<ExecutionOwner, Mono<T>> operation) {
        if (transactions != null)
            return transactions.required(() -> session.requireInReactiveTransaction(scope).flatMap(operation));
        return Mono.fromCallable(() -> legacyTransactions.required(() ->
                session.inCurrentTransaction(scope, owner -> operation.apply(owner).block()))).subscribeOn(legacyScheduler);
    }

    private <T> Mono<T> independentRead(java.util.function.Supplier<Mono<T>> operation) {
        var result = Mono.defer(operation);
        return transactions == null ? result.subscribeOn(legacyScheduler) : result;
    }
}
