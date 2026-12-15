package com.arte.app.platform.article;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.pojo.context.ResourceSelection;
import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleDocumentCodec.Document;
import com.arte.article.application.ArticlePassageRetrieval;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSemanticIndex.PassageScope;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;
import static com.arte.article.contract.ArticleErrorCode.SOURCE_CHANGED;

/** 使用短事务固定单篇文章的检索事实，事务外召回，结束时复核原文和权限。 */
@Service
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.enabled"}, havingValue = "true")
public final class R2dbcArticleChatPassages implements ArticleAiContextAdapter.ChatPassages {
    private final DatabaseClient database;
    private final PublicTransactionRunner transactions;
    private final R2dbcArticleSourceAuthorization sources;
    private final ObjectProvider<ArticlePassageRetrieval> retrieval;
    private final int topK;

    public R2dbcArticleChatPassages(DatabaseClient database, PublicTransactionRunner transactions,
                                    R2dbcArticleSourceAuthorization sources, ObjectProvider<ArticlePassageRetrieval> retrieval,
                                    @Value("${arte.article.search.chat.top-k:0}") int topK) {
        if (topK < 1 || topK > ArticlePassageRetrieval.MAX_EVIDENCE) {
            throw new IllegalArgumentException("Configure a valid arte.article.search.chat.top-k before enabling article chat retrieval");
        }
        this.database = database;
        this.transactions = transactions;
        this.sources = sources;
        this.retrieval = retrieval;
        this.topK = topK;
    }

    @Override
    public Mono<List<ResourceVersionRef>> find(ResourceSelection selection, String question, ExecutionContext context) {
        return Mono.defer(() -> {
            var engine = retrieval.getIfAvailable();
            if (engine == null) return Mono.error(new ArticleFailure(INDEX_NOT_READY));
            String model = engine.modelKey();
            var scope = new Scope(context.authorization().tenantId(), context.authorization().workspaceId());
            var target = new Target(scope, selection.resourceId());
            long revision = ArticleAiContextAdapter.fixedVersion(selection.version());
            var whole = new ResourceSelection(selection.resourceType(), selection.resourceId(), selection.version(), null,
                    null, null, null);
            var duration = Duration.between(Instant.now(), context.deadline());
            if (duration.isNegative() || duration.isZero()) return Mono.error(new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED));
            return transactions.readOnly(() -> sources.pin(whole, context).flatMap(ref -> state(target, revision, model, true)))
                    .flatMap(ready -> engine.find(ready.scope(), ready.document(), question, topK).flatMap(refs ->
                            transactions.readOnly(() -> sources.pin(whole, context)
                                    .flatMap(ref -> state(target, revision, model, false))
                                    .flatMap(current -> current.scope().equals(ready.scope()) && current.digest().equals(ready.digest())
                                            ? Mono.just(refs) : Mono.error(new ArticleFailure(SOURCE_CHANGED))))))
                    .timeout(duration, Mono.error(new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED)));
        }).onErrorMap(ArticleFailure.class, failure -> new AdmissionException(failure.code() == SOURCE_CHANGED
                        ? ResultCodeEnum.AI_VERSION_CONFLICT : ResultCodeEnum.AI_ARTICLE_INDEX_NOT_READY))
                .onErrorMap(error -> !(error instanceof AdmissionException)
                                && !(error instanceof org.springframework.security.access.AccessDeniedException)
                                && !(error instanceof com.arte.core.exception.platform.PlatformException),
                        error -> new AdmissionException(ResultCodeEnum.AI_ARTICLE_RETRIEVAL_FAILED));
    }

    private Mono<Ready> state(Target target, long revision, String model, boolean loadBody) {
        String body = loadBody ? ", r.canonical_json\n" : "";
        return database.sql("""
                SELECT r.content_digest, w.applied_version, w.applied_fence
                """ + body + """
                FROM arte_article_document d
                JOIN arte_article_revision r ON r.tenant_id = d.tenant_id AND r.workspace_id = d.workspace_id
                    AND r.article_id = d.id AND r.revision_no = d.current_revision
                JOIN arte_article_semantic_work w ON w.tenant_id = d.tenant_id AND w.workspace_id = d.workspace_id
                    AND w.article_id = d.id
                WHERE d.tenant_id = :tenant AND d.workspace_id = :space AND d.id = :article AND d.state = 'ACTIVE'
                    AND d.current_revision = :revision AND w.state = 'DONE' AND w.applied_model = :model
                    AND w.applied_version = w.source_version AND w.source_version = d.version AND w.applied_fence = w.fencing
                """).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId()).bind("article", target.articleId())
                .bind("revision", revision).bind("model", model).map((row, metadata) -> {
                    String digest = row.get("content_digest", String.class);
                    Document document = loadBody ? new Document(row.get("canonical_json", String.class), digest, "") : null;
                    return new Ready(new PassageScope(target, revision, row.get("applied_version", Long.class),
                            row.get("applied_fence", Long.class)), digest, document);
                }).one().switchIfEmpty(Mono.error(new ArticleFailure(INDEX_NOT_READY)));
    }

    private record Ready(PassageScope scope, String digest, Document document) {
    }
}
