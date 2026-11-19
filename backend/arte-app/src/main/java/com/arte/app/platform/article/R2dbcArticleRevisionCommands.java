package com.arte.app.platform.article;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleRevisionCommands;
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
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleWriting.CHECKPOINT_RESULT_SCHEMA;

/**
 * 在同一 R2DBC 事务中校验文章读写权限并写入修订检查点、审计和幂等回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:46 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
public final class R2dbcArticleRevisionCommands implements ArticleRevisionCommands {
    private static final String CHECKPOINT = "article:revision:checkpoint";

    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcArticleWriteAccess access;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcArticleRevisionCommands(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, PlatformJson json, PlatformIdGenerator ids,
                                       @Qualifier("platformWorkspaceClock") Clock clock,
                                       @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.access = new R2dbcArticleWriteAccess(database, new R2dbcWorkspaceAccessStore(database, transactions, json, clock), json, clock,
                organizationEnabled);
        this.ids = ids;
        this.clock = clock;
    }

    @Override
    public Mono<CommandReceipt<Checkpoint>> checkpoint(Authentication authentication, CommandMeta meta, Target target, long revisionNo, String name) {
        ArticleContracts.version(revisionNo);
        if (name == null || name.isBlank() || name.length() > 100) return Mono.error(new IllegalArgumentException("invalid checkpoint name"));
        var actor = identities.requireCurrentActor(authentication);
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        var digest = DefaultCommandExecutor.digest(List.of(target.articleId(), Long.toString(revisionNo), name));
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, CHECKPOINT, meta.operationKey());
            return access.requireReadAndEdit(principal, target).then(receipts.findCurrent(identity))
                    .flatMap(saved -> replay(saved, digest, meta, target))
                    .switchIfEmpty(Mono.defer(() -> apply(identity, digest, meta, target, revisionNo, name)));
        }));
    }

    private Mono<CommandReceipt<Checkpoint>> apply(CommandIdentity identity, String digest, CommandMeta meta, Target target, long revision, String name) {
        return scoped(target, """
                SELECT revision_no FROM arte_article_revision
                WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision FOR UPDATE
                """).bind("revision", revision).mapValue(Long.class).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)))
                .flatMap(current -> {
                    var accepted = PlatformTimes.businessNow(clock);
                    String operation = ids.nextId();
                    String checkpointId = ids.nextId();
                    String subject = identity.actorSubjectId();
                    var insert = scoped(target, """
                            INSERT INTO arte_article_revision_checkpoint
                                (id, tenant_id, workspace_id, article_id, revision_no, name, created_by, version, created_at, updated_at)
                            VALUES (:id, :tenant, :space, :article, :revision, :name, :subject, 0, :now, :now)
                            """).bind("id", checkpointId).bind("revision", revision).bind("name", name).bind("subject", subject).bind("now", accepted);
                    var audit = database.sql("""
                            INSERT INTO arte_platform_audit
                                (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                            VALUES (:id, :actor, :tenant, :space, :action, :operation, '', :sec, :nano)
                            """).bind("id", ids.nextId()).bind("actor", subject).bind("tenant", target.scope().tenantId())
                            .bind("space", target.scope().workspaceId()).bind("action", CHECKPOINT).bind("operation", operation)
                            .bind("sec", accepted.getEpochSecond()).bind("nano", accepted.getNano());
                    return written(insert, meta).then(written(audit, meta)).then(Mono.defer(() -> {
                        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                                new Checkpoint(target.articleId(), checkpointId, revision, name), 0, accepted, PlatformTimes.notBefore(clock, accepted));
                        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, CHECKPOINT_RESULT_SCHEMA, receipt, 0))
                                .filter(Boolean::booleanValue)
                                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                                .thenReturn(receipt);
                    }));
                });
    }

    private static Mono<CommandReceipt<Checkpoint>> replay(StoredCommandReceipt stored, String digest, CommandMeta meta, Target target) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!CHECKPOINT_RESULT_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED || receipt.resultVersion() != 0
                || !(receipt.value() instanceof Checkpoint value) || !target.articleId().equals(value.articleId())) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    private static Mono<Void> written(DatabaseClient.GenericExecuteSpec spec, CommandMeta meta) {
        return spec.fetch().rowsUpdated().filter(rows -> rows == 1)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()))).then();
    }
}
