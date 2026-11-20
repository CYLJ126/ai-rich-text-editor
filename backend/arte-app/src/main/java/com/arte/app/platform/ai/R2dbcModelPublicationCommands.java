package com.arte.app.platform.ai;

import com.arte.ainew.application.model.DefaultModelPublicationService;
import com.arte.ainew.application.model.ModelDraftChecks;
import com.arte.ainew.application.model.ReviewedModelPlanChecks;
import com.arte.ainew.config.NewAiProperties;
import com.arte.ainew.infrastructure.control.ControlDefinitionChecks;
import com.arte.ainew.pojo.control.CapabilityDescriptor;
import com.arte.ainew.pojo.control.ConnectionDefinition;
import com.arte.ainew.pojo.control.ControlConfiguration;
import com.arte.ainew.pojo.control.RateDefinition;
import com.arte.ainew.pojo.control.ResolvedBinding;
import com.arte.ainew.pojo.model.ModelDrafts.Credential;
import com.arte.ainew.pojo.model.ModelDrafts.CredentialKind;
import com.arte.ainew.pojo.model.ModelDrafts.Draft;
import com.arte.ainew.pojo.model.ModelDrafts.Validation;
import com.arte.ainew.pojo.model.ModelPublication;
import com.arte.ainew.pojo.model.ModelPublications.Release;
import com.arte.ainew.pojo.model.ModelResource;
import com.arte.ainew.pojo.model.ModelResourceVersion;
import com.arte.ainew.pojo.model.ReviewedModelPlan;
import com.arte.ainew.spi.gateway.ModelGateway;
import com.arte.app.platform.ai.R2dbcModelAclOperations.LockedModel;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.serialize.CanonicalJson;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static com.arte.app.platform.ai.R2dbcModelDispatchEligibility.bindingKey;
import static com.arte.app.platform.ai.R2dbcModelDispatchEligibility.scopeKey;
import static com.arte.app.platform.persistence.PlatformJson.resourceKey;
import static com.arte.core.constant.platform.PlatformActions.MODEL_PUBLISH;

/**
 * 在同一 R2DBC 事务核验模型发布依据，保存不可变版本、定义来源和发布回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 00:11 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new-model-publication", name = "enabled", havingValue = "true")
public final class R2dbcModelPublicationCommands {
    private static final String RESULT_SCHEMA = "model:version:v2";
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcModelAclOperations models;
    private final R2dbcModelValidationService validations;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcResourceAcl effects;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final PlatformJson json;
    private final Clock clock;
    private final NewAiProperties infrastructure;
    private final ObjectProvider<ModelGateway> gateways;

    public R2dbcModelPublicationCommands(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                         R2dbcModelAclOperations models, R2dbcModelValidationService validations,
                                         R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox, PlatformIdGenerator ids, PlatformJson json,
                                         @Qualifier("platformWorkspaceClock") Clock clock, NewAiProperties infrastructure, ObjectProvider<ModelGateway> gateways) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.models = models;
        this.validations = validations;
        this.receipts = receipts;
        this.effects = new R2dbcResourceAcl(database, json, clock);
        this.outbox = outbox;
        this.ids = ids;
        this.json = json;
        this.clock = clock;
        this.infrastructure = infrastructure;
        this.gateways = gateways;
    }

    public Mono<CommandReceipt<ModelResourceVersion>> publish(Authentication auth, Publish command) {
        var ref = command.resource();
        var scope = command.scope();
        var meta = command.meta();
        String digest = DefaultCommandExecutor.digest(List.of(ref.resourceId(), Long.toString(command.expectedVersion()),
                Long.toString(command.draftVersion()), Long.toString(command.credentialVersion()), command.validationId(),
                command.plan().type(), command.plan().id(), command.plan().version(), Long.toString(command.catalogRevision())));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:publish", meta.operationKey());
            var authorized = workspaces.currentSnapshot(principal, scope).flatMap(snapshot -> models.lockModel(scope, ref, snapshot))
                    .flatMap(locked -> models.requireModelAction(locked, MODEL_PUBLISH).thenReturn(locked));
            return workspaces.lockGovernanceScope(principal, scope).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replay(stored, digest, command, authorized))
                    .switchIfEmpty(Mono.defer(() -> authorized.flatMap(locked -> prepare(command, identity, digest, locked))));
        }));
    }

    private Mono<CommandReceipt<ModelResourceVersion>> replay(StoredCommandReceipt stored, String digest, Publish command,
                                                                Mono<LockedModel> authorized) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, command.meta().traceId()));
        }
        var receipt = stored.receipt();
        if (!RESULT_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof ModelResourceVersion saved) || !command.resource().equals(saved.resource())) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return authorized.flatMap(locked -> models.storedManagementRelease(command.scope(), saved.publication().binding().definition())
                        .filter(release -> command.resource().equals(release.resource()))
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                        .flatMap(release -> models.checkReleaseSharing(locked, release).then(models.lockedPublicationVersion(release))))
                .filter(saved::equals).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, saved,
                        receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<ModelResourceVersion>> prepare(Publish command, CommandIdentity identity, String digest, LockedModel locked) {
        var old = locked.model();
        var ref = command.resource();
        var scope = command.scope();
        if (old.version() != command.expectedVersion()) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
        if (old.bindingId() != null && !old.bindingId().equals(DefaultModelPublicationService.family(ref))) {
            return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
        }
        return models.currentDraft(scope, ref).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .flatMap(draft -> models.currentCredential(scope, ref).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                        .flatMap(credential -> {
                            verifyCredential(command, identity, old, draft, credential);
                            return validations.lockedValidation(scope, command.validationId()).flatMap(validation ->
                                    preparePublication(command, identity, digest, locked, draft, credential, validation));
                        }));
    }

    private static void verifyCredential(Publish command, CommandIdentity identity, ModelResource model, Draft draft, Credential credential) {
        if (draft.version() != command.draftVersion() || credential.version() != command.credentialVersion()) {
            throw error(PlatformErrorCodeEnum.VERSION_CONFLICT);
        }
        if (credential.revoked() || !identity.actorSubjectId().equals(credential.responsibleSubjectId())) {
            throw error(PlatformErrorCodeEnum.ACCESS_DENIED);
        }
        var kind = model.ownership().workspaceId() == null ? CredentialKind.TENANT : CredentialKind.PERSONAL;
        if (credential.kind() != kind) throw error(PlatformErrorCodeEnum.INVALID_ARGUMENT);
    }

    private Mono<CommandReceipt<ModelResourceVersion>> preparePublication(Publish command, CommandIdentity identity, String digest,
            LockedModel locked, Draft draft, Credential credential, Validation validation) {
        return models.reviewedCatalog().flatMap(current -> {
            var catalog = current.getT2();
            return models.availableTemplates(locked.snapshot(), catalog).flatMap(templates -> {
                var template = templates.stream().filter(item -> item.definition().equals(draft.plan().connection()))
                        .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED));
                Instant now = PlatformTimes.businessNow(clock);
                String templateDigest = ReviewedModelConnectionTemplates.templateDigest(template);
                verifyValidation(command, identity, draft, validation, templateDigest, now);
                if (current.getT1() != command.catalogRevision()) {
                    return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                }
                var gateway = gateways.getIfAvailable();
                String draftPlanDigest = ReviewedModelPlanChecks.digest(draft.plan());
                var plan = catalog.reviewedPlans().stream().filter(item -> item.planRef().equals(command.plan()))
                        .filter(item -> ReviewedModelPlanChecks.digest(item).equals(draftPlanDigest)
                                && draft.settings().contextWindowTokens() <= item.contextWindowTokens()
                                && ModelDraftChecks.supportsPlan(gateway, item, template))
                        .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
                var tariff = catalog.rates().stream().filter(item -> item.definition().equals(plan.rate()) && item.toolPerCall() == null)
                        .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
                var rate = new RateDefinition(tariff.definition(), tariff.inputPerMillion(), tariff.outputPerMillion(), null);
                return save(command, identity, digest, locked, draft, credential, plan, template, templateDigest, rate, catalog, now);
            });
        });
    }

    private static void verifyValidation(Publish command, CommandIdentity identity, Draft draft, Validation validation, String templateDigest, Instant now) {
        if (!validation.resource().equals(command.resource()) || !validation.requestedBy().equals(identity.actorSubjectId())
                || !validation.publishableAt(now) || validation.draftVersion() != command.draftVersion()
                || validation.credentialVersion() != command.credentialVersion() || !validation.templateDigest().equals(templateDigest)
                || !validation.planRef().equals(command.plan()) || !draft.settings().planRef().equals(command.plan())
                || !validation.planDigest().equals(ReviewedModelPlanChecks.digest(draft.plan()))) {
            throw error(PlatformErrorCodeEnum.VERSION_CONFLICT);
        }
    }

    private Mono<CommandReceipt<ModelResourceVersion>> save(Publish command, CommandIdentity identity, String digest, LockedModel locked,
            Draft draft, Credential credential, ReviewedModelPlan plan, ConnectionDefinition template, String templateDigest,
            RateDefinition rate, AiControlData.Catalog catalog, Instant now) {
        var old = locked.model();
        var ref = old.resource();
        var scope = command.scope();
        long modelVersion = Math.incrementExact(old.version());
        String family = DefaultModelPublicationService.family(ref);
        var binding = DefaultModelPublicationService.binding(ref, modelVersion);
        var connectionRef = new DefinitionRef("connection", family, binding.version());
        var capability = new CapabilityDescriptor(new DefinitionRef("capability", family, binding.version()), CapabilityDescriptor.Kind.GENERATION,
                ControlDefinitionChecks.INPUT_SCHEMA, ControlDefinitionChecks.OUTPUT_SCHEMA, plan.features(), CapabilityDescriptor.SideEffect.READ_ONLY,
                CapabilityDescriptor.Availability.EXECUTABLE);
        var resolved = new ResolvedBinding(binding, capability, connectionRef, draft.plan().remoteModel(), draft.settings().contextWindowTokens(), rate.definition());
        var secret = new DefinitionRef("secret", credential.secret().id(), "v" + credential.version());
        String endpoint = template.endpoint().toASCIIString().replaceAll("/+$", "");
        if (endpoint.endsWith("/chat/completions")) {
            endpoint = endpoint.substring(0, endpoint.length() - "/chat/completions".length());
        }
        var connection = new ConnectionDefinition(connectionRef, template.providerId(), template.protocol(), URI.create(endpoint), secret, template.state(),
                template.connectTimeout(), template.responseTimeout(), template.maxResponseBytes());
        var publication = new ModelPublication(ModelPublication.Source.RESOURCE, command.catalogRevision(), infrastructure.releaseRef(),
                resolved, connection, rate, plan.planRef(), credential.kind());
        var version = new ModelResourceVersion(ref, publication, identity.actorSubjectId(), now);
        var release = new Release(ref, scope, binding, plan.planRef(), template.definition(), templateDigest, ReviewedModelPlanChecks.digest(plan),
                credential.kind(), command.catalogRevision(), draft.version(), credential.version(), secret, command.validationId(),
                draft.settings().maxOutputTokens(), identity.actorSubjectId(), now);
        var updated = new ModelResource(ref, old.ownership(), draft.name(), old.createdBy(), ModelResource.State.PUBLISHED, binding.id(),
                modelVersion, old.createdAt(), old.managementScope());
        String operation = ids.nextId();
        return verifyDirectory(scope, publication, catalog).then(models.checkReleaseSharing(locked, release))
                .then(Mono.defer(() -> writeVersion(version, release)))
                .then(Mono.defer(() -> changed(database.sql("""
                        UPDATE arte_ai_model_resource SET version = :version, payload = :payload
                        WHERE resource_key = :key AND tenant_id = :tenant AND workspace_id = :workspace
                          AND resource_id = :id AND version = :expected
                        """).bind("version", modelVersion).bind("payload", json.write(updated)).bind("key", resourceKey(ref))
                        .bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId()).bind("id", ref.resourceId())
                        .bind("expected", old.version()))))
                .then(Mono.defer(() -> effects.publishChange(locked.root(), locked.snapshot(), identity, "model:published", operation,
                        PlatformTimes.businessNow(clock), modelVersion, ids, outbox,
                        Map.of("resourceId", ref.resourceId(), "bindingId", binding.id(), "bindingVersion", binding.version(), "operationId", operation))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, RESULT_SCHEMA, digest, operation, now, version, modelVersion)));
    }

    private Mono<Void> verifyDirectory(Scope scope, ModelPublication candidate, AiControlData.Catalog catalog) {
        return models.scopePublications(scope).flatMap(releases -> {
            if (releases.size() > 256) return Mono.error(new IllegalStateException("Personal publication limit exceeded"));
            if (releases.size() == 256) return Mono.error(error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
            return Flux.fromIterable(releases).concatMap(models::lockedPublicationVersion, 1)
                    .map(ModelResourceVersion::publication).collectList().doOnNext(existing -> {
                        var all = new ArrayList<>(existing);
                        all.add(candidate);
                        var base = new ControlConfiguration(false, infrastructure.releaseRef(), null,
                                List.of(), List.of(), List.of(), List.of(), catalog.rates(), List.of());
                        DefaultModelPublicationService.mergeDefinitions(base, all);
                    }).then();
        });
    }

    private Mono<Void> writeVersion(ModelResourceVersion version, Release release) {
        var ref = version.resource();
        var binding = release.binding();
        String modelKey = resourceKey(ref);
        String key = bindingKey(ref.tenantId(), binding);
        var definitions = version.publication().definitionDigests().entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<DefinitionRef, String> item) -> item.getKey().type())
                        .thenComparing(item -> item.getKey().id()).thenComparing(item -> item.getKey().version())).toList();
        int source = version.publication().source().code();
        return Flux.fromIterable(definitions).concatMap(entry -> registerDefinition(entry.getKey(), entry.getValue(), source), 1).then()
                .then(Mono.defer(() -> changed(database.sql("""
                        INSERT INTO arte_ai_model_version (binding_key, resource_key, tenant_id, binding_id, binding_version, snapshot_digest, payload)
                        VALUES (:key, :model, :tenant, :binding, :version, :digest, :payload)
                        """).bind("key", key).bind("model", modelKey).bind("tenant", ref.tenantId()).bind("binding", binding.id())
                        .bind("version", binding.version()).bind("digest", PlatformJson.modelVersionDigest(version)).bind("payload", json.write(version)))))
                .then(Mono.defer(() -> changed(database.sql("""
                        INSERT INTO arte_ai_model_publication (binding_key, scope_key, resource_key, digest, payload)
                        VALUES (:key, :scope, :model, :digest, :payload)
                        """).bind("key", key).bind("scope", scopeKey(release.scope())).bind("model", modelKey)
                        .bind("digest", CanonicalJson.digest(release)).bind("payload", json.write(release)))));
    }

    private Mono<Void> registerDefinition(DefinitionRef ref, String digest, int source) {
        String key = DefaultCommandExecutor.digest(List.of(ref.type(), ref.id(), ref.version()));
        return database.sql("""
                        INSERT INTO arte_ai_model_definition_source (definition_key, definition_type, definition_id, definition_version, source, content_digest)
                        VALUES (:key, :type, :id, :version, :source, :digest)
                        """).bind("key", key).bind("type", ref.type()).bind("id", ref.id()).bind("version", ref.version())
                .bind("source", source).bind("digest", digest).fetch().rowsUpdated().filter(rows -> rows == 1)
                .onErrorResume(DuplicateKeyException.class, duplicate -> database.sql("""
                        SELECT definition_type, definition_id, definition_version, source, content_digest
                        FROM arte_ai_model_definition_source WHERE definition_key = :key FOR UPDATE
                        """).bind("key", key).map((row, metadata) -> ref.type().equals(row.get("definition_type", String.class))
                                && ref.id().equals(row.get("definition_id", String.class)) && ref.version().equals(row.get("definition_version", String.class))
                                && digest.equals(row.get("content_digest", String.class))
                                && (!"binding".equals(ref.type()) || Integer.valueOf(source).equals(row.get("source", Integer.class))))
                        .one().filter(Boolean::booleanValue).map(compatible -> 1L))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.IDENTITY_CONFLICT))).then();
    }

    private static Mono<Void> changed(DatabaseClient.GenericExecuteSpec statement) {
        return statement.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, duplicate -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)).then();
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return DefaultModelPublicationService.error(code);
    }

    /**
     * 固定发布请求使用的资源、草稿、凭据、验证和审核目录版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 00:11 ✾
     */
    public record Publish(CommandMeta meta, Scope scope, ResourceRef resource, long expectedVersion, long draftVersion,
                          long credentialVersion, String validationId, DefinitionRef plan, long catalogRevision) {
    }
}
