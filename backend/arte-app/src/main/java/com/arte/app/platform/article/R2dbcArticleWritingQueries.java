package com.arte.app.platform.article;

import com.arte.app.platform.identity.R2dbcRbacIdentityService;
import com.arte.app.platform.persistence.R2dbcCommandReceiptStore;
import com.arte.article.application.ArticleWritingService;
import com.arte.article.contract.ArticleContracts.DocumentInput;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleEditPlan;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.Draft;
import com.arte.article.contract.ArticleWriting.DraftReceipt;
import com.arte.article.contract.ArticleWriting.DraftSummary;
import com.arte.article.contract.ArticleWriting.Revision;
import com.arte.article.contract.ArticleWriting.RevisionSummary;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.infrastructure.ArticleJdbcStore;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.pojo.platform.CommandIdentity;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.CommandScope;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.spi.Row;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;
import static com.arte.article.contract.ArticleErrorCode.NOT_FOUND;

/**
 * 以同源 R2DBC 事务读取修订、私有草稿及历史回执，沿用文章的当前权限门控。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 08:05 ✾
 */
@Component
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
public final class R2dbcArticleWritingQueries implements ArticleWritingQueries {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcRbacIdentityService identities;
    private final R2dbcCommandReceiptStore receipts;
    private final R2dbcArticleRevisionCommands articles;

    public R2dbcArticleWritingQueries(DatabaseClient database, PublicTransactionRunner transactions, R2dbcRbacIdentityService identities,
                                       R2dbcCommandReceiptStore receipts, R2dbcArticleRevisionCommands articles) {
        this.database = database;
        this.transactions = transactions;
        this.identities = identities;
        this.receipts = receipts;
        this.articles = articles;
    }

    @Override
    public Mono<List<HistoryEntry>> history(Authentication authentication, Target target, Long before) {
        return inArticle(authentication, target, principal -> scoped(target, """
                        SELECT revision_no, metadata_snapshot, origin_kind, created_by, created_at FROM arte_article_revision
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no < :before
                        ORDER BY revision_no DESC LIMIT 50
                        """).bind("before", before == null ? Long.MAX_VALUE : before).map((row, metadata) ->
                        summary(row, ArticleJdbcStore.readRevisionMetadata(row.get("metadata_snapshot", String.class)).title(), List.of()))
                .all().collectList().flatMap(rows -> historyEntries(target, rows)));
    }

    private Mono<List<HistoryEntry>> historyEntries(Target target, List<RevisionSummary> rows) {
        if (rows.isEmpty()) return Mono.just(List.of());
        return scoped(target, """
                        SELECT revision_no, name FROM arte_article_revision_checkpoint
                        WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article AND revision_no BETWEEN :from AND :until
                        ORDER BY created_at, id
                        """).bind("from", rows.getLast().revisionNo()).bind("until", rows.getFirst().revisionNo())
                .map((row, metadata) -> Map.entry(row.get("revision_no", Long.class), row.get("name", String.class)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue)
                .flatMap(checkpoints -> Flux.fromIterable(rows).map(RevisionSummary::createdBy).distinct()
                        .concatMap(subject -> identities.displayName(subject).map(name -> Map.entry(subject, name)))
                        .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                        .map(names -> rows.stream().map(row -> new HistoryEntry(new RevisionSummary(row.revisionNo(), row.title(),
                                row.origin(), row.createdBy(), row.createdAt(), List.copyOf(checkpoints.getOrDefault(row.revisionNo(), List.of()))),
                                names.get(row.createdBy()))).toList()));
    }

    @Override
    public Mono<Revision> revision(Authentication authentication, Target target, long number) {
        return inArticle(authentication, target, principal -> scoped(target, """
                        SELECT revision_no, metadata_snapshot, origin_kind, created_by, created_at, document_schema, canonical_json
                        FROM arte_article_revision WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                            AND revision_no = :revision
                        """).bind("revision", number).map((row, metadata) -> {
                    var saved = ArticleJdbcStore.readRevisionMetadata(row.get("metadata_snapshot", String.class));
                    return new Revision(summary(row, saved.title(), List.of()), saved.metadata(),
                            new DocumentInput(row.get("document_schema", String.class), row.get("canonical_json", String.class)));
                }).one().switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))));
    }

    @Override
    public Mono<Draft> draft(Authentication authentication, Target target, String id) {
        return inArticle(authentication, target, principal -> articles.ownDraft(target, id, principal.subjectId()));
    }

    @Override
    public Mono<List<DraftSummary>> drafts(Authentication authentication, Target target) {
        return inArticle(authentication, target, principal -> scoped(target, """
                        SELECT id, draft_revision, base_article_version, base_revision, state, updated_at
                        FROM arte_article_draft WHERE tenant_id = :tenant AND workspace_id = :space AND article_id = :article
                            AND subject_id = :subject AND state = 'EDITING' ORDER BY updated_at DESC, id DESC LIMIT 50
                        """).bind("subject", principal.subjectId()).map((row, metadata) -> new DraftSummary(new DraftReceipt(target.articleId(),
                        row.get("id", String.class), row.get("draft_revision", Long.class), row.get("base_article_version", Long.class),
                        row.get("base_revision", Long.class), row.get("state", String.class)), row.get("updated_at", Instant.class)))
                .all().collectList());
    }

    @Override
    public Mono<CommandReceipt<?>> receipt(Authentication authentication, Scope scope, String type, String operationKey) {
        ArticleWritingService.requireReceiptType(type);
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(actor -> {
            var principal = actor.actor().principal();
            return receipts.find(new CommandIdentity(principal.subjectId(), new CommandScope(scope.tenantId(), scope.workspaceId()), type, operationKey))
                    .switchIfEmpty(Mono.error(() -> new ArticleFailure(NOT_FOUND))).flatMap(stored ->
                            requireReceiptRead(principal, scope, stored.receipt().value()).thenReturn(stored.receipt()));
        }));
    }

    private Mono<Void> requireReceiptRead(Principal principal, Scope scope, Object value) {
        if (value instanceof SaveReceipt saved) return articles.requireRead(principal, new Target(scope, saved.articleId()));
        if (value instanceof Checkpoint checkpoint) return articles.requireRead(principal, new Target(scope, checkpoint.articleId()));
        if (value instanceof DraftReceipt draft) return requireDraftRead(principal, new Target(scope, draft.articleId()), draft.draftId());
        if (value instanceof ArticleEditPlan.Applied applied && scope.equals(applied.target().scope())) {
            return applied.draftId() == null ? articles.requireRead(principal, applied.target())
                    : requireDraftRead(principal, applied.target(), applied.draftId());
        }
        return Mono.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
    }

    private Mono<Void> requireDraftRead(Principal principal, Target target, String draft) {
        return articles.requireRead(principal, target).then(articles.ownDraft(target, draft, principal.subjectId())).then();
    }

    private <T> Mono<T> inArticle(Authentication authentication, Target target, Function<Principal, Mono<T>> read) {
        return transactions.required(() -> identities.requireCurrentActor(authentication).flatMap(current -> {
            var principal = current.actor().principal();
            return articles.requireRead(principal, target).then(Mono.defer(() -> read.apply(principal)));
        }));
    }

    private DatabaseClient.GenericExecuteSpec scoped(Target target, String sql) {
        return database.sql(sql).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId());
    }

    private static RevisionSummary summary(Row row, String title, List<String> checkpoints) {
        return new RevisionSummary(row.get("revision_no", Long.class), title, row.get("origin_kind", String.class),
                row.get("created_by", String.class), row.get("created_at", Instant.class), checkpoints);
    }
}
