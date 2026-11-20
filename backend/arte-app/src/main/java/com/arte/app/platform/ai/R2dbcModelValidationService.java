package com.arte.app.platform.ai;

import com.arte.ainew.application.model.ReviewedModelPlanChecks;
import com.arte.ainew.pojo.model.ModelDrafts.Validation;
import com.arte.ainew.pojo.model.ModelDrafts.ValidationState;
import com.arte.ainew.spi.gateway.ModelGateway;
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
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static com.arte.app.platform.persistence.PlatformJson.resourceKey;

/**
 * 在响应式事务内核验验证请求的授权、草稿和凭据代次，并持久化可恢复的受理记录。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 23:32 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte", name = {"ai-new-model-management.enabled", "ai-new.enabled", "platform.identity.enabled",
        "platform.persistence.enabled", "platform.workspace.enabled"}, havingValue = "true")
public final class R2dbcModelValidationService {
    private static final String RESULT_SCHEMA = "model:validation:v1";
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcWorkspaceAccessStore workspaces;
    private final R2dbcModelAclOperations models;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcResourceAcl effects;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final PlatformJson json;
    private final Clock clock;

    public R2dbcModelValidationService(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcModelAclOperations models, R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox,
                                       PlatformIdGenerator ids, PlatformJson json, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.workspaces = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
        this.models = models;
        this.receipts = receipts;
        this.effects = new R2dbcResourceAcl(database, json, clock);
        this.outbox = outbox;
        this.ids = ids;
        this.json = json;
        this.clock = clock;
    }

    public Mono<CommandReceipt<Validation>> request(Authentication auth, CommandMeta meta, Scope scope, ResourceRef ref,
                                                     long draftVersion, long credentialVersion, ModelGateway gateway) {
        String digest = DefaultCommandExecutor.digest(List.of(ref.resourceId(), Long.toString(draftVersion), Long.toString(credentialVersion)));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                    "model:draft:validate", meta.operationKey());
            return workspaces.lockGovernanceScope(principal, scope).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replay(stored, digest, meta, principal, scope, ref))
                    .switchIfEmpty(Mono.defer(() -> models.requireValidationAccess(principal, scope, ref).flatMap(workspace ->
                            models.currentDraft(scope, ref).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                                    .flatMap(draft -> models.responsibleCredential(scope, ref, principal.subjectId()).flatMap(credential -> {
                                        if (credential.revoked()) return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                                        if (draft.version() != draftVersion || credential.version() != credentialVersion) {
                                            return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                                        }
                                        return models.requireReviewedPlan(workspace, draft.settings(), gateway).flatMap(approved ->
                                                accept(identity, digest, scope, ref, draftVersion, credentialVersion,
                                                        draft.settings().planRef(), ReviewedModelPlanChecks.digest(approved.getT1()),
                                                        ReviewedModelConnectionTemplates.templateDigest(approved.getT2())));
                                    })))));
        }));
    }

    private Mono<CommandReceipt<Validation>> replay(StoredCommandReceipt stored, String digest, CommandMeta meta, Principal principal,
                                                    Scope scope, ResourceRef ref) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!RESULT_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Validation value) || !ref.equals(value.resource()) || !scope.equals(value.scope())
                || value.version() != receipt.resultVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return currentForRequester(principal, scope, value.id())
                .filter(current -> ref.equals(current.resource())).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                        receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<Validation> currentForRequester(Principal principal, Scope scope, String id) {
        return database.sql("SELECT resource_key, version, payload FROM arte_ai_model_validation WHERE id = :id FOR UPDATE")
                .bind("id", id).map((row, metadata) -> {
                    var value = json.read(row.get("payload", String.class), Validation.class);
                    if (!scope.equals(value.scope()) || !principal.subjectId().equals(value.requestedBy())) {
                        throw error(PlatformErrorCodeEnum.NOT_FOUND);
                    }
                    if (!id.equals(value.id()) || !resourceKey(value.resource()).equals(row.get("resource_key", String.class))
                            || value.version() != row.get("version", Long.class)) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    return value;
                }).one().switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .flatMap(value -> models.requireValidationAccess(principal, scope, value.resource()).thenReturn(value));
    }

    private Mono<CommandReceipt<Validation>> accept(CommandIdentity identity, String digest, Scope scope, ResourceRef ref,
                                                     long draftVersion, long credentialVersion,
                                                     DefinitionRef plan, String planDigest, String templateDigest) {
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        var value = new Validation(ids.nextId(), ref, scope, identity.actorSubjectId(), draftVersion, credentialVersion,
                plan, planDigest, templateDigest, ValidationState.PENDING, "PENDING", accepted.plusSeconds(30), null, 0);
        return database.sql("""
                        INSERT INTO arte_ai_model_validation (id, resource_key, version, payload) VALUES (:id, :key, 0, :payload)
                        """).bind("id", value.id()).bind("key", resourceKey(ref)).bind("payload", json.write(value))
                .fetch().rowsUpdated().filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, failure -> error(PlatformErrorCodeEnum.VERSION_CONFLICT))
                .then(Mono.defer(() -> effects.appendChange(identity, "model:validation:requested", operation, PlatformTimes.businessNow(clock),
                        value.version(), ids, outbox, Map.of("resourceId", ref.resourceId(), "operationId", operation))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, RESULT_SCHEMA, digest, operation, accepted, value, value.version())));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-preparation");
    }
}
