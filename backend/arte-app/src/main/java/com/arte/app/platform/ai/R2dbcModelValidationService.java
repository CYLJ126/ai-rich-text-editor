package com.arte.app.platform.ai;

import com.arte.ai.application.model.ModelDraftChecks;
import com.arte.ai.application.model.ReviewedModelPlanChecks;
import com.arte.ai.pojo.control.ConnectionDefinition;
import com.arte.ai.pojo.model.ModelDrafts.*;
import com.arte.ai.spi.gateway.ModelGateway;
import com.arte.ai.spi.model.ModelCredentialCipher;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuple3;
import reactor.util.function.Tuples;

import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static com.arte.app.platform.persistence.PlatformJson.resourceKey;

/**
 * 在响应式事务内持久化模型验证请求、唯一领取和结果，复核当前授权及配置依赖。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 23:32 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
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
                                        if (!WorkspaceModelCredentials.custodianApproval(workspace, credential)) {
                                            return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                                        }
                                        return models.requireReviewedPlan(workspace, draft.settings(), gateway)
                                                .filter(approved -> WorkspaceModelCredentials.allowsConnection(workspace, approved.getT2(), credential.kind()))
                                                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.POLICY_DENIED)))
                                                .flatMap(approved ->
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
                .filter(current -> ref.equals(current.getT1().resource())).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                .thenReturn(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, value,
                        receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<Tuple2<Validation, WorkspaceSnapshot>> currentForRequester(Principal principal, Scope scope, String id) {
        return lockedValidation(scope, id).filter(value -> principal.subjectId().equals(value.requestedBy()))
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)))
                .flatMap(value -> models.requireValidationAccess(principal, scope, value.resource()).map(workspace -> Tuples.of(value, workspace)));
    }

    Mono<Validation> lockedValidation(Scope scope, String id) {
        return database.sql("SELECT resource_key, version, payload FROM arte_ai_model_validation WHERE id = :id FOR UPDATE")
                .bind("id", id).map((row, metadata) -> {
                    var value = json.read(row.get("payload", String.class), Validation.class);
                    if (!scope.equals(value.scope())) {
                        throw error(PlatformErrorCodeEnum.NOT_FOUND);
                    }
                    if (!id.equals(value.id()) || !resourceKey(value.resource()).equals(row.get("resource_key", String.class))
                            || value.version() != row.get("version", Long.class)) {
                        throw error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE);
                    }
                    return value;
                }).one().switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.NOT_FOUND)));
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

    public Mono<Probe> claim(Authentication auth, Scope scope, String id, ModelCredentialCipher cipher, ModelGateway gateway) {
        return forRequester(auth, scope, id, (state, workspace) -> {
            if (state.state() != ValidationState.PENDING) return Mono.empty();
            if (expired(state)) return change(state, ValidationState.STALE, "STALE").then(Mono.empty());
            return currentProbeInputs(state, workspace, gateway, true).flatMap(input -> {
                var credential = input.getT2();
                if (!state.requestedBy().equals(credential.responsibleSubjectId())) {
                    return Mono.error(error(PlatformErrorCodeEnum.ACCESS_DENIED));
                }
                String token = cipher.decrypt(credential, ModelDraftChecks.associatedData(credential));
                var probe = new Probe(input.getT3(), input.getT1().plan().remoteModel(), token);
                return change(state, ValidationState.RUNNING, "RUNNING").thenReturn(probe);
            }).switchIfEmpty(Mono.defer(() -> change(state, ValidationState.STALE, "STALE").then(Mono.empty())));
        });
    }

    public Mono<Validation> complete(Authentication auth, Scope scope, String id, ProbeResult result, ModelGateway gateway) {
        return forRequester(auth, scope, id, (state, workspace) -> {
            if (state.state() != ValidationState.RUNNING) {
                return effective(state, workspace, gateway);
            }
            Mono<Boolean> unchanged = expired(state) ? Mono.just(false) : currentProbeInputs(state, workspace, gateway, true).hasElement();
            return unchanged.flatMap(matches -> matches
                            ? change(state, result.valid() ? ValidationState.SUCCEEDED : ValidationState.FAILED, result.code())
                            : change(state, ValidationState.STALE, "STALE"))
                    .flatMap(next -> {
                        var identity = new CommandIdentity(state.requestedBy(), new CommandScope(scope.tenantId(), scope.workspaceId()),
                                "model:validation:completed", state.id());
                        return effects.appendChange(identity, identity.commandType(), state.id(), PlatformTimes.businessNow(clock),
                                next.version(), ids, outbox, Map.of("resourceId", next.resource().resourceId(), "operationId", state.id()))
                                .thenReturn(next);
                    });
        });
    }

    public Mono<Validation> status(Authentication auth, Scope scope, String id, ModelGateway gateway) {
        return forRequester(auth, scope, id, (validation, workspace) -> effective(validation, workspace, gateway));
    }

    public Mono<List<URI>> networkOrigins() {
        return R2dbcModelDispatchEligibility.egress(database, json, false)
                .map(policy -> policy.origins().stream().map(URI::create).toList());
    }

    private <T> Mono<T> forRequester(Authentication auth, Scope scope, String id, BiFunction<Validation, WorkspaceSnapshot, Mono<T>> work) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(current -> {
            var principal = current.actor().principal();
            return workspaces.lockGovernanceScope(principal, scope).then(currentForRequester(principal, scope, id))
                    .flatMap(locked -> work.apply(locked.getT1(), locked.getT2()));
        }));
    }

    private Mono<Validation> effective(Validation state, WorkspaceSnapshot workspace, ModelGateway gateway) {
        if (state.state() == ValidationState.STALE) return Mono.just(state);
        if (state.state() == ValidationState.SUCCEEDED && !state.publishableAt(PlatformTimes.businessNow(clock))) {
            return change(state, ValidationState.STALE, "VALIDATION_EXPIRED");
        }
        if ((state.state() == ValidationState.PENDING || state.state() == ValidationState.RUNNING) && expired(state)) {
            return change(state, ValidationState.STALE, "STALE");
        }
        // 已完成的成功验证仍按原有效期和依赖核验，方案状态由发布命令单独校验。
        return currentProbeInputs(state, workspace, gateway, state.state() != ValidationState.SUCCEEDED).hasElement().flatMap(matches ->
                matches ? Mono.just(state) : change(state, ValidationState.STALE, "STALE"));
    }

    private Mono<Tuple3<Draft, Credential, ConnectionDefinition>> currentProbeInputs(Validation state, WorkspaceSnapshot workspace,
                                                                                     ModelGateway gateway, boolean requireAdoptable) {
        var scope = state.scope();
        var ref = state.resource();
        return models.currentDraft(scope, ref).filter(draft -> draft.version() == state.draftVersion())
                .flatMap(draft -> models.currentCredential(scope, ref)
                        .filter(credential -> !credential.revoked() && credential.version() == state.credentialVersion()
                                && WorkspaceModelCredentials.custodianApproval(workspace, credential))
                        .flatMap(credential -> models.requireReviewedPlan(workspace, draft.settings(), gateway, requireAdoptable)
                                .filter(approved -> state.planRef().equals(approved.getT1().planRef())
                                        && WorkspaceModelCredentials.allowsConnection(workspace, approved.getT2(), credential.kind())
                                        && state.planDigest().equals(ReviewedModelPlanChecks.digest(approved.getT1()))
                                        && state.templateDigest().equals(ReviewedModelConnectionTemplates.templateDigest(approved.getT2())))
                                .map(approved -> Tuples.of(draft, credential, approved.getT2()))
                                .onErrorResume(PlatformException.class, failure -> failure.getCode() == PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE
                                        ? Mono.error(failure) : Mono.empty())));
    }

    private Mono<Validation> change(Validation state, ValidationState nextState, String code) {
        var next = new Validation(state.id(), state.resource(), state.scope(), state.requestedBy(), state.draftVersion(), state.credentialVersion(),
                state.planRef(), state.planDigest(), state.templateDigest(), nextState, code, state.expiresAt(), PlatformTimes.businessNow(clock),
                Math.incrementExact(state.version()));
        return database.sql("""
                        UPDATE arte_ai_model_validation SET version = :version, payload = :payload WHERE id = :id AND version = :expected
                        """).bind("id", state.id()).bind("expected", state.version()).bind("version", next.version()).bind("payload", json.write(next))
                .fetch().rowsUpdated().filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .thenReturn(next);
    }

    private boolean expired(Validation validation) {
        return !clock.instant().isBefore(validation.expiresAt());
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-preparation");
    }
}
