package com.arte.app.platform.ai;

import com.arte.ainew.infrastructure.http.HttpEgressPolicy;
import com.arte.app.platform.ai.AiControlData.CatalogView;
import com.arte.app.platform.ai.AiControlData.EgressPolicyView;
import com.arte.app.platform.ai.DatabaseAiControlService.ConfigurationCapabilities;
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
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.net.URI;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static com.arte.app.platform.ai.DatabaseAiControlService.MANAGE_EGRESS;

/**
 * 通过 R2DBC 核验平台 AI 配置权限并管理模型出口策略。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/21 00:35 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.ai-new", name = "enabled", havingValue = "true")
public final class R2dbcAiConfigurationService {
    private static final String EGRESS_RESULT = "ai:egress:view:v1";
    private static final CommandScope PLATFORM_SCOPE = new CommandScope(null, null);
    private static final List<String> CATALOG_OPERATIONS = List.of("admin", "aiConfiguration:manage");
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCurrentOperations operations;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcResourceAcl effects;
    private final PublicOutboxStore outbox;
    private final PlatformIdGenerator ids;
    private final PlatformJson json;
    private final Clock clock;

    public R2dbcAiConfigurationService(DatabaseClient database, PublicTransactionRunner transactions,
                                        R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                        PublicOutboxStore outbox, PlatformIdGenerator ids, PlatformJson json,
                                        @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.operations = new R2dbcCurrentOperations(database);
        this.receipts = receipts;
        this.effects = new R2dbcResourceAcl(database, json, clock);
        this.outbox = outbox;
        this.ids = ids;
        this.json = json;
        this.clock = clock;
    }

    public Mono<ConfigurationCapabilities> capabilities(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                operations.permitted(actor.accountName(), CATALOG_OPERATIONS).flatMap(catalog ->
                        operations.permitted(actor.accountName(), MANAGE_EGRESS)
                                .map(egress -> new ConfigurationCapabilities(true, catalog, catalog, catalog, egress)))));
    }

    public Mono<CatalogView> catalog(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireCatalog(actor.accountName()).then(currentCatalog())));
    }

    public Mono<Tuple2<CatalogView, List<String>>> connections(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireCatalog(actor.accountName()).then(currentCatalog()).flatMap(catalog ->
                        R2dbcModelDispatchEligibility.storedEgress(database, json, false)
                                .map(policy -> Tuples.of(catalog, policy.origins())))));
    }

    private Mono<CatalogView> currentCatalog() {
        return R2dbcModelDispatchControl.currentCatalog(database, json).map(current ->
                new CatalogView(current.getT1(), current.getT1() == 0 ? null : current.getT2()));
    }

    private Mono<Void> requireCatalog(String account) {
        return operations.permitted(account, CATALOG_OPERATIONS).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.ACCESS_DENIED, "connection"))).then();
    }

    public Mono<EgressPolicyView> egress(Authentication auth) {
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor ->
                requireEgress(actor.accountName()).then(R2dbcModelDispatchEligibility.storedEgress(database, json, false))));
    }

    public Mono<CommandReceipt<EgressPolicyView>> updateEgress(Authentication auth, CommandMeta meta, long expected, List<String> origins) {
        var canonical = canonicalOrigins(origins);
        String payload = json.write(canonical);
        String digest = DefaultCommandExecutor.digest(List.of(Long.toString(expected), payload));
        return transactions.required(() -> identities.requireCurrentActor(auth).flatMap(actor -> {
            var identity = new CommandIdentity(actor.actor().principal().subjectId(), PLATFORM_SCOPE, "ai:egress:update", meta.operationKey());
            return requireEgress(actor.accountName()).then(receipts.findCurrent(identity))
                    .flatMap(stored -> replayEgress(stored, digest, meta))
                    .switchIfEmpty(Mono.defer(() -> applyEgress(identity, digest, expected, canonical, payload)));
        }));
    }

    private static List<String> canonicalOrigins(List<String> origins) {
        if (origins.size() > 64) {
            throw new IllegalArgumentException("Too many model egress origins");
        }
        var canonical = origins.stream().map(URI::create).map(HttpEgressPolicy::normalizeOrigin).map(URI::toASCIIString).sorted().toList();
        if (new HashSet<>(canonical).size() != canonical.size()) {
            throw new IllegalArgumentException("Duplicate model egress origin");
        }
        return canonical;
    }

    private Mono<Void> requireEgress(String account) {
        return operations.permitted(account, MANAGE_EGRESS).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.ACCESS_DENIED))).then();
    }

    private static Mono<CommandReceipt<EgressPolicyView>> replayEgress(StoredCommandReceipt stored, String digest, CommandMeta meta) {
        if (!digest.equals(stored.requestDigest())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = stored.receipt();
        if (!EGRESS_RESULT.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof EgressPolicyView saved) || saved.version() != receipt.resultVersion()) {
            return Mono.error(error(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED, saved,
                receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<EgressPolicyView>> applyEgress(CommandIdentity identity, String digest, long expected,
                                                               List<String> origins, String payload) {
        long next = Math.incrementExact(expected);
        var accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        return database.sql("""
                        UPDATE arte_ai_model_egress_policy SET payload = :payload, version = :next WHERE id = 1 AND version = :expected
                        """).bind("payload", payload).bind("next", next).bind("expected", expected).fetch().rowsUpdated()
                .filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> error(PlatformErrorCodeEnum.VERSION_CONFLICT)))
                .then(Mono.defer(() -> effects.appendChange(identity, "ai:egress:updated", operation, PlatformTimes.businessNow(clock),
                        next, ids, outbox, Map.of("operationId", operation))))
                .then(Mono.defer(() -> effects.saveApplied(receipts, identity, EGRESS_RESULT, digest, operation, accepted,
                        new EgressPolicyView(next, origins), next)));
    }

    private static PlatformException error(PlatformErrorCodeEnum code) {
        return new PlatformException(code, "model-egress");
    }
}
