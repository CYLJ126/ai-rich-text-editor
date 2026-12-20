package com.arte.app.platform.ai;

import com.arte.app.platform.identity.R2dbcCurrentOperations;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.persistence.R2dbcResourceAcl;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.reference.DefinitionRef;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import com.arte.core.utils.platform.PlatformChecks;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "arte.ai", name = "enabled", havingValue = "true")
public final class R2dbcLegacyModelRetirement {
    public static final String RESULT_SCHEMA = "ai:legacy-model-retirement:v1";
    private static final String TENANT_PLAN_VERSION = "^v[1-9][0-9]*-t-[0-9a-f]{64}$";
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCurrentOperations operations;
    private final R2dbcCommandReceiptStore receipts;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final R2dbcResourceAcl effects;
    private final Clock clock;

    public R2dbcLegacyModelRetirement(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
            R2dbcCommandReceiptStore receipts, PublicOutboxStore outbox, PlatformIdGenerator ids, PlatformJson json,
            @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.operations = new R2dbcCurrentOperations(database);
        this.receipts = receipts;
        this.outbox = outbox;
        this.ids = ids;
        this.effects = new R2dbcResourceAcl(database, json, clock);
        this.clock = clock;
    }

    public record State(long version, boolean retired) {
    }

    public record Preview(State state, long legacySelections, long openCutovers, long legacyInFlight) {
        boolean ready() {
            return legacySelections == 0 && openCutovers == 0 && legacyInFlight == 0;
        }
    }

    public Mono<Preview> preview(Authentication auth) {
        return transactions.required(() -> authorize(auth).then(read(database, true)).flatMap(this::inventory));
    }

    public Mono<CommandReceipt<State>> retire(Authentication auth, CommandMeta meta, long expected, String approvalReference) {
        PlatformChecks.id(approvalReference, "approvalReference");
        PlatformChecks.version(expected, "expectedVersion");
        var digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected), approvalReference));
        return transactions.required(() -> authorize(auth).flatMap(subject -> {
            var identity = new CommandIdentity(subject, new CommandScope(null, null), "ai:legacy-model:retire", meta.operationKey());
            return database.sql("SELECT version, retired FROM arte_ai_legacy_model_retirement WHERE id = 1 FOR UPDATE")
                    .map((row, metadata) -> state(row)).one().switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)))
                    .flatMap(current -> receipts.findCurrent(identity).flatMap(stored -> {
                        if (!digest.equals(stored.requestDigest())) return Mono.error(error(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT));
                        var saved = stored.receipt();
                        if (!RESULT_SCHEMA.equals(stored.resultSchema()) || saved.status() != CommandStatusEnum.APPLIED
                                || !(saved.value() instanceof State result) || !result.equals(current) || result.version() != saved.resultVersion()) {
                            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
                        }
                        return Mono.just(new CommandReceipt<>(saved.operationId(), saved.status(), CommandDeliveryEnum.REPLAYED, result,
                                result.version(), saved.acceptedAt(), saved.completedAt()));
                    }).switchIfEmpty(Mono.defer(() -> {
                        if (current.retired() || current.version() != expected) return Mono.error(error(PlatformErrorCodeEnum.VERSION_CONFLICT));
                        return inventory(current).filter(Preview::ready)
                                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.POLICY_DENIED)))
                                .then(Mono.defer(() -> apply(identity, digest, expected, approvalReference)));
                    })));
        }));
    }

    private Mono<String> authorize(Authentication auth) {
        return identities.requireCurrentActor(auth).flatMap(actor ->
                operations.permitted(actor.accountName(), R2dbcAiConfigurationService.CATALOG_OPERATIONS).filter(Boolean::booleanValue)
                        .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED)))
                        .thenReturn(actor.actor().principal().subjectId()));
    }

    private Mono<Preview> inventory(State current) {
        return database.sql("""
                        SELECT COUNT(*) FROM arte_ai_workspace_configuration cfg
                        JOIN JSON_TABLE(cfg.payload, '$.models[*]' COLUMNS (
                            binding_id varchar(256) PATH '$.binding.id',
                            binding_version varchar(256) PATH '$.binding.version')) selection
                        LEFT JOIN arte_ai_model_version v ON v.tenant_id = cfg.tenant_id
                            AND v.binding_id = selection.binding_id COLLATE utf8mb4_bin
                            AND v.binding_version = selection.binding_version COLLATE utf8mb4_bin
                        WHERE JSON_UNQUOTE(JSON_EXTRACT(cfg.payload, '$.enabled')) = 'true'
                          AND NOT COALESCE(REGEXP_LIKE(JSON_UNQUOTE(JSON_EXTRACT(v.payload, '$.publication.planRef.version')), :tenantPlan, 'c'), FALSE)
                        """).bind("tenantPlan", TENANT_PLAN_VERSION).mapValue(Long.class).one().flatMap(selected ->
                database.sql("""
                        SELECT COUNT(*) FROM arte_ai_workspace_model_cutover
                        WHERE JSON_UNQUOTE(JSON_EXTRACT(payload, '$.state')) IN ('FROZEN','SWITCHED')
                        """).mapValue(Long.class).one().flatMap(open ->
                database.sql("""
                        SELECT COUNT(*) FROM arte_ai_invocation i
                        JOIN JSON_TABLE(i.workspace_snapshot, '$.body' COLUMNS (
                            tenant_id varchar(256) PATH '$.request.context.authorization.tenantId',
                            binding_id varchar(256) PATH '$.request.binding.id',
                            binding_version varchar(256) PATH '$.request.binding.version',
                            invocation_state varchar(32) PATH '$.state')) invocation
                        LEFT JOIN arte_ai_model_version v ON v.tenant_id = invocation.tenant_id COLLATE utf8mb4_bin
                            AND v.binding_id = invocation.binding_id COLLATE utf8mb4_bin
                            AND v.binding_version = invocation.binding_version COLLATE utf8mb4_bin
                        WHERE invocation.invocation_state IN ('ACCEPTED','WAITING_APPROVAL','QUEUED','RUNNING')
                          AND (v.binding_key IS NOT NULL OR REGEXP_LIKE(invocation.binding_id, '^resource-[a-f0-9]{64}$', 'c'))
                          AND NOT COALESCE(REGEXP_LIKE(JSON_UNQUOTE(JSON_EXTRACT(v.payload, '$.publication.planRef.version')), :tenantPlan, 'c'), FALSE)
                        """).bind("tenantPlan", TENANT_PLAN_VERSION).mapValue(Long.class).one()
                        .map(inFlight -> new Preview(current, selected, open, inFlight))));
    }

    private Mono<CommandReceipt<State>> apply(CommandIdentity identity, String digest, long expected, String approvalReference) {
        var result = new State(Math.incrementExact(expected), true);
        var at = PlatformTimes.businessNow(clock);
        var operation = ids.nextId();
        return R2dbcWorkspaceAiGovernance.writeOne(database.sql("""
                        UPDATE arte_ai_legacy_model_retirement SET version = :version, retired = TRUE
                        WHERE id = 1 AND version = :expected AND retired = FALSE
                        """).bind("expected", expected).bind("version", result.version()))
                .then(Mono.defer(() -> effects.appendChange(identity, identity.commandType(), operation, at, result.version(), ids, outbox,
                        Map.of("approvalReference", approvalReference))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, RESULT_SCHEMA, digest, operation, at, result, result.version())));
    }

    static Mono<State> read(DatabaseClient database, boolean lock) {
        return database.sql("SELECT version, retired FROM arte_ai_legacy_model_retirement WHERE id = 1" + (lock ? " FOR SHARE" : ""))
                .map((row, metadata) -> state(row)).one()
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE)));
    }

    static Mono<Boolean> allowsUse(DatabaseClient database, PlatformJson json, Scope scope, DefinitionRef binding) {
        return read(database, true).flatMap(state -> state.retired() ? Mono.just(false)
                : R2dbcWorkspaceModelCutover.current(database, json, scope)
                        .map(cutover -> !cutover.deniesLegacy(binding)).defaultIfEmpty(true));
    }

    private static State state(io.r2dbc.spi.Row row) {
        return new State(row.get("version", Long.class), Boolean.TRUE.equals(row.get("retired", Boolean.class)));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "legacy-model-retirement");
    }
}
