package com.arte.app.platform.article;

import com.arte.ainew.serialization.CanonicalJson;
import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleGovernanceService;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleGovernance.ChangeProfile;
import com.arte.article.contract.ArticleGovernance.ChangeTerms;
import com.arte.article.contract.ArticleGovernance.Changed;
import com.arte.article.contract.ArticleGovernance.MarkRead;
import com.arte.article.contract.ArticleGovernance.Profile;
import com.arte.article.contract.ArticleGovernance.WorkspaceTerms;
import com.arte.article.contract.ArticleGovernance.WritingSettings;
import com.arte.article.infrastructure.ArticleGovernanceStore;
import com.arte.article.infrastructure.ArticleGovernanceStore.Versioned;
import com.arte.article.spi.ArticleWritingSettingsCommands;
import com.arte.core.application.access.DefaultRolePermissions;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.enums.access.AccessReasonEnum;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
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

import static com.arte.article.application.ArticleGovernanceService.EMPTY_PROFILE;
import static com.arte.article.application.ArticleGovernanceService.EMPTY_TERMS;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.contract.ArticleGovernance.CHANGE_SCHEMA;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_POLICY_WRITE;
import static com.arte.core.constant.platform.PlatformActions.WORKSPACE_READ;

/**
 * 读写文章治理的写作设置及通知状态，沿用既有存储标识和命令回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 16:22 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.governance", name = "enabled", havingValue = "true")
public final class R2dbcArticleWritingSettingsCommands implements ArticleWritingSettingsCommands {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcWorkspaceAccessStore access;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcArticleWritingSettingsCommands(DatabaseClient database, PublicTransactionRunner transactions,
                                               R2dbcRbacIdentityService identities, R2dbcCommandReceiptStore receipts,
                                               PlatformJson json, PlatformIdGenerator ids, @Qualifier("platformWorkspaceClock") Clock clock) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.json = json;
        this.ids = ids;
        this.clock = clock;
        this.access = new R2dbcWorkspaceAccessStore(database, transactions, json, clock);
    }

    @Override
    public Mono<Void> markNoticeRead(Authentication authentication, MarkRead input) {
        if (input.id() == null || !input.id().matches("[a-f0-9]{64}")) {
            return Mono.error(new IllegalArgumentException("Invalid notice"));
        }
        var scope = input.scope();
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return access.currentSnapshot(principal, scope).flatMap(snapshot -> {
                var reason = DefaultRolePermissions.workspace(WORKSPACE_READ, snapshot);
                if (reason != AccessReasonEnum.ALLOWED) {
                    var code = reason == AccessReasonEnum.LIFECYCLE_DENIED
                            ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
                    return Mono.error(new PlatformException(code, "authorization-check"));
                }
                return database.sql("""
                        UPDATE arte_article_inbox SET read_at = :now
                        WHERE tenant_id = :tenant AND workspace_id = :workspace AND recipient = :recipient
                          AND id = :id AND read_at IS NULL
                        """).bind("now", PlatformTimes.businessNow(clock)).bind("tenant", scope.tenantId())
                        .bind("workspace", scope.workspaceId()).bind("recipient", principal.subjectId())
                        .bind("id", input.id()).fetch().rowsUpdated().then();
            });
        }));
    }

    @Override
    public Mono<WritingSettings> settings(Authentication authentication, Scope scope) {
        var actor = identities.requireCurrentActor(authentication);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return access.currentSnapshot(principal, scope).flatMap(snapshot -> {
                boolean canManageTerms = DefaultRolePermissions.workspace(WORKSPACE_POLICY_WRITE, snapshot) == AccessReasonEnum.ALLOWED;
                return read(scope, principal.subjectId(), Profile.class, EMPTY_PROFILE)
                        .flatMap(personal -> read(scope, null, WorkspaceTerms.class, EMPTY_TERMS)
                                .map(terms -> new WritingSettings(personal.version(), personal.value(),
                                        terms.version(), terms.value(), canManageTerms)));
            });
        }));
    }

    private <T> Mono<Versioned<T>> read(Scope scope, String subject, Class<T> type, T defaultValue) {
        return database.sql("SELECT version, profile_json FROM arte_article_writing_profile WHERE id = :id")
                .bind("id", ArticleGovernanceStore.profileId(scope, subject))
                .map((row, metadata) -> new Versioned<>(row.get("version", Long.class),
                        ArticleGovernanceStore.readProfile(row.get("profile_json", String.class), type)))
                .one().defaultIfEmpty(new Versioned<>(0, defaultValue));
    }

    @Override
    public Mono<CommandReceipt<Changed>> saveProfile(Authentication authentication, ChangeProfile input, CommandMeta meta) {
        return save(authentication, input.scope(), input.version(), ArticleGovernanceService.normalizeProfile(input.profile()), false, meta);
    }

    @Override
    public Mono<CommandReceipt<Changed>> saveTerms(Authentication authentication, ChangeTerms input, CommandMeta meta) {
        return save(authentication, input.scope(), input.version(), ArticleGovernanceService.normalizeTerms(input.terms()), true, meta);
    }

    private Mono<CommandReceipt<Changed>> save(Authentication authentication, Scope scope, long expected, Object value, boolean terms, CommandMeta meta) {
        var actor = identities.requireCurrentActor(authentication);
        String digest = DefaultCommandExecutor.digest(List.of(CanonicalJson.digest(List.of(expected, value))));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            return access.currentSnapshot(principal, scope).flatMap(snapshot -> {
                var permission = DefaultRolePermissions.workspace(terms ? WORKSPACE_POLICY_WRITE : WORKSPACE_READ, snapshot);
                if (permission != AccessReasonEnum.ALLOWED) {
                    var code = permission == AccessReasonEnum.LIFECYCLE_DENIED
                            ? PlatformErrorCodeEnum.SPACE_READ_ONLY : PlatformErrorCodeEnum.ACCESS_DENIED;
                    return Mono.error(new PlatformException(code, "authorization-check"));
                }
                String type = terms ? "article:terms:save" : "article:profile:save";
                String resultId = terms ? "workspace" : "personal";
                var identity = new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()), type, meta.operationKey());
                String settingsId = ArticleGovernanceStore.profileId(scope, terms ? null : principal.subjectId());
                return receipts.findCurrent(identity).flatMap(saved -> replay(saved, digest, resultId, meta))
                        .switchIfEmpty(Mono.defer(() -> apply(scope, settingsId, expected, value, resultId, identity, digest, meta)));
            });
        }));
    }

    private Mono<CommandReceipt<Changed>> replay(StoredCommandReceipt saved, String digest, String resultId, CommandMeta meta) {
        if (!saved.requestDigest().equals(digest)) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        }
        var receipt = saved.receipt();
        if (!CHANGE_SCHEMA.equals(saved.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof Changed changed) || !changed.id().equals(resultId) || changed.version() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                changed, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private Mono<CommandReceipt<Changed>> apply(Scope scope, String settingsId, long expected, Object value, String resultId,
                                                CommandIdentity identity, String digest, CommandMeta meta) {
        return database.sql("SELECT version, profile_json FROM arte_article_writing_profile WHERE id = :id FOR UPDATE")
                .bind("id", settingsId).map((row, metadata) -> {
                    ArticleGovernanceStore.readProfile(row.get("profile_json", String.class), value.getClass());
                    return row.get("version", Long.class);
                }).one().defaultIfEmpty(0L).flatMap(version -> {
                    if (version != expected) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                    long nextVersion = Math.incrementExact(version);
                    var accepted = PlatformTimes.businessNow(clock);
                    String operation = ids.nextId();
                    return write(scope, settingsId, version, json.write(value)).then(Mono.defer(() -> {
                        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                                new Changed(resultId, nextVersion), nextVersion, accepted, PlatformTimes.notBefore(clock, accepted));
                        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, CHANGE_SCHEMA, receipt, 0))
                                .filter(Boolean::booleanValue)
                                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                                .thenReturn(receipt);
                    }));
                });
    }

    private Mono<Void> write(Scope scope, String id, long previous, String payload) {
        var statement = previous == 0
                ? database.sql("""
                        INSERT INTO arte_article_writing_profile (id, tenant_id, workspace_id, version, profile_json)
                        VALUES (:id, :tenant, :workspace, 1, :payload)
                        """).bind("tenant", scope.tenantId()).bind("workspace", scope.workspaceId())
                : database.sql("""
                        UPDATE arte_article_writing_profile SET version = version + 1, profile_json = :payload
                        WHERE id = :id AND version = :previous
                        """).bind("previous", previous);
        return statement.bind("id", id).bind("payload", payload).fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .onErrorMap(DuplicateKeyException.class, failure -> new ArticleFailure(VERSION_CONFLICT)).then();
    }
}
