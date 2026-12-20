package com.arte.app.platform.ai;

import com.arte.ai.application.control.BudgetAccountQueryService;
import com.arte.ai.application.model.ModelPublicationRules;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.budget.BudgetCommands.Account;
import com.arte.ai.pojo.control.ControlConfiguration.Budget;
import com.arte.ai.pojo.control.ControlConfiguration.Rate;
import com.arte.ai.pojo.model.ModelSelection;
import com.arte.ai.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.ai.AiControlData.*;
import com.arte.app.platform.ai.R2dbcWorkspaceAiConfigurationStore.ConfigurationState;
import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.app.service.platform.PlatformUtcTimes;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.ResourceOwnershipTypeEnum;
import com.arte.core.enums.access.ResourceVisibilityEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceOwnership;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.workspace.PolicyRules;
import com.arte.core.pojo.workspace.Workspace;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.ContentDigests;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.arte.core.constant.platform.PlatformActions.*;

/**
 * 使用 R2DBC 管理并核验租户、工作区的 AI 治理配置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 00:54 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcWorkspaceAiGovernance {
    private static final String UPDATE_RULES = "workspace:ai:rules:update";
    private static final String APPROVE_CAPS = "tenant:ai-budget:approve";
    private static final String RULES_SCHEMA = "workspace:ai:rules:v1";
    private static final String CAPS_SCHEMA = "tenant:ai:budget-caps:v1";
    private static final String VIEW_SCHEMA = "workspace:ai:view:v2";

    private final DatabaseClient database;
    private final R2dbcWorkspaceAiConfigurationStore settings;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcCurrentOperations operations;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final R2dbcResourceAcl acl;
    private final ObjectProvider<R2dbcModelAclOperations> models;
    private final boolean publicationEnabled;
    private final PlatformJson json;
    private final ExecutionRecordCodec codec;
    private final AiProperties infrastructure;
    private final Clock clock;
    private final byte[] cursorSecret = new byte[32];

    public R2dbcWorkspaceAiGovernance(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock,
                                      R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox, PlatformIdGenerator ids,
                                      ExecutionRecordCodec codec, AiProperties infrastructure,
                                      ObjectProvider<R2dbcModelAclOperations> models,
                                      @Value("${arte.ai.enabled:false}") boolean publicationEnabled) {
        this.database = database;
        this.settings = new R2dbcWorkspaceAiConfigurationStore(database, json);
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.operations = new R2dbcCurrentOperations(database);
        this.json = json;
        this.clock = clock;
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.models = models;
        this.publicationEnabled = publicationEnabled;
        this.codec = codec;
        this.infrastructure = infrastructure;
        new SecureRandom().nextBytes(cursorSecret);
    }

    public Mono<PolicyConnectionOptions> policyConnectionOptions(Authentication auth, String tenantId, Scope scope) {
        if (scope != null && !tenantId.equals(scope.tenantId())) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                currentCeiling(actor.actor().principal(), tenantId, scope).flatMap(ceiling -> {
                    return R2dbcTenantAiCatalog.current(database, json, tenantId)
                            .flatMap(current -> connectionOptions(tenantId, scope, ceiling,
                                    scope == null ? current.state().catalog() : current.state().forWorkspace(scope.workspaceId()), scope == null))
                            .switchIfEmpty(Mono.defer(() -> connectionOptions(tenantId, scope, ceiling, Catalog.empty(), scope == null)));
                })));
    }

    private Mono<PolicyConnectionOptions> connectionOptions(String tenantId, Scope scope, PolicyRules ceiling,
                                                             Catalog catalog, boolean manageCatalog) {
        return R2dbcModelDispatchEligibility.egress(database, json, false).map(egress ->
                WorkspaceAiGovernanceRules.connectionOptions(tenantId, scope, ceiling, catalog,
                        egress.origins().stream().map(URI::create).toList(), manageCatalog));
    }

    public Mono<BudgetRulesView> budgetRules(Authentication auth, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspacePolicy(actor.actor().principal(), scope).flatMap(workspace ->
                        operations.permitted(actor.accountName(), R2dbcAiConfigurationService.CATALOG_OPERATIONS)
                                .flatMap(canRaise -> budgetRulesView(scope, workspace, canRaise)))));
    }

    public Mono<TenantBudgetCapsView> tenantBudgetCaps(Authentication auth, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireTenantBudgetApproval(actor.actor().principal(), scope)
                        .then(tenantBudgetCatalog(scope)).flatMap(catalog -> settings.tenantCaps(scope)
                                .map(caps -> new TenantBudgetCapsView(caps, WorkspaceAiGovernanceRules.rateValues(json, catalog, caps))))));
    }

    public Mono<CommandReceipt<TenantBudgetCapsView>> updateTenantBudgetCaps(Authentication auth, CommandMeta meta, Scope scope,
                                                                            long expected, List<BudgetPreset> rules) {
        var proposed = new BudgetRules(scope, rules, Math.incrementExact(expected));
        String digest = DefaultCommandExecutor.digest(List.of(json.write(proposed)));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor -> {
            var principal = actor.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    APPROVE_CAPS, meta.operationKey());
            return requireTenantBudgetApproval(principal, scope).then(receipts.findCurrent(identity)).flatMap(stored -> {
                if (!digest.equals(stored.requestDigest())) {
                    return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                }
                var saved = stored.receipt();
                if (!CAPS_SCHEMA.equals(stored.resultSchema()) || saved.status() != CommandStatusEnum.APPLIED
                        || !(saved.value() instanceof TenantBudgetCapsView view) || !scope.equals(view.approval().scope())
                        || view.approval().version() != saved.resultVersion()) {
                    return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                }
                return Mono.just(new CommandReceipt<>(saved.operationId(), saved.status(), CommandDeliveryEnum.REPLAYED, view,
                        saved.resultVersion(), saved.acceptedAt(), saved.completedAt()));
            }).switchIfEmpty(Mono.defer(() -> saveTenantBudgetCaps(identity, digest, proposed, expected)));
        }));
    }

    private Mono<Void> requireTenantBudgetApproval(Principal principal, Scope scope) {
        return workspaces.currentTenantSnapshot(principal, scope.tenantId())
                .doOnNext(snapshot -> requirePolicy(DefaultRolePermissions.tenant(TENANT_AI_BUDGET_APPROVE, snapshot)))
                .then(scopeSql(scope, """
                        SELECT state FROM arte_platform_workspace WHERE tenant_id = :tenant AND id = :workspace FOR UPDATE
                        """).mapValue(Integer.class).one())
                .filter(state -> state == 0).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND))).then();
    }

    private Mono<Catalog> tenantBudgetCatalog(Scope scope) {
        return R2dbcTenantAiCatalog.current(database, json, scope.tenantId())
                .map(view -> view.state().forWorkspace(scope.workspaceId())).defaultIfEmpty(Catalog.empty());
    }

    private Mono<CommandReceipt<TenantBudgetCapsView>> saveTenantBudgetCaps(CommandIdentity identity, String digest,
                                                                            BudgetRules proposed, long expected) {
        var scope = proposed.scope();
        return configurationState(scope).flatMap(state -> settings.tenantCaps(scope)
                .flatMap(current -> validateTenantCaps(current, proposed, expected))
                .flatMap(catalog -> {
                    var operation = ids.nextId();
                    var accepted = PlatformTimes.businessNow(clock);
                    var view = new TenantBudgetCapsView(proposed, WorkspaceAiGovernanceRules.rateValues(json, catalog, proposed));
                    return settings.writeTenantCaps(proposed, expected)
                            .then(state.rules() == null ? Mono.empty()
                                    : adjustExistingAccounts(scope, R2dbcWorkspaceAiConfigurationStore.boundedRules(state.rules(), proposed).rules(), proposed))
                            .then(Mono.defer(() -> acl.appendChange(identity, identity.commandType(), operation, accepted,
                                    proposed.version(), ids, outbox, Map.of("operationId", operation))))
                            .then(Mono.defer(() -> acl.saveApplied(receipts, identity, CAPS_SCHEMA, digest, operation, accepted, view, proposed.version())));
                }));
    }

    private Mono<Catalog> validateTenantCaps(BudgetRules current, BudgetRules proposed, long expected) {
        if (!current.scope().equals(proposed.scope())) return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        if (current.version() != expected) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        if (current.rules().stream().filter(rule -> !TenantAiCatalog.tenantReference(rule.rate()))
                .anyMatch(rule -> proposed.rules().stream().noneMatch(next -> next.rate().equals(rule.rate())))) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return tenantBudgetCatalog(proposed.scope()).doOnNext(catalog ->
                AiCatalogRules.validateCatalog(catalog, new Preset(false, List.of(), proposed.rules()), infrastructure));
    }

    public Mono<WorkspaceView> configuration(Authentication auth, Scope scope) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspace(actor.actor().principal(), scope, WORKSPACE_READ).flatMap(snapshot ->
                        configurationState(scope).flatMap(state -> R2dbcModelDispatchControl.currentCatalog(database, json)
                                .flatMap(current -> modelCandidates(snapshot, state.configuration())
                                        .map(candidates -> configurationView(snapshot, snapshot.workspace().version(), state.configuration(),
                                                current.getT1(), current.getT2(), candidates)))))));
    }

    public Mono<CommandReceipt<WorkspaceView>> prepareConfiguration(Authentication auth, CommandMeta meta, Scope scope,
                                                                    long expectedWorkspaceVersion, long expectedTemplateVersion) {
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expectedWorkspaceVersion), Long.toString(expectedTemplateVersion)));
        return changeConfiguration(auth, meta, scope, "workspace:ai:prepare", digest, (identity, snapshot) ->
                configurationState(scope).flatMap(state -> R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current -> {
                    long revision = current.getT1();
                    if (state.configuration() != null || snapshot.workspace().version() != expectedWorkspaceVersion
                            || revision == 0 || revision != expectedTemplateVersion) {
                        return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                    }
                    var catalog = current.getT2();
                    var configuration = new WorkspaceConfiguration(scope, catalog.defaults().enabled(), List.of(), revision, 0);
                    var rules = new BudgetRules(scope, defaultToolCaps(catalog), 0);
                    Mono<Void> persist = settings.insert(scope, configuration, rules);
                    return modelCandidates(snapshot, configuration).flatMap(candidates ->
                            saveConfiguration(identity, digest, snapshot, configuration, revision, catalog, candidates, persist,
                                    "workspace:ai:prepared", Map.of("templateVersion", Long.toString(revision))));
                })));
    }

    public Mono<CommandReceipt<WorkspaceView>> updateConfiguration(Authentication auth, CommandMeta meta, Scope scope,
                                                                   long expectedWorkspaceVersion, long expectedVersion,
                                                                   boolean enabled, List<ModelSelection> selections) {
        var proposed = new WorkspaceConfiguration(scope, enabled, selections, 1, 0);
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expectedWorkspaceVersion), Long.toString(expectedVersion), json.write(proposed)));
        return changeConfiguration(auth, meta, scope, "workspace:ai:update", digest, (identity, snapshot) ->
                configurationState(scope).flatMap(state -> {
                    var old = state.configuration();
                    if (old == null) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    if (old.version() != expectedVersion || snapshot.workspace().version() != expectedWorkspaceVersion) {
                        return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                    }
                    var configuration = new WorkspaceConfiguration(scope, enabled, proposed.models(), old.templateVersion(), Math.incrementExact(old.version()));
                    return R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current ->
                            modelCandidates(snapshot, configuration).flatMap(candidates -> {
                                var available = candidates.stream()
                                        .filter(model -> !model.versionDisabled() || (!enabled || old.enabled())
                                                && old.models().contains(new ModelSelection(model.resourceId(), model.binding())))
                                        .map(model -> new ModelSelection(model.resourceId(), model.binding())).collect(Collectors.toSet());
                                if (!available.containsAll(configuration.models())) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                                Mono<Void> persist = settings.update(scope, configuration, expectedVersion);
                                return saveConfiguration(identity, digest, snapshot, configuration, current.getT1(), current.getT2(),
                                        candidates, persist, "workspace:ai:updated", Map.of());
                            }));
                }));
    }

    private Mono<CommandReceipt<WorkspaceView>> changeConfiguration(Authentication auth, CommandMeta meta, Scope scope, String action, String digest,
            BiFunction<CommandIdentity, WorkspaceSnapshot, Mono<CommandReceipt<WorkspaceView>>> change) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspacePolicy(actor.actor().principal(), scope).flatMap(snapshot -> {
                    var identity = new CommandIdentity(actor.actor().principal().subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                            action, meta.operationKey());
                    return receipts.findCurrent(identity).flatMap(stored -> {
                        if (!digest.equals(stored.requestDigest())) {
                            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                        }
                        var receipt = stored.receipt();
                        if (!VIEW_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                                || !(receipt.value() instanceof WorkspaceView saved) || saved.configuration() == null
                                || !scope.equals(saved.configuration().scope()) || saved.configuration().version() != receipt.resultVersion()) {
                            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                        }
                        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                                saved, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
                    }).switchIfEmpty(Mono.defer(() -> change.apply(identity, snapshot)));
                })));
    }

    private Mono<CommandReceipt<WorkspaceView>> saveConfiguration(CommandIdentity identity, String digest, WorkspaceSnapshot snapshot,
            WorkspaceConfiguration configuration, long revision, Catalog catalog, List<Model> candidates,
            Mono<Void> persist, String event, Map<String, String> attributes) {
        var old = snapshot.workspace();
        String operation = ids.nextId();
        var accepted = PlatformTimes.businessNow(clock);
        var metadata = new java.util.HashMap<>(attributes);
        metadata.put("workspaceEpoch", Long.toString(Math.incrementExact(old.authEpoch())));
        metadata.put("operationId", operation);
        var view = configurationView(snapshot, Math.incrementExact(old.version()), configuration, revision, catalog, candidates);
        return persist.then(advanceWorkspace(old))
                .then(Mono.defer(() -> acl.appendChange(identity, event, operation, PlatformTimes.businessNow(clock),
                        configuration.version(), ids, outbox, metadata)))
                .then(Mono.defer(() -> acl.saveApplied(receipts, identity, VIEW_SCHEMA, digest, operation, accepted, view, configuration.version())));
    }

    public Mono<ModelOptions> modelOptions(Authentication auth, Scope scope, String cursor) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspace(actor.actor().principal(), scope, WORKSPACE_READ).flatMap(snapshot ->
                        configurationState(scope).flatMap(state -> R2dbcModelDispatchControl.currentCatalog(database, json)
                                .flatMap(current -> modelCandidates(snapshot, state.configuration()).map(values -> {
                                    String subject = actor.actor().principal().subjectId();
                                    long revision = current.getT1();
                                    int offset = WorkspaceAiGovernanceRules.optionsOffset(json, cursorSecret, subject, scope, "models", revision, values, cursor);
                                    int end = Math.min(offset + 100, values.size());
                                    String next = end < values.size()
                                            ? WorkspaceAiGovernanceRules.optionsCursor(json, cursorSecret, subject, scope, "models", revision, values, end)
                                            : null;
                                    return new ModelOptions(values.subList(offset, end), next);
                                }))))));
    }

    private static WorkspaceView configurationView(WorkspaceSnapshot snapshot, long workspaceVersion, WorkspaceConfiguration configuration,
                                                    long revision, Catalog catalog, List<Model> candidates) {
        boolean canManage = DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED;
        Preset defaults = revision == 0 ? null : new Preset(catalog.defaults().enabled(), List.of(), defaultToolCaps(catalog));
        return new WorkspaceView("DATABASE", configuration, workspaceVersion, canManage, revision == 0, revision,
                candidates, defaults, List.of());
    }

    private static List<BudgetPreset> defaultToolCaps(Catalog catalog) {
        var toolRates = catalog.rates().stream().filter(rate -> rate.toolPerCall() != null)
                .map(Rate::definition).collect(Collectors.toSet());
        return catalog.defaults().budgets().stream().filter(cap -> toolRates.contains(cap.rate())).toList();
    }

    private Mono<List<Model>> modelCandidates(WorkspaceSnapshot snapshot, WorkspaceConfiguration configuration) {
        if (!publicationEnabled) return Mono.just(List.of());
        var operations = models.getIfAvailable();
        if (operations == null) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        var scope = snapshot.workspace().scope();
        List<ModelSelection> selections = configuration == null ? List.of() : configuration.models();
        return operations.scopePublications(scope).flatMapMany(releases -> {
            if (releases.size() > 256) return Flux.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
            return Flux.fromIterable(releases);
        }).concatMap(release -> R2dbcModelAclOperations.currentModel(database, json, release.resource())
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .filter(model -> scope.workspaceId().equals(model.ownership().workspaceId()))
                .flatMap(model -> acl.allows(model.descriptor(), snapshot, List.of(MODEL_READ)).filter(Boolean::booleanValue)
                        .flatMap(allowed -> operations.lockedPublicationVersion(release).flatMap(version -> {
                            var candidate = WorkspaceAiGovernanceRules.modelCandidate(model, release, ModelPublicationRules.requireVersion(release, version),
                                    snapshot.tenant().policy().rules(), snapshot.policy().rules(), selections);
                            return R2dbcTenantAiCatalog.forRelease(database, json, scope, release.planRef()).map(ignored -> candidate)
                                    .defaultIfEmpty(blocked(candidate, "PLAN_WORKSPACE_REVOKED"));
                        }))), 1)
                .filter(model -> !model.versionDisabled() || model.enabled())
                .sort(Comparator.comparing(Model::resourceId).thenComparing(model -> model.binding().version())).collectList().map(List::copyOf);
    }

    private static Model blocked(Model model, String reason) {
        return new Model(model.resourceId(), model.binding(), model.name(), model.kind(), model.connection(), model.rate(),
                model.enabled(), List.of(reason), true);
    }

    private Mono<BudgetRulesView> budgetRulesView(Scope scope, WorkspaceSnapshot workspace, boolean canRaise) {
        return configurationState(scope).flatMap(state -> R2dbcModelDispatchControl.currentCatalog(database, json)
                .flatMap(current -> templateCaps(state.configuration()).flatMap(template -> settings.tenantCaps(scope).map(tenantCaps ->
                        new BudgetRulesView(scope, state.rules(), workspace.workspace().version(), true, canRaise,
                                combinedCaps(template, current.getT2(), state.rules(), tenantCaps))))));
    }

    public Mono<CommandReceipt<BudgetRulesView>> updateRules(Authentication auth, CommandMeta meta, Scope scope,
                                                            long expectedWorkspaceVersion, long expectedRuleVersion, List<BudgetPreset> rules) {
        return updateRules(auth, meta, scope, expectedWorkspaceVersion, expectedRuleVersion, rules, null);
    }

    public Mono<CommandReceipt<BudgetRulesView>> updateRules(Authentication auth, CommandMeta meta, Scope scope,
                                                            long expectedWorkspaceVersion, long expectedRuleVersion,
                                                            List<BudgetPreset> rules, BudgetRules proposedCaps) {
        var proposed = new BudgetRules(scope, rules, Math.incrementExact(expectedRuleVersion));
        var parameters = new ArrayList<>(List.of(Long.toString(expectedWorkspaceVersion), Long.toString(expectedRuleVersion), json.write(proposed)));
        if (proposedCaps != null) parameters.add(json.write(proposedCaps));
        String digest = DefaultCommandExecutor.digest(parameters);
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspacePolicy(actor.actor().principal(), scope).flatMap(workspace ->
                        (proposedCaps == null ? Mono.<Void>empty() : requireTenantBudgetApproval(actor.actor().principal(), scope))
                                .then(operations.permitted(actor.accountName(), R2dbcAiConfigurationService.CATALOG_OPERATIONS)).flatMap(canRaise -> {
                            var identity = new CommandIdentity(actor.actor().principal().subjectId(),
                                    new CommandScope(scope.tenantId(), scope.workspaceId()), UPDATE_RULES, meta.operationKey());
                            return receipts.findCurrent(identity).flatMap(stored -> {
                                if (!digest.equals(stored.requestDigest())) {
                                    return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                                }
                                var receipt = stored.receipt();
                                if (!RULES_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                                        || !(receipt.value() instanceof BudgetRulesView saved) || !scope.equals(saved.scope())
                                        || saved.configuration() == null || !scope.equals(saved.configuration().scope())
                                        || saved.configuration().version() != receipt.resultVersion()
                                        || !Objects.equals(proposedCaps, saved.tenantApproval())) {
                                    return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                                }
                                if (saved.canRaiseBudget() && !canRaise) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                                return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                                        saved, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
                            }).switchIfEmpty(Mono.defer(() -> applyRules(identity, digest, workspace, canRaise, proposed,
                                    expectedWorkspaceVersion, expectedRuleVersion, proposedCaps)));
                        }))));
    }

    private Mono<CommandReceipt<BudgetRulesView>> applyRules(CommandIdentity identity, String digest, WorkspaceSnapshot snapshot,
                                                           boolean canRaise, BudgetRules proposed, long expectedWorkspaceVersion,
                                                           long expectedRuleVersion, BudgetRules proposedCaps) {
        Scope scope = proposed.scope();
        return configurationState(scope).flatMap(state -> {
            if (state.rules() == null) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
            if (state.rules().version() != expectedRuleVersion || snapshot.workspace().version() != expectedWorkspaceVersion) {
                return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
            }
            return R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current ->
                    workspaceBudgetCatalog(scope, current.getT2(), state.rules()).flatMap(catalog ->
                            templateCaps(state.configuration()).flatMap(template -> settings.tenantCaps(scope)
                                    .flatMap(currentCaps -> proposedCaps == null ? Mono.just(currentCaps)
                                            : validateTenantCaps(currentCaps, proposedCaps, proposedCaps.version() - 1).thenReturn(proposedCaps))
                                    .flatMap(tenantCaps -> {
                                AiCatalogRules.validateCatalog(catalog, new Preset(false, List.of(), proposed.rules()), infrastructure);
                                var caps = combinedCaps(template, catalog, state.rules(), tenantCaps);
                                boolean exceedsCap = proposed.rules().stream().filter(rule -> !canRaise || TenantAiCatalog.tenantReference(rule.rate())
                                                || tenantCaps.rules().stream().anyMatch(cap -> cap.rate().equals(rule.rate())))
                                        .anyMatch(rule -> rule.limit().amount().compareTo(caps.stream()
                                                .filter(cap -> cap.rate().equals(rule.rate())).map(cap -> cap.limit().amount())
                                                .findFirst().orElse(BigDecimal.ZERO)) > 0);
                                if (exceedsCap) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                                return saveRules(identity, digest, snapshot, canRaise, proposed, expectedRuleVersion, catalog, template,
                                        tenantCaps, proposedCaps != null);
                            }))));
        });
    }

    private Mono<Catalog> workspaceBudgetCatalog(Scope scope, Catalog legacy, BudgetRules existing) {
        return tenantBudgetCatalog(scope).map(tenant -> {
            var formerRates = existing == null ? java.util.Set.<com.arte.core.pojo.reference.DefinitionRef>of()
                    : existing.rules().stream().map(BudgetPreset::rate).collect(Collectors.toSet());
            var rates = new ArrayList<>(legacy.rates().stream().filter(rate -> rate.toolPerCall() != null
                    || formerRates.contains(rate.definition())).toList());
            tenant.rates().stream().filter(rate -> rates.stream().noneMatch(prior -> prior.definition().equals(rate.definition())))
                    .forEach(rates::add);
            return new Catalog(List.of(), List.of(), List.of(), rates, List.of(), List.of(), legacy.defaults(), java.util.Set.of(), List.of());
        });
    }

    private static List<BudgetPreset> combinedCaps(List<BudgetPreset> template, Catalog legacy, BudgetRules rules, BudgetRules tenantCaps) {
        var caps = new ArrayList<>(WorkspaceAiGovernanceRules.approvedCaps(template, legacy.defaults().budgets(), rules)
                .stream().filter(cap -> !TenantAiCatalog.tenantReference(cap.rate())
                        && tenantCaps.rules().stream().noneMatch(approved -> approved.rate().equals(cap.rate()))).toList());
        caps.addAll(tenantCaps.rules());
        return List.copyOf(caps);
    }

    private Mono<CommandReceipt<BudgetRulesView>> saveRules(CommandIdentity identity, String digest, WorkspaceSnapshot snapshot, boolean canRaise,
                                                          BudgetRules proposed, long expectedRuleVersion, Catalog catalog, List<BudgetPreset> template,
                                                          BudgetRules tenantCaps, boolean updateApproval) {
        var old = snapshot.workspace();
        var scope = old.scope();
        long workspaceVersion = Math.incrementExact(old.version());
        long epoch = Math.incrementExact(old.authEpoch());
        String operation = ids.nextId();
        var accepted = PlatformTimes.businessNow(clock);
        Mono<Void> writeApproval = updateApproval ? settings.writeTenantCaps(tenantCaps, tenantCaps.version() - 1) : Mono.empty();
        Mono<Void> approvalEvent = updateApproval ? acl.appendChange(new CommandIdentity(identity.actorSubjectId(), identity.scope(),
                        APPROVE_CAPS, identity.operationKey()), APPROVE_CAPS, operation, accepted,
                tenantCaps.version(), ids, outbox, Map.of("operationId", operation)) : Mono.empty();
        return writeApproval.then(settings.updateRules(scope, proposed, expectedRuleVersion))
                .then(adjustExistingAccounts(scope, R2dbcWorkspaceAiConfigurationStore.boundedRules(proposed, tenantCaps).rules(), tenantCaps))
                .then(advanceWorkspace(old))
                .then(approvalEvent)
                .then(Mono.defer(() -> acl.appendChange(identity, "workspace:ai:rules:updated", operation, PlatformTimes.businessNow(clock),
                        proposed.version(), ids, outbox, Map.of("workspaceEpoch", Long.toString(epoch), "operationId", operation))))
                .then(Mono.defer(() -> acl.saveApplied(receipts, identity, RULES_SCHEMA, digest, operation, accepted,
                        new BudgetRulesView(scope, proposed, workspaceVersion, true, canRaise,
                                combinedCaps(template, catalog, proposed, tenantCaps), updateApproval ? tenantCaps : null), proposed.version())));
    }

    private Mono<Void> advanceWorkspace(Workspace old) {
        return writeOne(scopeSql(old.scope(), """
                UPDATE arte_platform_workspace SET version = version + 1, auth_epoch = auth_epoch + 1, updated_at = :time
                WHERE tenant_id = :tenant AND id = :workspace AND version = :expected
                """).bind("expected", old.version()).bind("time", PlatformUtcTimes.encode(PlatformTimes.notBefore(clock, old.updatedAt()))));
    }

    private Mono<Void> adjustExistingAccounts(Scope scope, List<BudgetPreset> rules, BudgetRules caps) {
        var byRate = rules.stream().collect(Collectors.toMap(BudgetPreset::rate, Function.identity()));
        var explicitCaps = caps.rules().stream().map(BudgetPreset::rate).collect(Collectors.toSet());
        return scopeSql(scope, """
                SELECT budget_ref, subject_id, payload, version FROM arte_ai_budget_definition
                WHERE tenant_id = :tenant AND workspace_id = :workspace ORDER BY budget_ref FOR UPDATE
                """).map((row, metadata) -> {
            var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), row.get("subject_id", String.class));
            var definition = json.read(row.get("payload", String.class), Budget.class);
            if (!definition.owner().equals(owner) || !definition.budgetRef().equals(row.get("budget_ref", String.class))) {
                throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            }
            return reactor.util.function.Tuples.of(definition, row.get("version", Long.class));
        }).all().collectList().flatMapMany(rows -> Flux.fromIterable(rows).concatMap(row -> {
            var definition = row.getT1();
            var rule = byRate.get(definition.rate());
            if (rule == null && (TenantAiCatalog.tenantReference(definition.rate()) || explicitCaps.contains(definition.rate()))) {
                rule = new BudgetPreset(definition.rate(),
                        new com.arte.ai.pojo.budget.Money(BigDecimal.ZERO, definition.limit().currency()));
            }
            return rule == null ? Mono.empty() : adjustAccount(definition, row.getT2(), rule);
        }, 1)).then();
    }

    private Mono<Void> adjustAccount(Budget definition, long version, BudgetPreset rule) {
        var owner = definition.owner();
        String key = ContentDigests.key(definition.budgetRef());
        String ownerKey = ContentDigests.key(owner.tenantId(), owner.workspaceId(), owner.subjectId());
        return database.sql("SELECT workspace_snapshot FROM arte_ai_account WHERE id_key = :id AND owner_key = :owner FOR UPDATE")
                .bind("id", key).bind("owner", ownerKey).mapValue(String.class).one()
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .map(payload -> codec.decode(payload, Account.class)).flatMap(account -> {
                    if (!owner.equals(account.owner()) || !definition.budgetRef().equals(account.budgetRef())
                            || !definition.rate().equals(account.rateVersion()) || !definition.limit().equals(account.limit())) {
                        return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    }
                    if (account.limit().equals(rule.limit())) return registerAccount(account);
                    if (!account.limit().currency().equals(rule.limit().currency())) throw new IllegalArgumentException("Budget currency is immutable");
                    var updated = new Account(account.budgetRef(), owner, rule.limit(), account.held(), account.charged(),
                            account.rateVersion(), Math.incrementExact(account.version()));
                    var nextDefinition = new Budget(definition.budgetRef(), owner, rule.limit(), definition.rate());
                    return writeOne(database.sql("""
                                    UPDATE arte_ai_budget_definition SET payload = :payload, version = :version
                                    WHERE budget_ref = :id AND version = :expected
                                    """).bind("payload", json.write(nextDefinition)).bind("version", Math.incrementExact(version))
                                    .bind("id", definition.budgetRef()).bind("expected", version))
                            .then(writeOne(database.sql("UPDATE arte_ai_account SET workspace_snapshot = :payload WHERE id_key = :id AND owner_key = :owner")
                                    .bind("payload", codec.encode(updated)).bind("id", key).bind("owner", ownerKey)))
                            .then(Mono.defer(() -> registerAccount(updated)));
                });
    }

    Mono<Void> registerAccount(Account account) {
        var ref = BudgetAccountQueryService.accountRef(account);
        var owner = account.owner();
        var ownership = new ResourceOwnership(ResourceOwnershipTypeEnum.WORKSPACE, owner.tenantId(), owner.workspaceId());
        var descriptor = new ResourceDescriptor(ref, ownership, "ACTIVE", 0, owner.subjectId());
        return acl.currentAccess(descriptor).switchIfEmpty(Mono.defer(() -> {
            var root = new ResourceAccess(ref, ownership, ResourceVisibilityEnum.EXPLICIT, 0);
            return writeOne(database.sql("""
                            INSERT INTO arte_platform_resource_access (resource_key, tenant_id, workspace_id, resource_type, resource_id, payload, acl_version)
                            VALUES (:key, :tenant, :workspace, :type, :resource, :payload, 0)
                            """).bind("key", PlatformJson.resourceKey(ref)).bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId())
                    .bind("type", ref.type().value()).bind("resource", ref.resourceId()).bind("payload", json.write(root))).thenReturn(root);
        })).then();
    }

    private DatabaseClient.GenericExecuteSpec scopeSql(Scope scope, String sql) {
        return database.sql(sql).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId());
    }

    static Mono<Void> writeOne(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))).then();
    }

    public Mono<BudgetRateOptions> rateOptions(Authentication auth, Scope scope, String cursor) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireWorkspacePolicy(actor.actor().principal(), scope).flatMap(workspace -> configurationState(scope)
                        .flatMap(state -> R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current ->
                                workspaceBudgetCatalog(scope, current.getT2(), state.rules()).map(catalog -> {
                            String subject = actor.actor().principal().subjectId();
                            long revision = current.getT1();
                            var values = WorkspaceAiGovernanceRules.rateValues(json, catalog, state.rules());
                            int offset = WorkspaceAiGovernanceRules.optionsOffset(json, cursorSecret, subject, scope, "rates", revision, values, cursor);
                            int end = Math.min(offset + 100, values.size());
                            String next = end < values.size()
                                    ? WorkspaceAiGovernanceRules.optionsCursor(json, cursorSecret, subject, scope, "rates", revision, values, end)
                                    : null;
                            return new BudgetRateOptions(values.subList(offset, end), next, scope, workspace.workspace().version(),
                                    state.rules() == null ? null : state.rules().version(), revision);
                        }))))));
    }

    private Mono<List<BudgetPreset>> templateCaps(WorkspaceConfiguration configuration) {
        if (configuration == null) return Mono.just(List.of());
        return database.sql("SELECT payload FROM arte_ai_control_revision WHERE version = :version")
                .bind("version", configuration.templateVersion()).mapValue(String.class).one()
                .map(payload -> json.read(payload, Catalog.class).defaults().budgets())
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
    }

    Mono<ConfigurationState> configurationState(Scope scope) {
        return configurationState(scope, true);
    }

    Mono<ConfigurationState> configurationState(Scope scope, boolean lock) {
        return settings.read(scope, lock);
    }

    Mono<ConfigurationState> completeLockedConfiguration(WorkspaceConfiguration configuration) {
        return settings.completeLockedConfiguration(configuration).flatMap(this::withEffectiveRules);
    }

    Mono<ConfigurationState> withEffectiveRules(ConfigurationState state) {
        return withEffectiveRules(state, true);
    }

    Mono<ConfigurationState> withEffectiveRules(ConfigurationState state, boolean lock) {
        return state.rules() == null ? Mono.just(state)
                : settings.effectiveRules(state.rules(), lock).map(rules -> new ConfigurationState(state.configuration(), rules));
    }

    private Mono<PolicyRules> currentCeiling(Principal principal, String tenantId, Scope scope) {
        if (scope == null) {
            return workspaces.currentTenantSnapshot(principal, tenantId).map(snapshot -> {
                requirePolicy(DefaultRolePermissions.tenant(TENANT_POLICY_WRITE, snapshot));
                return snapshot.policy().rules();
            });
        }
        return requireWorkspacePolicy(principal, scope).map(snapshot -> snapshot.tenant().policy().rules());
    }

    private Mono<WorkspaceSnapshot> requireWorkspacePolicy(Principal principal, Scope scope) {
        return requireWorkspace(principal, scope, WORKSPACE_POLICY_WRITE);
    }

    private Mono<WorkspaceSnapshot> requireWorkspace(Principal principal, Scope scope, Action action) {
        return workspaces.currentSnapshot(principal, scope).doOnNext(snapshot ->
                requirePolicy(DefaultRolePermissions.workspace(action, snapshot)));
    }

    private static void requirePolicy(AccessReasonEnum decision) {
        if (decision != AccessReasonEnum.ALLOWED) {
            throw error(decision == AccessReasonEnum.LIFECYCLE_DENIED ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED);
        }
    }

    static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "workspace-ai");
    }


}
