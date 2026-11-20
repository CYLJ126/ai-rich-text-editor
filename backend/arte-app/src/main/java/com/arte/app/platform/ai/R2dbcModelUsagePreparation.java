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
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
        return models.lockedVersion(ref, binding).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND))).flatMap(version -> {
            if (!Objects.equals(model.bindingId(), binding.id())) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
            var publication = version.publication();
            var rate = publication.rate().definition();
            if (publication.source() != ModelPublication.Source.RESOURCE) {
                return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, "RESOURCE_PUBLICATION_REQUIRED", List.of(), null));
            }
            return models.scopePublications(scope).flatMap(releases -> {
                if (releases.size() > 256) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                var found = releases.stream().filter(release -> release.resource().equals(ref) && release.binding().equals(binding)).findFirst();
                return Mono.justOrEmpty(found).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
            }).flatMap(release -> {
                ModelPublicationRuntimeAdapter.requireVersion(release, version);
                if (!model.managementScope().equals(release.scope())) return Mono.error(error(PlatformErrorCodeEnum.NOT_FOUND));
                return workspaces.lockGovernanceScope(snapshot.tenant().principal(), release.scope())
                        .then(governance.configurationState(scope)).flatMap(state -> {
                            var selection = WorkspaceAiGovernanceService.selectionBlocker(state.configuration(), ref.resourceId(), binding);
                            if (selection != null) return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, selection, List.of(), null));
                            return R2dbcModelDispatchControl.currentCatalog(database, json).flatMap(current -> {
                                if (current.getT1() == 0) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                                var catalog = current.getT2();
                                return readiness(snapshot, model, release, publication, catalog).map(reason ->
                                                view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, reason, List.of(), null))
                                        .switchIfEmpty(Mono.defer(() -> budgetStatus(snapshot, ref, binding, rate, state.rules(), catalog, prepare)));
                            });
                        });
            });
        });
    }

    private Mono<String> readiness(WorkspaceSnapshot snapshot, ModelResource model, ModelPublications.Release release,
                                   ModelPublication publication, AiControlData.Catalog catalog) {
        var kind = model.ownership().workspaceId() == null ? ModelDrafts.CredentialKind.TENANT : ModelDrafts.CredentialKind.PERSONAL;
        return models.currentCredential(release.scope(), release.resource()).filter(credential ->
                        !credential.revoked() && credential.version() == release.credentialVersion()
                                && credential.kind() == kind && credential.kind() == release.credentialKind()
                                && new DefinitionRef("secret", credential.secret().id(), "v" + credential.version()).equals(release.secret()))
                .singleOptional().flatMap(current -> {
                    if (current.isEmpty()) return Mono.just("CREDENTIAL_STALE");
                    var plan = catalog.reviewedPlans().stream().filter(candidate -> candidate.planRef().equals(release.planRef())).findFirst()
                            .orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    if (!ReviewedModelPlanChecks.digest(plan).equals(release.planDigest())) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    var template = catalog.connections().stream().filter(candidate -> candidate.definition().equals(release.template())).findFirst()
                            .orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                    if (catalog.disabledConnections().contains(template.definition().id())
                            || template.state() != ConnectionDefinition.State.ENABLED) return Mono.just("TEMPLATE_UNAVAILABLE");
                    if (!ReviewedModelConnectionTemplates.templateDigest(template).equals(release.templateDigest())) return Mono.just("TEMPLATE_STALE");
                    var gateway = gateways.getIfAvailable();
                    if (gateway == null || !gateway.supportsTextChat(publication.binding(), publication.connection())) return Mono.just("ADAPTER_UNAVAILABLE");
                    return canUseCredential(snapshot, current.orElseThrow()).flatMap(allowed -> {
                        if (!allowed) return Mono.just("CREDENTIAL_USE_DENIED");
                        return R2dbcModelDispatchEligibility.currentEgress(database, json)
                                .filter(egress -> ReviewedModelConnectionTemplates.available(List.of(template), snapshot.tenant().policy().rules(),
                                        snapshot.policy().rules(), egress.origins().stream().map(URI::create).toList()).isEmpty())
                                .map(denied -> "TEMPLATE_UNAVAILABLE");
                    });
                });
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
        var rule = rules.rules().stream().filter(value -> value.rate().equals(rate)).findFirst();
        if (rule.isEmpty()) return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, "BUDGET_RULE_NOT_CONFIGURED", List.of(), null));
        Money limit = rule.orElseThrow().limit();
        var tariff = catalog.rates().stream().filter(value -> value.definition().equals(rate)).findFirst()
                .orElseThrow(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        if (!tariff.currency().equals(limit.currency())) return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        if (limit.amount().signum() == 0) return Mono.just(view(snapshot, ref, binding, rate, ModelUsagePreparation.State.BLOCKED, "BUDGET_RULE_ZERO", List.of(), limit));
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
        var actions = WorkspaceAiGovernanceService.usageActions(reason, () ->
                DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED);
        return new ModelUsagePreparation(snapshot.workspace().scope(), ref, binding, rate, state, reason, budgets, limit, actions);
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-usage-preparation");
    }
}
