package com.arte.app.platform.ai;

import com.arte.ai.application.model.ReviewedModelPlanChecks;
import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import com.arte.ai.pojo.control.CapabilityDescriptor;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.control.ResolvedBinding;
import com.arte.ai.pojo.model.*;
import com.arte.ai.spi.gateway.ChatMedia;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.ModelAclAccess;
import com.arte.app.platform.ai.R2dbcModelDispatchControl.LockedControl;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.AuthorizationVersions;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.serialize.CanonicalJson;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.MODEL_USE;

/**
 * 锁定派发模型的精确发布、管理资源、使用范围、凭据用途、出口规则与 ACL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:12 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class R2dbcModelDispatchEligibility {
    private static final int MAX_PUBLICATIONS = 256;

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcModelDispatchControl control;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final PlatformJson json;
    private final R2dbcResourceAcl acl;
    private final boolean sharingEnabled;
    private final ObjectProvider<ModelGateway> gateways;
    private final ObjectProvider<ChatMedia> media;

    public R2dbcModelDispatchEligibility(DatabaseClient database, PublicTransactionRunner transactions, R2dbcModelDispatchControl control,
                                         PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock,
                                         @Value("${arte.ai.enabled:false}") boolean sharingEnabled,
                                         ObjectProvider<ModelGateway> gateways, ObjectProvider<ChatMedia> media) {
        this.database = database;
        this.transactions = transactions;
        this.control = control;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.json = json;
        this.acl = new R2dbcResourceAcl(database, json, clock);
        this.sharingEnabled = sharingEnabled;
        this.gateways = gateways;
        this.media = media;
    }

    static boolean supportsPublishedModel(ModelPublication publication, ObjectProvider<ModelGateway> gateways,
                                          ObjectProvider<ChatMedia> media) {
        if (publication.binding().capability().kind() == CapabilityDescriptor.Kind.MEDIA) {
            ChatMedia provider = media.getIfAvailable();
            return provider != null && provider.supports(publication.binding(), publication.connection());
        }
        ModelGateway gateway = gateways.getIfAvailable();
        return gateway != null && gateway.supportsModel(publication.binding(), publication.connection());
    }

    public Mono<ModelPublication> requireUse(ExecutionContext context, ResolvedBinding binding, ConnectionDefinition connection) {
        return control.lock(context).flatMap(facts -> requireUse(facts, binding, connection)).map(LockedModel::publication);
    }

    Mono<ModelAclAccess.Decision> checkCandidates(ExecutionContext context, List<ModelAccessCandidate> candidates) {
        var protectedBindings = candidates.stream().map(candidate -> candidate.binding().definition()).filter(ModelPublications::isResourceBinding)
                .collect(Collectors.toUnmodifiableSet());
        if (protectedBindings.isEmpty()) return Mono.just(new ModelAclAccess.Decision(true, Map.of(), protectedBindings));
        return transactions.required(() -> control.lock(context).flatMap(facts -> {
            var scope = facts.settings().scope();
            return sharing(scope.tenantId()).flatMap(shares -> selectedPublications(facts, shares).flatMap(selected -> {
                var selectedVersions = selected.values().stream().map(value -> value.version().publication()).toList();
                // control.lock already holds the execution scope. Lock each other candidate management scope once.
                var otherScopes = candidates.stream().map(candidate -> selected.get(candidate.binding().definition()))
                        .filter(Objects::nonNull).map(value -> value.release().scope())
                        .filter(management -> !scope.equals(management)).distinct().toList();
                var checked = Flux.fromIterable(candidates).concatMap(candidate ->
                        Mono.justOrEmpty(selected.get(candidate.binding().definition())).flatMap(publication ->
                                candidateProof(facts, candidate, publication, shares, selectedVersions)), 1);
                return workspaces.lockGovernanceScopes(facts.principal(), otherScopes).thenMany(checked)
                        .collectMap(Tuple2::getT1, Tuple2::getT2)
                        .map(allowed -> new ModelAclAccess.Decision(true, allowed, protectedBindings));
            }));
        }));
    }

    private Mono<Tuple2<DefinitionRef, ModelAccessProof>> candidateProof(LockedControl facts, ModelAccessCandidate candidate,
            SelectedPublication selected, Map<ResourceRef, ModelSharingPolicy> sharing, List<ModelPublication> versions) {
        var release = selected.release();
        var publication = selected.version().publication();
        var resource = selected.resource() == null ? model(release.resource()) : Mono.just(selected.resource());
        return resource.flatMap(current -> {
                    ModelAclRules.validate(facts.settings().scope(), candidate, selected.version(), current);
                    return requireCurrent(facts, current, release, publication, sharing.get(current.resource()), versions);
                }).map(allowed -> {
                    var model = allowed.resource();
                    var current = facts.workspace().verified().versions();
                    var basis = new AuthorizationVersions(current.tenantEpoch(), current.workspaceEpoch(), current.tenantMembershipGeneration(),
                            current.tenantMembershipVersion(), current.workspaceMembershipGeneration(), current.workspaceMembershipVersion(),
                            allowed.access().aclVersion(), model.version());
                    Integer outputLimit = allowed.publication().binding().capability().kind() == CapabilityDescriptor.Kind.MEDIA
                            ? null : release.maxOutputTokens();
                    return Tuples.of(release.binding(), new ModelAccessProof(model.resource(), model.ownership(), basis,
                            Math.max(1, model.version()), ModelPublication.Source.RESOURCE, outputLimit, model.name()));
                }).onErrorResume(AdmissionException.class, failure -> failure.getResultCode() == ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE
                        ? Mono.empty() : Mono.error(failure));
    }

    Mono<LockedModel> requireUse(LockedControl control, ResolvedBinding binding, ConnectionDefinition connection) {
        return requireUse(control, binding.definition()).filter(model -> binding.equals(model.publication().binding())
                        && connection.equals(model.publication().connection()))
                .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected));
    }

    Mono<LockedModel> requireUse(LockedControl control, DefinitionRef binding) {
        var scope = control.settings().scope();
        if (!ModelPublications.isResourceBinding(binding)) return Mono.error(rejected());
        return sharing(scope.tenantId()).flatMap(shares -> selectedPublications(control, shares)
                .flatMap(publications -> Mono.justOrEmpty(publications.get(binding))
                        .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected)).flatMap(selected -> {
                            var release = selected.release();
                            var publication = selected.version().publication();
                            if (publication.binding().capability().availability() != com.arte.ai.pojo.control.CapabilityDescriptor.Availability.EXECUTABLE
                                    || publication.connection().state() != ConnectionDefinition.State.ENABLED) return Mono.error(rejected());
                            var selectedVersions = publications.values().stream().map(value -> value.version().publication()).toList();
                            var managementLock = scope.equals(release.scope()) ? Mono.<Void>empty()
                                    : workspaces.lockGovernanceScope(control.principal(), release.scope());
                            return managementLock
                                    .then(Mono.defer(() -> selected.resource() == null ? model(release.resource()) : Mono.just(selected.resource())))
                                    .flatMap(resource -> requireCurrent(control, resource, release, publication, shares.get(resource.resource()), selectedVersions));
                        })));
    }

    private Mono<Map<ResourceRef, ModelSharingPolicy>> sharing(String tenant) {
        if (!sharingEnabled) return Mono.just(Map.of());
        return database.sql("""
                SELECT resource_key, tenant_id, payload, version FROM arte_ai_model_sharing
                WHERE tenant_id = :tenant ORDER BY resource_key LIMIT 257 FOR UPDATE
                """).bind("tenant", tenant).map((row, metadata) -> {
            var policy = json.read(row.get("payload", String.class), ModelSharingPolicy.class);
            if (!tenant.equals(policy.resource().tenantId()) || policy.version() != row.get("version", Long.class)
                    || !resourceKey(policy.resource()).equals(row.get("resource_key", String.class))) throw unavailable();
            return policy;
        }).all().collectList().flatMap(rows -> {
            if (rows.size() > MAX_PUBLICATIONS) return Mono.error(unavailable());
            return Flux.fromIterable(rows).concatMap(policy -> database.sql("""
                    SELECT tenant_id, workspace_id FROM arte_ai_model_use_scope
                    WHERE resource_key = :key ORDER BY workspace_id FOR UPDATE
                    """).bind("key", resourceKey(policy.resource())).map((row, metadata) ->
                    new Scope(row.get("tenant_id", String.class), row.get("workspace_id", String.class))).all().collectList().map(index -> {
                        if (index.stream().anyMatch(scope -> !tenant.equals(scope.tenantId()))
                                || !index.stream().map(Scope::workspaceId).collect(Collectors.toSet()).equals(policy.workspaceIds())) throw unavailable();
                        return policy;
                    })).collectMap(ModelSharingPolicy::resource);
        });
    }

    private Mono<Map<DefinitionRef, SelectedPublication>> selectedPublications(LockedControl control, Map<ResourceRef, ModelSharingPolicy> sharing) {
        var scope = control.settings().scope();
        var local = database.sql("""
                SELECT binding_key, resource_key, scope_key, digest, payload FROM arte_ai_model_publication
                WHERE scope_key = :scope ORDER BY binding_key LIMIT 257 FOR UPDATE
                """).bind("scope", scopeKey(scope)).map((row, metadata) -> release(json, scope, row)).all();
        var shared = sharingEnabled ? database.sql("""
                SELECT p.binding_key, p.resource_key, p.scope_key, p.digest, p.payload FROM arte_ai_model_publication p
                JOIN arte_ai_model_use_scope s ON s.resource_key = p.resource_key
                WHERE s.tenant_id = :tenant AND s.workspace_id = :workspace ORDER BY p.binding_key LIMIT 257 FOR UPDATE
                """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).map((row, metadata) -> release(json, scope, row)).all()
                : Flux.<ModelPublications.Release>empty();
        return Flux.concat(local, shared).collect(LinkedHashMap<DefinitionRef, ModelPublications.Release>::new, (unique, release) -> {
            var previous = unique.putIfAbsent(release.binding(), release);
            if (previous != null && !previous.equals(release) || unique.size() > MAX_PUBLICATIONS) throw unavailable();
        }).flatMap(releases -> {
            Mono<Map<ResourceRef, ModelResource>> resources = sharingEnabled
                    ? R2dbcModelAclOperations.lockModels(database, json, releases.values().stream()
                            .map(ModelPublications.Release::resource).toList())
                            .onErrorMap(PlatformException.class, failure -> unavailable())
                    : Mono.just(Map.of());
            return resources.flatMap(locked -> {
                var enabled = releases.values().stream().filter(release -> {
                    requirePublicationScope(scope, release, locked.get(release.resource()), sharing);
                    return control.settings().models().stream().anyMatch(model ->
                            model.resourceId().equals(release.resource().resourceId()) && model.binding().equals(release.binding()));
                }).toList();
                return R2dbcModelAclOperations.publicationVersions(database, json, enabled, true)
                        .onErrorMap(PlatformException.class, failure -> unavailable())
                        .map(versions -> {
                            Map<DefinitionRef, SelectedPublication> selected = new LinkedHashMap<>();
                            for (var version : versions) {
                                var binding = version.publication().binding().definition();
                                selected.put(binding, new SelectedPublication(releases.get(binding), version, locked.get(version.resource())));
                            }
                            return selected;
                        });
            });
        });
    }

    private static void requirePublicationScope(Scope scope, ModelPublications.Release release, ModelResource resource,
                                                Map<ResourceRef, ModelSharingPolicy> sharing) {
        if (resource == null || resource.ownership().workspaceId() != null) {
            if (!scope.equals(release.scope())) throw unavailable();
            return;
        }
        var policy = sharing.get(resource.resource());
        if (policy == null || !resource.managementScope().equals(release.scope()) || !policy.managementScope().equals(release.scope())
                || !scope.equals(release.scope()) && !policy.workspaceIds().contains(scope.workspaceId())) throw unavailable();
    }

    static ModelPublications.Release release(PlatformJson json, Scope scope, io.r2dbc.spi.Row row) {
        var release = json.read(row.get("payload", String.class), ModelPublications.Release.class);
        if (!scope.tenantId().equals(release.scope().tenantId())
                || !scopeKey(release.scope()).equals(row.get("scope_key", String.class))
                || !bindingKey(scope.tenantId(), release.binding()).equals(row.get("binding_key", String.class))
                || !resourceKey(release.resource()).equals(row.get("resource_key", String.class))
                || !CanonicalJson.digest(release).equals(row.get("digest", String.class))) throw unavailable();
        return release;
    }

    private Mono<ModelResource> model(ResourceRef ref) {
        return R2dbcModelAclOperations.currentModel(database, json, ref)
                .onErrorMap(PlatformException.class, failure -> unavailable())
                .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::unavailable));
    }

    private Mono<LockedModel> requireCurrent(LockedControl control, ModelResource model, ModelPublications.Release release,
                                             ModelPublication publication, ModelSharingPolicy sharing, List<ModelPublication> selectedVersions) {
        var scope = control.settings().scope();
        var catalog = TenantAiCatalog.tenantPlan(release.planRef())
                ? R2dbcTenantAiCatalog.forRelease(database, json, scope, release.planRef())
                : R2dbcWorkspaceModelCutover.current(database, json, scope).map(cutover -> !cutover.denies(release.binding()))
                        .defaultIfEmpty(true).filter(Boolean::booleanValue).map(allowed -> control.catalog());
        return catalog.switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected))
                .flatMap(current -> requireCurrent(control, model, release, publication, sharing, selectedVersions, current));
    }

    private Mono<LockedModel> requireCurrent(LockedControl control, ModelResource model, ModelPublications.Release release,
                                             ModelPublication publication, ModelSharingPolicy sharing, List<ModelPublication> selectedVersions,
                                             AiControlData.Catalog catalog) {
        var scope = control.settings().scope();
        var snapshot = control.workspace();
        var plan = catalog.reviewedPlans().stream().filter(value -> value.planRef().equals(release.planRef())).findFirst()
                .orElseThrow(R2dbcModelDispatchEligibility::unavailable);
        var template = catalog.connections().stream().filter(value -> value.definition().equals(release.template())).findFirst()
                .orElseThrow(R2dbcModelDispatchEligibility::unavailable);
        if (!ReviewedModelPlanChecks.digest(plan).equals(release.planDigest())) return Mono.error(unavailable());
        if (!model.versionEnabled(release.binding()) || !release.scope().equals(model.managementScope())
                || !scope.tenantId().equals(model.ownership().tenantId())
                || !publication.binding().definition().id().equals(model.bindingId())
                || model.ownership().workspaceId() != null && !scope.workspaceId().equals(model.ownership().workspaceId())
                || model.ownership().workspaceId() == null && (sharing == null || !sharing.workspaceIds().contains(scope.workspaceId()))
                || catalog.connectionDisabled(template)
                || !ReviewedModelConnectionTemplates.templateDigest(catalog.effectiveConnection(template)).equals(release.templateDigest())
                || !template.protocol().equals(publication.connection().protocol())
                || !template.providerId().equals(publication.connection().providerId())
                || !WorkspaceModelCredentials.allowsConnection(snapshot, template, release.credentialKind())
                || !supportsPublishedModel(publication, gateways, media)) {
            return Mono.error(rejected());
        }
        return acl.allowedAccess(model.descriptor(), snapshot, List.of(MODEL_USE))
                .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected))
                .flatMap(root -> requireCredential(model, release, control, sharing)
                        .flatMap(credential -> currentEgress(database, json).filter(policy -> HttpEgressPolicy.allows(
                                        policy.origins().stream().map(URI::create).toList(), template.endpoint()))
                                .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected))
                                .map(policy -> new LockedModel(model, release, publication, policy, selectedVersions, credential, root))));
    }

    private Mono<ModelDrafts.Credential> requireCredential(ModelResource model, ModelPublications.Release release, LockedControl control, ModelSharingPolicy sharing) {
        var ref = release.resource();
        return database.sql("SELECT payload, version FROM arte_ai_model_credential WHERE resource_key = :key FOR UPDATE")
                .bind("key", resourceKey(ref)).map((row, metadata) -> {
                    var credential = json.read(row.get("payload", String.class), ModelDrafts.Credential.class);
                    if (!ref.equals(credential.resource()) || credential.version() != row.get("version", Long.class)) throw unavailable();
                    return credential;
                }).one().filter(credential -> {
                    if (credential.revoked() || credential.version() != release.credentialVersion() || !credential.scope().equals(release.scope())
                            || credential.kind() != release.credentialKind()
                            || !WorkspaceModelCredentials.matches(model, credential.kind())
                            || !new DefinitionRef("secret", credential.secret().id(), "v" + credential.version()).equals(release.secret())) return false;
                    String subject = control.principal().subjectId();
                    return credential.kind() == ModelDrafts.CredentialKind.WORKSPACE || credential.responsibleSubjectId().equals(subject)
                            || sharing != null && model.ownership().workspaceId() == null && sharing.credentialVersion() == credential.version()
                            && Objects.equals(sharing.consumers().get(subject), control.workspace().tenant().member().generation());
                }).filterWhen(credential -> credential.kind() == ModelDrafts.CredentialKind.WORKSPACE
                        ? WorkspaceModelCredentials.mayUse(database, control.workspace(), credential) : Mono.just(true))
                .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected));
    }

    static Mono<AiControlData.EgressPolicyView> currentEgress(DatabaseClient database, PlatformJson json) {
        return egress(database, json, true);
    }

    static Mono<AiControlData.EgressPolicyView> egress(DatabaseClient database, PlatformJson json, boolean lock) {
        return storedEgress(database, json, lock).map(policy -> new AiControlData.EgressPolicyView(policy.version(),
                policy.origins().stream().map(URI::create).map(HttpEgressPolicy::normalizeOrigin).map(URI::toASCIIString).toList()));
    }

    static Mono<AiControlData.EgressPolicyView> storedEgress(DatabaseClient database, PlatformJson json, boolean lock) {
        return database.sql("SELECT version, payload FROM arte_ai_model_egress_policy WHERE id = 1" + (lock ? " FOR SHARE" : ""))
                .map((row, metadata) -> new AiControlData.EgressPolicyView(row.get("version", Long.class),
                        List.of(json.read(row.get("payload", String.class), String[].class))))
                .one().switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::unavailable));
    }

    static String bindingKey(String tenant, DefinitionRef binding) {
        return DefaultCommandExecutor.digest(List.of(tenant, binding.type(), binding.id(), binding.version()));
    }

    static String scopeKey(Scope scope) {
        return DefaultCommandExecutor.digest(List.of(scope.tenantId(), scope.workspaceId()));
    }

    private static RuntimeException unavailable() {
        return ModelAclRules.unavailable();
    }

    private static AdmissionException rejected() {
        return new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE);
    }

    /**
     * 当前派发模型的固定发布证据及同事务出口规则。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 22:12 ✾
     */
    record LockedModel(ModelResource resource, ModelPublications.Release release, ModelPublication publication,
                       AiControlData.EgressPolicyView egress, List<ModelPublication> selectedPublications,
                       ModelDrafts.Credential credential, ResourceAccess access) {
    }

    /**
     * 通过当前工作区选择确认的不可变发布及已锁定的管理资源。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 22:12 ✾
     */
    private record SelectedPublication(ModelPublications.Release release, ModelResourceVersion version, ModelResource resource) {
    }
}
