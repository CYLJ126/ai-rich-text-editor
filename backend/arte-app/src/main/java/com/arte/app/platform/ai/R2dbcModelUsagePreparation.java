package com.arte.app.platform.ai;

import com.arte.ainew.application.model.ReviewedModelPlanChecks;
import com.arte.ainew.pojo.budget.BudgetCommands.Account;
import com.arte.ainew.pojo.budget.Money;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ControlConfiguration.Budget;
import com.arte.ainew.pojo.model.ModelDrafts;
import com.arte.ainew.pojo.model.ModelPublication;
import com.arte.ainew.pojo.model.ModelPublications;
import com.arte.ainew.pojo.model.ModelResource;
import com.arte.ainew.pojo.model.ModelResourceVersion;
import com.arte.ainew.pojo.model.ModelUsageChecks;
import com.arte.ainew.pojo.model.ModelUsagePreparation;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.ainew.spi.persistence.ExecutionRecordCodec;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.arte.ainew.pojo.model.ModelUsageChecks.Check.evaluated;
import static com.arte.ainew.pojo.model.ModelUsageChecks.Check.unavailable;
import static com.arte.ainew.pojo.model.ModelUsageChecks.Condition.*;
import static com.arte.core.constant.platform.PlatformActions.MODEL_READ;
import static com.arte.core.constant.platform.PlatformActions.MODEL_USE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_AI_USE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_POLICY_WRITE;

/**
 * 在同一 R2DBC 事务中核验模型使用资格并读取或准备当前主体的兼容预算。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 01:58 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new-model-publication", name = "enabled", havingValue = "true")
public final class R2dbcModelUsagePreparation {
    private static final String SCHEMA = "model:usage:preparation:v1";
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcWorkspaceAiGovernance governance;
    private final R2dbcModelAclOperations models;
    private final PlatformJson json;
    private final ExecutionRecordCodec codec;
    private final ObjectProvider<ModelGateway> gateways;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final R2dbcResourceAcl acl;
    private final Clock clock;

    public R2dbcModelUsagePreparation(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                      R2dbcWorkspaceAiGovernance governance, R2dbcModelAclOperations models,
                                      PlatformJson json, ExecutionRecordCodec codec, ObjectProvider<ModelGateway> gateways,
                                      @Qualifier("platformWorkspaceClock") Clock clock, R2dbcCommandReceiptStore receipts,
                                      PublicOutboxStore outbox, PlatformIdGenerator ids) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.governance = governance;
        this.models = models;
        this.json = json;
        this.codec = codec;
        this.gateways = gateways;
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.clock = clock;
    }

    public Mono<ModelUsagePreparation> status(Authentication auth, Scope scope, ResourceRef ref, DefinitionRef binding) {
        validateTarget(scope, ref, binding);
        return transactions.required(() -> requireWorkspace(auth, scope).flatMap(snapshot -> inspect(snapshot, ref, binding, false)));
    }

    public Mono<ModelUsageChecks> checks(Authentication auth, Scope scope, ResourceRef ref, DefinitionRef binding) {
        validateTarget(scope, ref, binding);
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                workspaces.currentSnapshot(actor.actor().principal(), scope).flatMap(snapshot ->
                        models.scopedModel(scope, ref).flatMap(model -> models.allowsCurrentAction(snapshot, model, MODEL_USE)
                                .flatMap(modelUse -> models.allowsCurrentAction(snapshot, model, MODEL_READ).flatMap(read -> {
                                    if (!modelUse && !read) return Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
                                    boolean spaceUse = DefaultRolePermissions.workspace(WORKSPACE_AI_USE, snapshot) == AccessReasonEnum.ALLOWED;
                                    return exactVersion(model, binding).flatMap(version -> projectChecks(snapshot, model, version, read, spaceUse, modelUse));
                                }))))));
    }

    private Mono<ModelUsageChecks> projectChecks(WorkspaceSnapshot snapshot, ModelResource model, ModelResourceVersion version,
                                                boolean read, boolean spaceUse, boolean modelUse) {
        var scope = snapshot.workspace().scope();
        var publication = version.publication();
        var binding = publication.binding().definition();
        var ref = model.resource();
        Mono<AiControlData.Catalog> currentCatalog = R2dbcModelDispatchControl.currentCatalog(database, json).filter(current -> current.getT1() > 0)
                .map(reactor.util.function.Tuple2::getT2);
        if (publication.source() != ModelPublication.Source.RESOURCE) {
            return governance.configurationState(scope).map(state -> {
                String selection = WorkspaceAiGovernanceService.selectionBlocker(state.configuration(), ref.resourceId(), binding);
                return checkView(snapshot, ref, binding, false, spaceUse, modelUse, false,
                        "RESOURCE_PUBLICATION_REQUIRED", null, null, selection, null, null, null);
            });
        }
        return lockRelease(snapshot, model, version).flatMap(release -> governance.configurationState(scope).flatMap(state ->
                currentCatalog.singleOptional().flatMap(catalog -> publicationFacts(model, release, catalog.orElseGet(AiControlData.Catalog::empty)).flatMap(facts -> {
                    var rate = publication.rate().definition();
                    String selection = WorkspaceAiGovernanceService.selectionBlocker(state.configuration(), ref.resourceId(), binding);
                    String rule = catalog.isEmpty() ? "CATALOG_NOT_INITIALIZED"
                            : budgetRuleBlocker(approvedRule(state.rules(), rate, catalog.orElseThrow()));
                    boolean canConfigure = read && canManage(snapshot) && state.rules() != null && !"MODEL_DISABLED".equals(facts.blocker());
                    if (facts.blocker() != null) return Mono.just(checkView(snapshot, ref, binding, true, spaceUse, modelUse, canConfigure,
                            facts.blocker(), null, null, selection, rule, null, null));
                    return currentConditions(snapshot, publication, facts, state, catalog.orElseThrow(), canConfigure, spaceUse, modelUse, selection, rule);
                }))));
    }

    private Mono<ModelUsageChecks> currentConditions(WorkspaceSnapshot snapshot, ModelPublication publication, PublicationFacts facts,
            R2dbcWorkspaceAiGovernance.ConfigurationState state, AiControlData.Catalog catalog, boolean canConfigure,
            boolean spaceUse, boolean modelUse, String selection, String rule) {
        var ref = facts.credential().resource();
        var binding = publication.binding().definition();
        String adapter = adapterBlocker(publication);
        return executionPolicyBlocker(snapshot, facts.template()).singleOptional().flatMap(policy -> {
            boolean checkCredential = spaceUse && modelUse;
            Mono<Optional<String>> credential = checkCredential
                    ? canUseCredential(snapshot, facts.credential()).filter(allowed -> !allowed).map(ignored -> "CREDENTIAL_USE_DENIED").singleOptional()
                    : Mono.just(Optional.empty());
            return credential.flatMap(blocker -> {
                boolean checkBudget = checkCredential && blocker.isEmpty() && adapter == null && policy.isEmpty() && selection == null && rule == null;
                Mono<Optional<String>> budget = checkBudget
                        ? budgetStatus(snapshot, ref, binding, publication.rate().definition(), state.rules(), catalog, false)
                                .filter(status -> status.state() != ModelUsagePreparation.State.READY).map(ModelUsagePreparation::reason).singleOptional()
                        : Mono.just(Optional.empty());
                return budget.map(account -> checkView(snapshot, ref, binding, true, spaceUse, modelUse, canConfigure,
                        null, adapter, policy.orElse(null), selection, rule, blocker.orElse(null), account.orElse(null)));
            });
        });
    }

    private static ModelUsageChecks checkView(WorkspaceSnapshot snapshot, ResourceRef ref, DefinitionRef binding, boolean managed,
            boolean spaceUse, boolean modelUse, boolean canConfigure, String publication, String adapter, String policy,
            String selection, String rule, String credential, String budget) {
        boolean ready = publication == null;
        boolean checkCredential = ready && spaceUse && modelUse;
        boolean checkBudget = checkCredential && credential == null && adapter == null && policy == null && selection == null && rule == null;
        var actions = new LinkedHashSet<String>();
        for (String reason : new String[]{selection, rule, budget}) {
            if (reason != null) actions.addAll(WorkspaceAiGovernanceService.usageActions(reason, () -> canManage(snapshot)));
        }
        return new ModelUsageChecks(snapshot.workspace().scope(), ref, binding, List.of(
                evaluated(PUBLICATION, publication),
                ready ? evaluated(RUNTIME_ADAPTER, adapter) : unavailable(RUNTIME_ADAPTER, managed),
                ready ? evaluated(EXECUTION_POLICY, policy) : unavailable(EXECUTION_POLICY, managed),
                evaluated(WORKSPACE_SELECTION, selection),
                managed ? evaluated(SPACE_BUDGET_RULE, rule) : unavailable(SPACE_BUDGET_RULE, false)), List.of(
                evaluated(WORKSPACE_AI_ACCESS, spaceUse ? null : "WORKSPACE_AI_ACCESS_DENIED"),
                evaluated(MODEL_ACCESS, modelUse ? null : "MODEL_USE_DENIED"),
                checkCredential ? evaluated(CREDENTIAL_USE, credential) : unavailable(CREDENTIAL_USE, managed),
                checkBudget ? evaluated(OWN_BUDGET, budget) : unavailable(OWN_BUDGET, managed)),
                List.copyOf(actions), canConfigure);
    }

    public Mono<CommandReceipt<ModelUsagePreparation>> prepare(Authentication auth, CommandMeta meta, Scope scope, ResourceRef ref, DefinitionRef binding) {
        validateTarget(scope, ref, binding);
        String digest = DefaultCommandExecutor.digest(List.of(ref.tenantId(), ref.type().value(), ref.resourceId(), binding.type(), binding.id(), binding.version()));
        return transactions.required(() -> requireWorkspace(auth, scope).flatMap(snapshot -> {
            var identity = new CommandIdentity(snapshot.tenant().principal().subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:usage:prepare", meta.operationKey());
            return receipts.findCurrent(identity).flatMap(saved -> {
                if (!digest.equals(saved.requestDigest())) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
                var receipt = saved.receipt();
                if (!SCHEMA.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                        || !(receipt.value() instanceof ModelUsagePreparation result) || receipt.resultVersion() != 0) {
                    return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                }
                return inspect(snapshot, ref, binding, false).flatMap(current -> {
                    if (!scope.equals(result.scope()) || !ref.equals(result.resource()) || !binding.equals(result.binding())
                            || !current.rate().equals(result.rate()) || current.state() != ModelUsagePreparation.State.READY
                            || result.state() != ModelUsagePreparation.State.READY || !result.budgetRefs().equals(current.budgetRefs())) {
                        return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                    }
                    return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                            result, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
                });
            }).switchIfEmpty(Mono.defer(() -> {
                var accepted = PlatformTimes.businessNow(clock);
                String operation = ids.nextId();
                return inspect(snapshot, ref, binding, true).flatMap(result -> {
                    if (result.state() != ModelUsagePreparation.State.READY) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                    return acl.appendChange(identity, "model:usage:prepared", operation, PlatformTimes.businessNow(clock), 0,
                                    ids, outbox, Map.of("resourceId", ref.resourceId(), "bindingId", binding.id(),
                                            "bindingVersion", binding.version(), "operationId", operation))
                            .then(Mono.defer(() -> acl.saveApplied(receipts, identity, SCHEMA, digest, operation, accepted, result, 0)));
                });
            }));
        }));
    }

    private static void validateTarget(Scope scope, ResourceRef ref, DefinitionRef binding) {
        binding.requireType("binding");
        if (binding.version().equalsIgnoreCase("latest") || !scope.tenantId().equals(ref.tenantId())) {
            throw error(PlatformErrorCodeEnum.INVALID_ARGUMENT);
        }
    }

    private Mono<WorkspaceSnapshot> requireWorkspace(Authentication auth, Scope scope) {
        return identities.requireCurrentActor(auth).flatMap(actor -> workspaces.currentSnapshot(actor.actor().principal(), scope))
                .doOnNext(snapshot -> {
                    var decision = DefaultRolePermissions.workspace(WORKSPACE_AI_USE, snapshot);
                    if (decision != AccessReasonEnum.ALLOWED) {
                        throw error(switch (decision) {
                            case LIFECYCLE_DENIED -> PlatformErrorCodeEnum.SPACE_READ_ONLY;
                            case POLICY_DENIED -> PlatformErrorCodeEnum.POLICY_DENIED;
                            default -> PlatformErrorCodeEnum.ACCESS_DENIED;
                        });
                    }
                });
    }

    private Mono<ModelUsagePreparation> inspect(WorkspaceSnapshot snapshot, ResourceRef ref, DefinitionRef binding, boolean prepare) {
        return models.requireCurrentUse(snapshot, ref).flatMap(model -> inspectModel(snapshot, model, binding, prepare));
    }

    private Mono<ModelUsagePreparation> inspectModel(WorkspaceSnapshot snapshot, ModelResource model, DefinitionRef binding, boolean prepare) {
        var ref = model.resource();
        var scope = snapshot.workspace().scope();
        return exactVersion(model, binding).flatMap(version -> {
            var publication = version.publication();
            var rate = publication.rate().definition();
            if (publication.source() != ModelPublication.Source.RESOURCE) {
                return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, "RESOURCE_PUBLICATION_REQUIRED", List.of(), null));
            }
            return lockRelease(snapshot, model, version).flatMap(release -> governance.configurationState(scope).flatMap(state -> {
                var selection = WorkspaceAiGovernanceService.selectionBlocker(state.configuration(), ref.resourceId(), binding);
                if (selection != null) return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, selection, List.of(), null));
                return R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current -> {
                    if (current.getT1() == 0) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    var catalog = current.getT2();
                    return readiness(snapshot, model, release, publication, catalog).map(reason ->
                                    view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, reason, List.of(), null))
                            .switchIfEmpty(Mono.defer(() -> budgetStatus(snapshot, ref, binding, rate, state.rules(), catalog, prepare)));
                });
            }));
        });
    }

    private Mono<ModelResourceVersion> exactVersion(ModelResource model, DefinitionRef binding) {
        return models.lockedVersion(model.resource(), binding).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .doOnNext(version -> {
                    if (!Objects.equals(model.bindingId(), binding.id())) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                });
    }

    private Mono<ModelPublications.Release> lockRelease(WorkspaceSnapshot snapshot, ModelResource model, ModelResourceVersion version) {
        var scope = snapshot.workspace().scope();
        var binding = version.publication().binding().definition();
        return models.scopePublications(scope).flatMap(releases -> {
            if (releases.size() > 256) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
            var found = releases.stream().filter(release -> release.resource().equals(model.resource()) && release.binding().equals(binding)).findFirst();
            return Mono.justOrEmpty(found).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
        }).flatMap(release -> {
            ModelPublicationRuntimeAdapter.requireVersion(release, version);
            if (!model.managementScope().equals(release.scope())) return Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
            return workspaces.lockGovernanceScope(snapshot.tenant().principal(), release.scope()).thenReturn(release);
        });
    }

    private Mono<String> readiness(WorkspaceSnapshot snapshot, ModelResource model, ModelPublications.Release release,
                                   ModelPublication publication, AiControlData.Catalog catalog) {
        return publicationFacts(model, release, catalog).flatMap(facts -> {
            if (facts.blocker() != null) return Mono.just(facts.blocker());
            String adapter = adapterBlocker(publication);
            if (adapter != null) return Mono.just(adapter);
            return canUseCredential(snapshot, facts.credential()).flatMap(allowed -> allowed
                    ? executionPolicyBlocker(snapshot, facts.template()) : Mono.just("CREDENTIAL_USE_DENIED"));
        });
    }

    private Mono<PublicationFacts> publicationFacts(ModelResource model, ModelPublications.Release release, AiControlData.Catalog catalog) {
        if (model.state() != ModelResource.State.PUBLISHED) return Mono.just(new PublicationFacts(null, null, "MODEL_DISABLED"));
        var kind = model.ownership().workspaceId() == null ? ModelDrafts.CredentialKind.TENANT : ModelDrafts.CredentialKind.PERSONAL;
        return models.currentCredential(release.scope(), release.resource()).filter(credential ->
                        !credential.revoked() && credential.version() == release.credentialVersion()
                                && credential.kind() == kind && credential.kind() == release.credentialKind()
                                && new DefinitionRef("secret", credential.secret().id(), "v" + credential.version()).equals(release.secret()))
                .map(credential -> {
                    var plan = catalog.reviewedPlans().stream().filter(candidate -> candidate.planRef().equals(release.planRef())).findFirst()
                            .orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    if (!ReviewedModelPlanChecks.digest(plan).equals(release.planDigest())) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    var template = catalog.connections().stream().filter(candidate -> candidate.definition().equals(release.template())).findFirst()
                            .orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    if (catalog.disabledConnections().contains(template.definition().id())
                            || template.state() != ConnectionDefinition.State.ENABLED) return new PublicationFacts(null, null, "TEMPLATE_UNAVAILABLE");
                    if (!ReviewedModelConnectionTemplates.templateDigest(template).equals(release.templateDigest())) {
                        return new PublicationFacts(null, null, "TEMPLATE_STALE");
                    }
                    return new PublicationFacts(credential, template, null);
                }).defaultIfEmpty(new PublicationFacts(null, null, "CREDENTIAL_STALE"));
    }

    private String adapterBlocker(ModelPublication publication) {
        var gateway = gateways.getIfAvailable();
        return gateway == null || !gateway.supportsTextChat(publication.binding(), publication.connection()) ? "ADAPTER_UNAVAILABLE" : null;
    }

    private Mono<String> executionPolicyBlocker(WorkspaceSnapshot snapshot, ConnectionDefinition template) {
        return R2dbcModelDispatchEligibility.currentEgress(database, json)
                .filter(egress -> ReviewedModelConnectionTemplates.available(List.of(template), snapshot.tenant().policy().rules(),
                        snapshot.policy().rules(), egress.origins().stream().map(URI::create).toList()).isEmpty())
                .map(denied -> "TEMPLATE_UNAVAILABLE");
    }

    private Mono<Boolean> canUseCredential(WorkspaceSnapshot snapshot, ModelDrafts.Credential credential) {
        String subject = snapshot.tenant().principal().subjectId();
        if (subject.equals(credential.responsibleSubjectId())) return Mono.just(true);
        if (credential.kind() != ModelDrafts.CredentialKind.TENANT) return Mono.just(false);
        return models.sharingPolicy(credential.resource(), true).map(policy -> policy.credentialVersion() == credential.version()
                && Objects.equals(policy.consumers().get(subject), snapshot.tenant().member().generation()));
    }

    private Mono<ModelUsagePreparation> budgetStatus(WorkspaceSnapshot snapshot, ResourceRef ref, DefinitionRef binding, DefinitionRef rate,
                                                      AiControlData.BudgetRules rules, AiControlData.Catalog catalog, boolean prepare) {
        var rule = approvedRule(rules, rate, catalog);
        String blocker = budgetRuleBlocker(rule);
        if (blocker != null) return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, blocker,
                List.of(), rule.map(AiControlData.BudgetPreset::limit).orElse(null)));
        Money limit = rule.orElseThrow().limit();
        var scope = snapshot.workspace().scope();
        var owner = new ExecutionOwner(scope.tenantId(), scope.workspaceId(), snapshot.tenant().principal().subjectId());
        return database.sql("""
                SELECT budget_ref, payload FROM arte_ai_budget_definition
                WHERE tenant_id = :tenant AND workspace_id = :workspace AND subject_id = :subject ORDER BY budget_ref FOR UPDATE
                """).bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId()).bind("subject", owner.subjectId())
                .map((row, metadata) -> {
                    var definition = json.read(row.get("payload", String.class), Budget.class);
                    if (!owner.equals(definition.owner()) || !definition.budgetRef().equals(row.get("budget_ref", String.class))) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    return definition;
                }).all().filter(definition -> rate.equals(definition.rate())).collectList().flatMap(defined -> {
                    if (defined.size() > 1) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    var definition = defined.isEmpty() ? null : defined.getFirst();
                    String budgetRef = definition == null
                            ? "ws-budget-" + DatabaseAiControlService.hash(owner.tenantId(), owner.workspaceId(), owner.subjectId(), rate.id(), rate.version())
                            : definition.budgetRef();
                    String ownerKey = DatabaseAiControlService.hash(owner.tenantId(), owner.workspaceId(), owner.subjectId());
                    return database.sql("SELECT workspace_snapshot FROM arte_ai_account WHERE id_key = :id AND owner_key = :owner FOR UPDATE")
                            .bind("id", DatabaseAiControlService.hash(budgetRef)).bind("owner", ownerKey).mapValue(String.class).one()
                            .map(payload -> codec.decode(payload, Account.class)).singleOptional().flatMap(current -> {
                                if (definition == null && current.isEmpty()) {
                                    if (!prepare) return Mono.just(view(snapshot, ref, binding, rate,
                                            ModelUsagePreparation.State.PREPARABLE, "BUDGET_NOT_PREPARED", List.of(), limit));
                                    return initializeBudget(new Budget(budgetRef, owner, limit, rate)).thenReturn(view(snapshot, ref, binding, rate,
                                            ModelUsagePreparation.State.READY, "READY", List.of(budgetRef), limit));
                                }
                                var account = current.orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                                if (definition == null || !owner.equals(account.owner()) || !budgetRef.equals(account.budgetRef())
                                        || !rate.equals(account.rateVersion()) || !limit.equals(account.limit()) || !definition.limit().equals(account.limit())) {
                                    throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                                }
                                return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.READY, "READY", List.of(budgetRef), limit));
                            });
                });
    }

    private static Optional<AiControlData.BudgetPreset> approvedRule(AiControlData.BudgetRules rules, DefinitionRef rate, AiControlData.Catalog catalog) {
        if (rules == null) return Optional.empty();
        return rules.rules().stream().filter(value -> value.rate().equals(rate)).findFirst().map(rule -> {
            var tariff = catalog.rates().stream().filter(value -> value.definition().equals(rate)).findFirst()
                    .orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
            if (!tariff.currency().equals(rule.limit().currency())) throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
            return rule;
        });
    }

    private static String budgetRuleBlocker(Optional<AiControlData.BudgetPreset> rule) {
        if (rule.isEmpty()) return "BUDGET_RULE_NOT_CONFIGURED";
        return rule.orElseThrow().limit().amount().signum() == 0 ? "BUDGET_RULE_ZERO" : null;
    }

    private Mono<Void> initializeBudget(Budget definition) {
        var owner = definition.owner();
        var zero = new Money(BigDecimal.ZERO, definition.limit().currency());
        var account = new Account(definition.budgetRef(), owner, definition.limit(), zero, zero, definition.rate(), 0);
        return inserted(database.sql("""
                        INSERT INTO arte_ai_budget_definition (budget_ref, tenant_id, workspace_id, subject_id, payload, version)
                        VALUES (:budget, :tenant, :workspace, :subject, :payload, 0)
                        """).bind("budget", definition.budgetRef()).bind("tenant", owner.tenantId()).bind("workspace", owner.workspaceId())
                        .bind("subject", owner.subjectId()).bind("payload", json.write(definition)))
                .then(inserted(database.sql("INSERT INTO arte_ai_account (id_key, owner_key, workspace_snapshot) VALUES (:id, :owner, :snapshot)")
                        .bind("id", DatabaseAiControlService.hash(definition.budgetRef()))
                        .bind("owner", DatabaseAiControlService.hash(owner.tenantId(), owner.workspaceId(), owner.subjectId()))
                        .bind("snapshot", codec.encode(account))))
                .then(Mono.defer(() -> governance.registerAccount(account)));
    }

    private static Mono<Void> inserted(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(count -> count == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE))).then();
    }

    private static ModelUsagePreparation view(WorkspaceSnapshot snapshot, ResourceRef ref, DefinitionRef binding, DefinitionRef rate,
                                              ModelUsagePreparation.State state, String reason, List<String> budgets, Money limit) {
        var actions = WorkspaceAiGovernanceService.usageActions(reason, () -> canManage(snapshot));
        return new ModelUsagePreparation(snapshot.workspace().scope(), ref, binding, rate, state, reason, budgets, limit, actions);
    }

    private static boolean canManage(WorkspaceSnapshot snapshot) {
        return DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED;
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-usage-preparation");
    }

    /**
     * 已锁定的发布依赖，供使用准备和条件明细复用。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 02:11 ✾
     */
    private record PublicationFacts(ModelDrafts.Credential credential, ConnectionDefinition template, String blocker) {
    }
}
