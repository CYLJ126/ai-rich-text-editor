package com.arte.app.platform.ai;

import com.arte.ainew.application.model.ReviewedModelPlanChecks;
import com.arte.ainew.application.support.AdmissionException;
import com.arte.ainew.common.execution.ExecutionContext;
import com.arte.ainew.infrastructure.http.ChatCompletionsSseProtocolAdapter;
import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.model.ModelDrafts;
import com.arte.ainew.pojo.model.ModelPublication;
import com.arte.ainew.pojo.model.ModelPublications;
import com.arte.ainew.pojo.model.ModelResource;
import com.arte.ainew.pojo.model.ModelResourceVersion;
import com.arte.ainew.pojo.model.ModelSharingPolicy;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.app.platform.ai.R2dbcModelDispatchControl.LockedControl;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.access.ResourceAclSupport;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.access.GrantSourceEnum;
import com.arte.core.pojo.access.ResourceAccess;
import com.arte.core.pojo.access.ResourceGrant;
import com.arte.core.pojo.access.ResourceRef;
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

import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.arte.app.platform.persistence.PlatformJson.resourceGrantSourceKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.MODEL_USE;

/**
 * 锁定派发模型的精确发布、管理资源、使用范围、凭据用途、出口规则与 ACL。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 22:12 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new.enabled", "ai-new-execution.enabled", "ai-new-model-publication.enabled"}, havingValue = "true")
public final class R2dbcModelDispatchEligibility {
    private static final int MAX_PUBLICATIONS = 256;
    private static final int MAX_GRANTS = 10000;

    private final DatabaseClient database;
    private final R2dbcModelDispatchControl control;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final PlatformJson json;
    private final Clock clock;
    private final boolean sharingEnabled;
    private final ObjectProvider<ModelGateway> gateways;

    public R2dbcModelDispatchEligibility(DatabaseClient database, PublicTransactionRunner transactions, R2dbcModelDispatchControl control,
                                         PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock,
                                         @Value("${arte.ai-new-model-sharing.enabled:false}") boolean sharingEnabled,
                                         ObjectProvider<ModelGateway> gateways) {
        this.database = database;
        this.control = control;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.json = json;
        this.clock = clock;
        this.sharingEnabled = sharingEnabled;
        this.gateways = gateways;
    }

    public Mono<ModelPublication> requireUse(ExecutionContext context, ResolvedBinding binding, ConnectionDefinition connection) {
        return control.lock(context).flatMap(facts -> requireUse(facts, binding, connection)).map(LockedModel::publication);
    }

    Mono<LockedModel> requireUse(LockedControl control, ResolvedBinding binding, ConnectionDefinition connection) {
        var scope = control.settings().scope();
        if (!ModelPublications.isResourceBinding(binding.definition())) return Mono.error(rejected());
        return sharing(scope.tenantId()).flatMap(shares -> selectedPublications(control, shares)
                .flatMap(publications -> Mono.justOrEmpty(publications.get(binding.definition()))
                        .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected)).flatMap(selected -> {
                            var release = selected.release();
                            var publication = selected.version().publication();
                            if (!binding.equals(publication.binding()) || !connection.equals(publication.connection())
                                    || binding.capability().availability() != com.arte.ainew.pojo.control.CapabilityDescriptor.Availability.EXECUTABLE
                                    || connection.state() != ConnectionDefinition.State.ENABLED) return Mono.error(rejected());
                            return workspaces.lockGovernanceScope(control.principal(), release.scope())
                                    .then(Mono.defer(() -> selected.resource() == null ? model(release.resource()) : Mono.just(selected.resource())))
                                    .flatMap(resource -> requireCurrent(control, resource, release, publication, shares.get(resource.resource()))
                                            .map(egress -> new LockedModel(resource, release, publication, egress, publications.values().stream()
                                                    .map(value -> value.version().publication()).toList())));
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
                """).bind("scope", scopeKey(scope)).map((row, metadata) -> release(scope, row)).all();
        var shared = sharingEnabled ? database.sql("""
                SELECT p.binding_key, p.resource_key, p.scope_key, p.digest, p.payload FROM arte_ai_model_publication p
                JOIN arte_ai_model_use_scope s ON s.resource_key = p.resource_key
                WHERE s.tenant_id = :tenant AND s.workspace_id = :workspace ORDER BY p.binding_key LIMIT 257 FOR UPDATE
                """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).map((row, metadata) -> release(scope, row)).all()
                : Flux.<ModelPublications.Release>empty();
        return Flux.concat(local, shared).collect(LinkedHashMap<DefinitionRef, ModelPublications.Release>::new, (unique, release) -> {
            var previous = unique.putIfAbsent(release.binding(), release);
            if (previous != null && !previous.equals(release) || unique.size() > MAX_PUBLICATIONS) throw unavailable();
        }).flatMapMany(releases -> Flux.fromIterable(releases.values())).concatMap(release -> {
            Mono<ModelResource> authoritativeResource = sharingEnabled ? model(release.resource()).doOnNext(resource -> {
                var policy = sharing.get(resource.resource());
                if (resource.ownership().workspaceId() == null) {
                    if (policy == null || !resource.managementScope().equals(release.scope()) || !policy.managementScope().equals(release.scope())
                            || !scope.equals(release.scope()) && !policy.workspaceIds().contains(scope.workspaceId())) throw unavailable();
                } else if (!scope.equals(release.scope())) throw unavailable();
            }) : scope.equals(release.scope()) ? Mono.empty() : Mono.error(unavailable());
            return authoritativeResource.singleOptional().flatMap(resource -> {
                boolean enabled = control.settings().models().stream().anyMatch(model ->
                        model.resourceId().equals(release.resource().resourceId()) && model.binding().equals(release.binding()));
                return enabled ? version(release).map(version -> new SelectedPublication(release, version, resource.orElse(null))) : Mono.empty();
            });
        }).collectMap(selected -> selected.release().binding(), selected -> selected, LinkedHashMap::new);
    }

    private ModelPublications.Release release(Scope scope, io.r2dbc.spi.Row row) {
        var release = json.read(row.get("payload", String.class), ModelPublications.Release.class);
        if (!scope.tenantId().equals(release.scope().tenantId())
                || !scopeKey(release.scope()).equals(row.get("scope_key", String.class))
                || !bindingKey(scope.tenantId(), release.binding()).equals(row.get("binding_key", String.class))
                || !resourceKey(release.resource()).equals(row.get("resource_key", String.class))
                || !CanonicalJson.digest(release).equals(row.get("digest", String.class))) throw unavailable();
        return release;
    }

    private Mono<ModelResourceVersion> version(ModelPublications.Release release) {
        String key = bindingKey(release.scope().tenantId(), release.binding());
        return database.sql("""
                SELECT binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload
                FROM arte_ai_model_version WHERE binding_key = :key FOR UPDATE
                """).bind("key", key).map((row, metadata) -> {
            var version = json.read(row.get("payload", String.class), ModelResourceVersion.class);
            if (!key.equals(row.get("binding_key", String.class)) || !row.get("resource_key", String.class).equals(resourceKey(version.resource()))
                    || !release.scope().tenantId().equals(row.get("tenant_id", String.class))
                    || !release.binding().id().equals(row.get("binding_id", String.class))
                    || !release.binding().version().equals(row.get("binding_version", String.class))
                    || !PlatformJson.modelVersionDigest(version).equals(row.get("snapshot_digest", String.class))) throw unavailable();
            return ModelPublicationRuntimeAdapter.requireVersion(release, version);
        }).one().switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::unavailable));
    }

    private Mono<ModelResource> model(ResourceRef ref) {
        return database.sql("""
                SELECT resource_key, tenant_id, resource_id, workspace_id, payload, version
                FROM arte_ai_model_resource WHERE resource_key = :key FOR UPDATE
                """).bind("key", resourceKey(ref)).map((row, metadata) -> {
            var model = json.read(row.get("payload", String.class), ModelResource.class);
            if (!ref.equals(model.resource()) || !resourceKey(ref).equals(row.get("resource_key", String.class))
                    || !ref.tenantId().equals(row.get("tenant_id", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                    || !model.managementScope().workspaceId().equals(row.get("workspace_id", String.class))
                    || model.version() != row.get("version", Long.class)) throw unavailable();
            return model;
        }).one().switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::unavailable));
    }

    private Mono<AiControlData.EgressPolicyView> requireCurrent(LockedControl control, ModelResource model, ModelPublications.Release release,
                                                               ModelPublication publication, ModelSharingPolicy sharing) {
        var scope = control.settings().scope();
        var snapshot = control.workspace();
        var plan = control.catalog().reviewedPlans().stream().filter(value -> value.planRef().equals(release.planRef())).findFirst()
                .orElseThrow(R2dbcModelDispatchEligibility::unavailable);
        var template = control.catalog().connections().stream().filter(value -> value.definition().equals(release.template())).findFirst()
                .orElseThrow(R2dbcModelDispatchEligibility::unavailable);
        if (!ReviewedModelPlanChecks.digest(plan).equals(release.planDigest())) return Mono.error(unavailable());
        var gateway = gateways.getIfAvailable();
        if (model.state() != ModelResource.State.PUBLISHED || !release.scope().equals(model.managementScope())
                || !scope.tenantId().equals(model.ownership().tenantId())
                || !publication.binding().definition().id().equals(model.bindingId())
                || model.ownership().workspaceId() != null && !scope.workspaceId().equals(model.ownership().workspaceId())
                || model.ownership().workspaceId() == null && (sharing == null || !sharing.workspaceIds().contains(scope.workspaceId()))
                || template.state() != ConnectionDefinition.State.ENABLED || control.catalog().disabledConnections().contains(template.definition().id())
                || !ReviewedModelConnectionTemplates.templateDigest(template).equals(release.templateDigest())
                || !ChatCompletionsSseProtocolAdapter.DEFINITION.equals(template.protocol())
                || !snapshot.tenant().policy().rules().connectionRestrictions(template.protocol().id(), template.providerId(), template.endpoint().getHost()).isEmpty()
                || !snapshot.policy().rules().connectionRestrictions(template.protocol().id(), template.providerId(), template.endpoint().getHost()).isEmpty()
                || gateway == null || !gateway.supportsTextChat(publication.binding(), publication.connection())) {
            return Mono.error(rejected());
        }
        return requireGrant(model, control).then(requireCredential(model, release, control, sharing))
                .then(egress()).filter(policy -> HttpEgressPolicy.allows(policy.origins().stream().map(URI::create).toList(), template.endpoint()))
                .switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected));
    }

    private Mono<Void> requireCredential(ModelResource model, ModelPublications.Release release, LockedControl control, ModelSharingPolicy sharing) {
        var ref = release.resource();
        return database.sql("SELECT payload, version FROM arte_ai_model_credential WHERE resource_key = :key FOR UPDATE")
                .bind("key", resourceKey(ref)).map((row, metadata) -> {
                    var credential = json.read(row.get("payload", String.class), ModelDrafts.Credential.class);
                    if (!ref.equals(credential.resource()) || credential.version() != row.get("version", Long.class)) throw unavailable();
                    return credential;
                }).one().filter(credential -> {
                    if (credential.revoked() || credential.version() != release.credentialVersion() || !credential.scope().equals(release.scope())
                            || credential.kind() != release.credentialKind()
                            || credential.kind() != (model.ownership().workspaceId() == null ? ModelDrafts.CredentialKind.TENANT : ModelDrafts.CredentialKind.PERSONAL)
                            || !new DefinitionRef("secret", credential.secret().id(), "v" + credential.version()).equals(release.secret())) return false;
                    String subject = control.principal().subjectId();
                    return credential.responsibleSubjectId().equals(subject)
                            || sharing != null && model.ownership().workspaceId() == null && sharing.credentialVersion() == credential.version()
                            && Objects.equals(sharing.consumers().get(subject), control.workspace().tenant().member().generation());
                }).switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected)).then();
    }

    private Mono<Void> requireGrant(ModelResource model, LockedControl control) {
        var snapshot = control.workspace();
        if (ResourceAclSupport.policy(MODEL_USE, snapshot, false) != AccessReasonEnum.ALLOWED) return Mono.error(rejected());
        var ref = model.resource();
        String key = resourceKey(ref);
        return database.sql("""
                SELECT resource_key, tenant_id, workspace_id, resource_id, resource_type, acl_version, payload
                FROM arte_platform_resource_access WHERE resource_key = :key FOR UPDATE
                """).bind("key", key).map((row, metadata) -> {
            var acl = json.read(row.get("payload", String.class), ResourceAccess.class);
            if (!ref.equals(acl.resource()) || !model.ownership().equals(acl.ownership()) || !key.equals(row.get("resource_key", String.class))
                    || !ref.tenantId().equals(row.get("tenant_id", String.class)) || !ref.resourceId().equals(row.get("resource_id", String.class))
                    || !ref.type().value().equals(row.get("resource_type", String.class))
                    || !Objects.equals(acl.ownership().workspaceId(), row.get("workspace_id", String.class))
                    || acl.aclVersion() != row.get("acl_version", Long.class)) throw unavailable();
            return acl;
        }).one().switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::rejected)).flatMap(acl -> database.sql("""
                SELECT id, resource_key, source_identity_digest, payload, version FROM arte_platform_resource_grant
                WHERE resource_key = :key ORDER BY id LIMIT :limit FOR UPDATE
                """).bind("key", key).bind("limit", MAX_GRANTS + 1).map((row, metadata) -> {
            var grant = json.read(row.get("payload", String.class), ResourceGrant.class);
            if (!ref.equals(grant.resource()) || !key.equals(row.get("resource_key", String.class))
                    || !grant.id().equals(row.get("id", String.class)) || grant.version() != row.get("version", Long.class)
                    || !resourceGrantSourceKey(grant).equals(row.get("source_identity_digest", String.class))) throw unavailable();
            return grant;
        }).all().collectList().flatMap(grants -> {
            if (grants.size() > MAX_GRANTS) return Mono.error(unavailable());
            return grants.stream().anyMatch(grant -> MODEL_USE.equals(grant.action()) && grant.source() != GrantSourceEnum.COLLECTION
                    && ResourceAclSupport.matches(grant, acl, snapshot, clock.instant())) ? Mono.empty() : Mono.error(rejected());
        }));
    }

    private Mono<AiControlData.EgressPolicyView> egress() {
        return database.sql("SELECT version, payload FROM arte_ai_model_egress_policy WHERE id = 1 FOR SHARE").map((row, metadata) ->
                new AiControlData.EgressPolicyView(row.get("version", Long.class), List.of(json.read(row.get("payload", String.class), String[].class))
                        .stream().map(URI::create).map(HttpEgressPolicy::normalizeOrigin).map(URI::toASCIIString).toList()))
                .one().switchIfEmpty(Mono.error(R2dbcModelDispatchEligibility::unavailable));
    }

    private static String bindingKey(String tenant, DefinitionRef binding) {
        return DefaultCommandExecutor.digest(List.of(tenant, binding.type(), binding.id(), binding.version()));
    }

    private static String scopeKey(Scope scope) {
        return DefaultCommandExecutor.digest(List.of(scope.tenantId(), scope.workspaceId()));
    }

    private static RuntimeException unavailable() {
        return PlatformModelAclAccess.unavailable();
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
                       AiControlData.EgressPolicyView egress, List<ModelPublication> selectedPublications) {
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
