package com.arte.app.platform.article;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.app.platform.workspace.R2dbcWorkspaceAccessStore;
import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.contract.ArticleContracts;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.Save;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleRevisionCommitted;
import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.Metadata;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.infrastructure.ArticleJdbcStore.MetadataSnapshot;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.application.platform.PlatformTimes;
import com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot;
import com.arte.core.enums.platform.CommandDeliveryEnum;
import com.arte.core.enums.platform.CommandStatusEnum;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.StoredCommandReceipt;
import com.arte.core.spi.platform.PlatformIdGenerator;
import com.arte.core.spi.platform.PublicOutboxStore;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;
import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;
import static com.arte.article.contract.ArticleWriting.CHECKPOINT_RESULT_SCHEMA;
import static com.arte.article.contract.ArticleWriting.SAVE_RESULT_SCHEMA;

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
    private final R2dbcArticleRevisionBindings bindings;
    private final R2dbcArticleRevisionProjections projections;
    private final ArticleDocumentCodec codec;
    private final PublicOutboxStore outbox;
    private final PlatformJson json;
    private final PlatformIdGenerator ids;
    private final Clock clock;

    public R2dbcArticleRevisionCommands(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, PlatformJson json, PlatformIdGenerator ids, PublicOutboxStore outbox,
                                       ArticleDocumentCodec codec, @Qualifier("platformWorkspaceClock") Clock clock,
                                       @Value("${arte.article.organization.enabled:false}") boolean organizationEnabled,
                                       @Value("${arte.article.collaboration.enabled:false}") boolean collaborationEnabled,
                                       @Value("${arte.article.search.enabled:false}") boolean searchEnabled,
                                       @Value("${arte.article.search.elasticsearch.enabled:false}") boolean elasticsearchEnabled) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.access = new R2dbcArticleWriteAccess(database, new R2dbcWorkspaceAccessStore(database, transactions, json, clock), json, clock,
                organizationEnabled);
        this.bindings = new R2dbcArticleRevisionBindings(database, access, collaborationEnabled);
        this.projections = new R2dbcArticleRevisionProjections(database, searchEnabled, searchEnabled && elasticsearchEnabled, collaborationEnabled);
        this.outbox = outbox;
        this.codec = codec;
        this.json = json;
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

    @Override
    public Mono<CommandReceipt<SaveReceipt>> save(Authentication authentication, Save input) {
        var content = codec.validate(input.document());
        var target = new Target(input.scope(), input.articleId());
        return revise(authentication, input.meta(), target, "article:save", input.expectedVersion(),
                List.of(input.title(), Long.toString(input.expectedVersion()), input.reason().name(), content.digest()),
                (head, previous) -> Mono.just(new RevisionChange(input.title(), previous.snapshot().metadata(), content, input.reason().name(), null)));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> updateMetadata(Authentication authentication, CommandMeta meta, Target target, long expected,
                                                             String title, Metadata metadata) {
        if (title == null || title.length() > 500) return Mono.error(new IllegalArgumentException("invalid article title"));
        ArticleContracts.version(expected);
        Objects.requireNonNull(metadata, "metadata");
        List<String> fields = new ArrayList<>(Arrays.asList(Long.toString(expected), title, metadata.summary(), metadata.cover(), metadata.articleType()));
        if (metadata.coverAttachmentId() != null) fields.add(metadata.coverAttachmentId());
        return revise(authentication, meta, target, "article:metadata", expected, fields,
                (head, previous) -> Mono.just(new RevisionChange(title, metadata, previous.content(), "METADATA", null)));
    }

    @Override
    public Mono<CommandReceipt<SaveReceipt>> restore(Authentication authentication, CommandMeta meta, Target target, long expected, long sourceRevision) {
        ArticleContracts.version(expected);
        ArticleContracts.version(sourceRevision);
        return revise(authentication, meta, target, "article:revision:restore", expected, List.of(Long.toString(expected), Long.toString(sourceRevision)),
                (head, previous) -> (head.revision() == sourceRevision ? Mono.just(previous) : revision(target, sourceRevision))
                        .map(source -> new RevisionChange(source.snapshot().title(), source.snapshot().metadata(), source.content(), "RESTORE", sourceRevision)));
    }

    private Mono<CommandReceipt<SaveReceipt>> revise(Authentication authentication, CommandMeta meta, Target target,
                                                     String type, long expected, List<String> fields,
                                                     BiFunction<Head, Revision, Mono<RevisionChange>> change) {
        var actor = identities.requireCurrentActor(authentication);
        var scope = new CommandScope(target.scope().tenantId(), target.scope().workspaceId());
        var digestFields = new ArrayList<String>();
        digestFields.add(target.articleId());
        digestFields.addAll(fields);
        String digest = DefaultCommandExecutor.digest(digestFields);
        return transactions.required(() -> actor.flatMap(current -> {
            var principal = current.actor().principal();
            var identity = new CommandIdentity(principal.subjectId(), scope, type, meta.operationKey());
            return access.requireReadAndEdit(principal, target).flatMap(snapshot -> receipts.findCurrent(identity)
                    .flatMap(saved -> replaySave(saved, digest, meta, target))
                    .switchIfEmpty(Mono.defer(() -> head(target).flatMap(head -> {
                        if (head.version() != expected) return Mono.error(new ArticleFailure(VERSION_CONFLICT));
                        return revision(target, head.revision()).flatMap(previous -> change.apply(head, previous).flatMap(candidate ->
                                applyRevision(identity, digest, meta, principal, snapshot, target, head, previous, candidate)));
                    }))));
        }));
    }

    private Mono<CommandReceipt<SaveReceipt>> applyRevision(CommandIdentity identity, String digest, CommandMeta meta, Principal principal,
                                                            WorkspaceSnapshot snapshot, Target target, Head head, Revision previous,
                                                            RevisionChange candidate) {
        Instant accepted = PlatformTimes.businessNow(clock);
        String operation = ids.nextId();
        String contentDigest = candidate.content().digest();
        if (candidate.sourceRevision() == null && previous.content().digest().equals(contentDigest) && head.title().equals(candidate.title())
                && previous.snapshot().metadata().equals(candidate.metadata())) {
            return save(identity, digest, meta, operation, accepted, SAVE_RESULT_SCHEMA,
                    new SaveReceipt(target.articleId(), head.version(), head.revision(), contentDigest, true), head.version());
        }
        long version = Math.incrementExact(head.version());
        long revision = Math.incrementExact(head.revision());
        ArticleContracts.version(version);
        ArticleContracts.version(revision);
        var now = PlatformTimes.notBefore(clock, head.updatedAt());
        var update = scoped(target, """
                UPDATE arte_article_document SET current_revision = :revision, title = :title, updated_by = :subject, updated_at = :now, version = version + 1
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'ACTIVE' AND version = :expected
                """).bind("revision", revision).bind("title", candidate.title()).bind("subject", principal.subjectId())
                .bind("now", now).bind("expected", head.version());
        long inherited = candidate.sourceRevision() == null ? head.revision() : candidate.sourceRevision();
        var event = new ArticleRevisionCommitted(target.scope(), target.articleId(), version, revision).toPublicEvent(ids.nextId(), now);
        return update.fetch().rowsUpdated().filter(rows -> rows == 1).switchIfEmpty(Mono.error(() -> new ArticleFailure(VERSION_CONFLICT)))
                .then(insertRevision(target, candidate, revision, principal.subjectId(), now, meta))
                .then(projections.search(target, version, now))
                .then(bindings.bind(principal, snapshot, target, candidate.content(), candidate.metadata(), revision, inherited))
                .then(projections.delivery(target, revision, now))
                .then(outbox.append(event)).then(audit(target, principal.subjectId(), "article:save", operation, now, meta))
                .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, SAVE_RESULT_SCHEMA,
                        new SaveReceipt(target.articleId(), version, revision, contentDigest, false), version)));
    }

    private Mono<Head> head(Target target) {
        return scoped(target, """
                SELECT current_revision, title, version, updated_at FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article FOR UPDATE
                """).map((row, metadata) -> new Head(row.get("current_revision", Long.class), row.get("title", String.class),
                row.get("version", Long.class), row.get("updated_at", Instant.class))).one()
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Revision> revision(Target target, long revision) {
        return scoped(target, """
                SELECT document_schema, canonical_json, content_digest, plain_text, metadata_snapshot
                FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no = :revision FOR UPDATE
                """).bind("revision", revision).map((row, metadata) -> {
            var document = new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class));
            return new Revision(ArticleJdbcStore.readRevisionMetadata(row.get("metadata_snapshot", String.class)), new Document(document.canonicalJson(),
                    row.get("content_digest", String.class), row.get("plain_text", String.class), document.schemaVersion()));
        }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND)));
    }

    private Mono<Void> insertRevision(Target target, RevisionChange candidate, long revision, String author, Instant now, CommandMeta meta) {
        var content = candidate.content();
        var insert = scoped(target, """
                INSERT INTO arte_article_revision (tenant_id, workspace_id, article_id, revision_no, document_schema, digest_version,
                    converter_version, canonical_json, plain_text, content_digest, metadata_snapshot, origin_kind, origin_ref, created_by, created_at)
                VALUES (:tenant, :space, :article, :revision, :schema, :digestVersion, :converterVersion,
                    :json, :text, :digest, :metadata, :kind, :source, :subject, :now)
                """).bind("revision", revision).bind("schema", content.schemaVersion()).bind("digestVersion", ArticleDocumentCodec.DIGEST_VERSION)
                .bind("converterVersion", ArticleDocumentCodec.CONVERTER_VERSION).bind("json", content.json())
                .bind("digest", content.digest()).bind("metadata", ArticleJdbcStore.writeRevisionMetadata(candidate.title(), candidate.metadata()))
                .bind("kind", candidate.origin()).bind("subject", author).bind("now", now);
        insert = content.plainText() == null ? insert.bindNull("text", String.class) : insert.bind("text", content.plainText());
        insert = candidate.sourceRevision() == null ? insert.bindNull("source", String.class)
                : insert.bind("source", json.write(Map.of("revisionNo", candidate.sourceRevision())));
        return written(insert, meta);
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
                    return written(insert, meta).then(audit(target, subject, CHECKPOINT, operation, accepted, meta))
                            .then(Mono.defer(() -> save(identity, digest, meta, operation, accepted, CHECKPOINT_RESULT_SCHEMA,
                                    new Checkpoint(target.articleId(), checkpointId, revision, name), 0)));
                });
    }

    private Mono<Void> audit(Target target, String subject, String action, String operation, Instant now, CommandMeta meta) {
        return written(database.sql("""
                INSERT INTO arte_platform_audit
                    (id, actor_subject_id, tenant_id, workspace_id, action, operation_id, reason, occurred_sec, occurred_nano)
                VALUES (:id, :actor, :tenant, :space, :action, :operation, '', :sec, :nano)
                """).bind("id", ids.nextId()).bind("actor", subject).bind("tenant", target.scope().tenantId())
                .bind("space", target.scope().workspaceId()).bind("action", action).bind("operation", operation)
                .bind("sec", now.getEpochSecond()).bind("nano", now.getNano()), meta);
    }

    private <T> Mono<CommandReceipt<T>> save(CommandIdentity identity, String digest, CommandMeta meta, String operation,
                                             Instant accepted, String schema, T value, long version) {
        var receipt = new CommandReceipt<>(operation, CommandStatusEnum.APPLIED, CommandDeliveryEnum.APPLIED,
                value, version, accepted, PlatformTimes.notBefore(clock, accepted));
        return receipts.insertIfAbsent(new StoredCommandReceipt(identity, digest, schema, receipt, 0)).filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId())))
                .thenReturn(receipt);
    }

    private static Mono<CommandReceipt<SaveReceipt>> replaySave(StoredCommandReceipt stored, String digest, CommandMeta meta, Target target) {
        if (!stored.requestDigest().equals(digest)) return Mono.error(new PlatformException(PlatformErrorCodeEnum.IDEMPOTENCY_CONFLICT, meta.traceId()));
        var receipt = stored.receipt();
        if (!SAVE_RESULT_SCHEMA.equals(stored.resultSchema()) || receipt.status() != CommandStatusEnum.APPLIED
                || !(receipt.value() instanceof SaveReceipt value) || !target.articleId().equals(value.articleId()) || value.articleVersion() != receipt.resultVersion()) {
            return Mono.error(new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, meta.traceId()));
        }
        return Mono.just(new CommandReceipt<>(receipt.operationId(), receipt.status(), CommandDeliveryEnum.REPLAYED,
                value, receipt.resultVersion(), receipt.acceptedAt(), receipt.completedAt()));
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

    /**
     * 正式文章当前头部和比较用的乐观锁版本。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    private record Head(long revision, String title, long version, Instant updatedAt) {
    }

    /**
     * 已持久化的正式修订正文和同期元数据。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    private record Revision(MetadataSnapshot snapshot, Document content) {
    }

    /**
     * 新修订内容及继承附件和画布时使用的源修订。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/19 17:56 ✾
     */
    private record RevisionChange(String title, Metadata metadata, Document content, String origin, Long sourceRevision) {
    }
}
