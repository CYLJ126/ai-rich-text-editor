package com.arte.app.platform.ai;

import com.arte.ai.application.model.ModelDraftChecks;
import com.arte.ai.application.model.ModelPublicationRules;
import com.arte.ai.application.model.ReviewedModelPlanChecks;
import com.arte.ai.config.AiProperties;
import com.arte.ai.pojo.control.*;
import com.arte.ai.pojo.model.ModelDrafts.Credential;
import com.arte.ai.pojo.model.ModelDrafts.Draft;
import com.arte.ai.pojo.model.ModelDrafts.Validation;
import com.arte.ai.pojo.model.ModelPublication;
import com.arte.ai.pojo.model.ModelPublications.Release;
import com.arte.ai.pojo.model.ModelResource;
import com.arte.ai.pojo.model.ModelResourceVersion;
import com.arte.ai.pojo.model.ReviewedModelPlan;
import com.arte.ai.spi.gateway.ModelGateway;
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
import com.arte.core.pojo.platform.*;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.arte.core.constant.platform.PlatformActions.MODEL_PUBLISH;

/**
 * 在同一 R2DBC 事务核验模型发布依据，保存不可变版本、定义来源和发布回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 00:11 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
public final class R2dbcModelPublicationCommands {
    private static final String RESULT_SCHEMA = "model:version:v2";
    private final DatabaseClient database;
    private final R2dbcModelPublicationWriteStore publicationRows;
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
    private final AiProperties infrastructure;
    private final ObjectProvider<ModelGateway> gateways;

    public R2dbcModelPublicationCommands(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                         R2dbcModelAclOperations models, R2dbcModelValidationService validations,
                                         R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox, PlatformIdGenerator ids, PlatformJson json,
                                         @Qualifier("platformWorkspaceClock") Clock clock, AiProperties infrastructure, ObjectProvider<ModelGateway> gateways) {
        this.database = database;
        this.publicationRows = new R2dbcModelPublicationWriteStore(database, json);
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
        if (old.bindingId() != null && !old.bindingId().equals(ModelPublicationRules.family(ref))) {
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
        if (!WorkspaceModelCredentials.matches(model, credential.kind())) throw error(PlatformErrorCodeEnum.INVALID_ARGUMENT);
    }

    private Mono<CommandReceipt<ModelResourceVersion>> preparePublication(Publish command, CommandIdentity identity, String digest,
            LockedModel locked, Draft draft, Credential credential, Validation validation) {
        return models.reviewedCatalog(command.scope()).flatMap(current -> {
            var catalog = current.catalog();
            if (current.tenantOwned() && locked.model().ownership().workspaceId() == null) {
                return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
            }
            return models.availableTemplates(locked.snapshot(), catalog).flatMap(templates -> {
                var template = templates.stream().filter(item -> item.definition().equals(draft.plan().connection()))
                        .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED));
                if (!WorkspaceModelCredentials.custodianApproval(locked.snapshot(), credential)
                        || !WorkspaceModelCredentials.allowsConnection(locked.snapshot(), template, credential.kind())) {
                    return Mono.error(error(PlatformErrorCodeEnum.POLICY_DENIED));
                }
                Instant now = PlatformTimes.businessNow(clock);
                String templateDigest = ReviewedModelConnectionTemplates.templateDigest(template);
                verifyValidation(command, identity, draft, validation, templateDigest, now);
                if (current.version() != command.catalogRevision()) {
                    return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                }
                var gateway = gateways.getIfAvailable();
                String draftPlanDigest = ReviewedModelPlanChecks.digest(draft.plan());
                var plan = catalog.adoptableModelPlans().stream().filter(item -> item.planRef().equals(command.plan()))
                        .filter(item -> ReviewedModelPlanChecks.digest(item).equals(draftPlanDigest)
                                && draft.settings().contextWindowTokens() <= item.contextWindowTokens()
                                && ModelDraftChecks.supportsPlan(gateway, item, template))
                        .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
                var tariff = catalog.rates().stream().filter(item -> item.definition().equals(plan.rate()) && item.toolPerCall() == null)
                        .findFirst().orElseThrow(() -> error(PlatformErrorCodeEnum.INVALID_ARGUMENT));
                RateDefinition rate = new RateDefinition(tariff.definition(), tariff.inputPerMillion(), tariff.outputPerMillion(), null, tariff.image());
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
        String family = ModelPublicationRules.family(ref);
        var binding = ModelPublicationRules.binding(ref, modelVersion);
        var connectionRef = new DefinitionRef("connection", family, binding.version());
        CapabilityDescriptor capability = ReviewedModelPlanChecks.capability(plan, new DefinitionRef("capability", family, binding.version()));
        ResolvedBinding resolved = new ResolvedBinding(binding, capability, connectionRef, draft.plan().remoteModel(),
                plan.image() == null ? draft.settings().contextWindowTokens() : null, rate.definition());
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
                modelVersion, old.createdAt(), old.managementScope(), old.disabledVersions(), modelVersion);
        String operation = ids.nextId();
        return verifyDirectory(scope, publication, catalog).then(models.checkReleaseSharing(locked, release))
                .then(Mono.defer(() -> publicationRows.writeVersion(version, release)))
                .then(Mono.defer(() -> publicationRows.advance(old, updated, scope)))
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
                        ModelPublicationRules.mergeDefinitions(base, all);
                    }).then();
        });
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return ModelPublicationRules.error(code);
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
