package com.arte.app.platform.article;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.application.support.TextInputs;
import com.arte.ai.application.context.ChatMaterialPreparation;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.ai.common.reference.SourceRef;
import com.arte.ai.pojo.context.ContextSnapshot;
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
import com.arte.core.utils.ContentDigests;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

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
    private final ArticleChatTrialCache trialCache;
    private final ObjectProvider<ArticleChatAutoPreparation> automatic;
    private final ObjectProvider<ArticleChatVersionIndex> versions;
    private final ObjectProvider<ArticleChatQueryRewriter> rewriter;
    private final boolean contextualBm25;
    private final ArticleContextRouter router = new ArticleContextRouter();
    private final int topK;

    @Autowired
    public R2dbcArticleChatPassages(DatabaseClient database, PublicTransactionRunner transactions,
                                    R2dbcArticleSourceAuthorization sources, ObjectProvider<ArticlePassageRetrieval> retrieval,
                                    @Value("${arte.article.search.chat.top-k:20}") int topK,
                                    ObjectProvider<ArticleChatTrialCache> trialCache,
                                    ObjectProvider<ArticleChatAutoPreparation> automatic,
                                    ObjectProvider<ArticleChatVersionIndex> versions,
                                    ObjectProvider<ArticleChatQueryRewriter> rewriter,
                                    @Value("${arte.article.search.chat.contextual-bm25:false}") boolean contextualBm25) {
        this(database, transactions, sources, retrieval, topK, trialCache.getIfAvailable(), automatic, versions, rewriter, contextualBm25);
    }

    public R2dbcArticleChatPassages(DatabaseClient database, PublicTransactionRunner transactions,
                                    R2dbcArticleSourceAuthorization sources, ObjectProvider<ArticlePassageRetrieval> retrieval,
                                    int topK, ArticleChatTrialCache trialCache, ObjectProvider<ArticleChatAutoPreparation> automatic,
                                    ObjectProvider<ArticleChatVersionIndex> versions, ObjectProvider<ArticleChatQueryRewriter> rewriter,
                                    boolean contextualBm25) {
        if (topK < 1 || topK > ArticlePassageRetrieval.MAX_EVIDENCE) {
            throw new IllegalArgumentException("arte.article.search.chat.top-k must be between 1 and "
                    + ArticlePassageRetrieval.MAX_EVIDENCE);
        }
        this.database = database;
        this.transactions = transactions;
        this.sources = sources;
        this.retrieval = retrieval;
        this.topK = topK;
        this.trialCache = trialCache;
        this.automatic = automatic;
        this.versions = versions;
        this.rewriter = rewriter;
        this.contextualBm25 = contextualBm25;
    }

    @Override
    public Mono<List<ResourceVersionRef>> find(ResourceSelection selection, String question, ExecutionContext context) {
        return Mono.deferContextual(values -> {
            var preparation = ChatMaterialPreparation.current(values);
            if (ArticleAiContextAdapter.ChatPassages.RETAINED_VERSION.equals(selection.rangeRef())) {
                if (selection.credential() != null) return Mono.error(ArticleChatTrialCache.invalid());
                return rewrite(question, preparation, context).flatMap(effective ->
                        findRetained(selection, effective, preparation, context));
            }
            if (ArticleAiContextAdapter.ChatPassages.AUTO_SELECTION.equals(selection.rangeRef())) {
                var auto = automatic == null ? null : automatic.getIfAvailable();
                if (preparation == null || auto == null) return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE));
                return currentFormal(selection, context).then(auto.consume(selection, question, preparation, context)).flatMap(intent -> {
                    var routed = router.select(intent, selection);
                    if (routed == null) return Mono.error(new AdmissionException(ResultCodeEnum.AI_ARTICLE_AUTO_UNCERTAIN));
                    return ArticleAiContextAdapter.ChatPassages.DISCOVER.equals(routed.rangeRef()) ? find(routed, question, context)
                            : sources.pin(routed, context).map(List::of);
                });
            }
            if (ArticleAiContextAdapter.ChatPassages.TRIAL_SELECTION.equals(selection.rangeRef())) {
                if (preparation == null || trialCache == null) return Mono.error(ArticleChatTrialCache.invalid());
                return fixed(selection, preparation, context);
            }
            if (selection.credential() != null) return Mono.error(new AccessDeniedException("Invalid dynamic article selection"));
            var duration = Duration.between(Instant.now(), context.deadline());
            if (duration.isNegative() || duration.isZero()) return Mono.error(new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED));
            if (ArticleAiContextAdapter.ChatPassages.SUPPLEMENT.equals(selection.rangeRef())) {
                if (preparation == null) return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED));
                return rewrite(question, preparation, context).flatMap(effective -> supplement(selection, effective, preparation, context))
                        .timeout(duration, Mono.error(new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED)));
            }
            return rewrite(question, preparation, context).flatMap(effective ->
                            findCurrent(selection, effective, preparation, context))
                    .timeout(duration, Mono.error(new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED)));
        }).onErrorMap(ArticleFailure.class, failure -> new AdmissionException(failure.code() == SOURCE_CHANGED
                        ? ResultCodeEnum.AI_VERSION_CONFLICT : ResultCodeEnum.AI_ARTICLE_INDEX_NOT_READY))
                .onErrorMap(error -> !(error instanceof AdmissionException)
                                && !(error instanceof org.springframework.security.access.AccessDeniedException)
                                && !(error instanceof com.arte.core.exception.platform.PlatformException),
                        error -> new AdmissionException(ResultCodeEnum.AI_ARTICLE_RETRIEVAL_FAILED));
    }

    private Mono<String> rewrite(String question, ChatMaterialPreparation preparation, ExecutionContext context) {
        var policy = rewriter == null ? null : rewriter.getIfAvailable();
        return policy == null ? Mono.just(question) : policy.rewrite(question, preparation, context);
    }

    private Mono<List<ResourceVersionRef>> findCurrent(ResourceSelection selection, String question,
                                                       ChatMaterialPreparation preparation, ExecutionContext context) {
        if (contextualBm25) {
            return currentFormal(selection, context).then(findRetained(selection, question, preparation, context))
                    .delayUntil(refs -> currentFormal(selection, context));
        }
        var query = query(selection, question, context);
        if (preparation != null && trialCache != null) {
            return cached(query, preparation.conversationId(), context).map(result -> remember(result, preparation, context));
        }
        return authorized(query, context, true).flatMap(ready ->
                query.engine().find(ready.scope(), ready.document(), question, topK).delayUntil(refs -> recheck(query, context, ready)));
    }

    private Mono<List<ResourceVersionRef>> findRetained(ResourceSelection selection, String question,
                                                        ChatMaterialPreparation preparation, ExecutionContext context) {
        var versionIndex = versionIndex();
        if (preparation == null || trialCache == null) return versionIndex.find(selection, question, topK, context);
        return cachedVersion(versionIndex, selection, question, null, preparation.conversationId(), context)
                .map(result -> remember(result, preparation, context));
    }

    private static List<ResourceVersionRef> remember(TrialResult result, ChatMaterialPreparation preparation,
                                                      ExecutionContext context) {
        var entries = result.data().items();
        var refs = entries.stream().map(ArticleChatTrialCache.Evidence::reference).toList();
        preparation.remember(context, refs, entries.stream().map(ArticleChatTrialCache.Evidence::markdown).toList());
        return refs;
    }

    private ArticleChatVersionIndex versionIndex() {
        var versionIndex = versions == null ? null : versions.getIfAvailable();
        if (versionIndex == null) throw new AdmissionException(ResultCodeEnum.AI_CONFIGURATION_NOT_AVAILABLE);
        return versionIndex;
    }

    private Mono<List<ResourceVersionRef>> supplement(ResourceSelection selection, String question, ChatMaterialPreparation prepared,
                                                       ExecutionContext context) {
        var required = prepared.selections().stream().filter(other -> other.resourceType().equals(selection.resourceType())
                        && other.resourceId().equals(selection.resourceId()) && other.version().equals(selection.version())
                        && other.draftId() == null && other.rangeRef() != null
                        && (other.rangeRef().startsWith("@md1:chapter:") || other.rangeRef().startsWith("@md1:range:")
                        || other.rangeRef().startsWith("@md1:span:"))).toList();
        if (required.isEmpty()) return Mono.error(new AdmissionException(ResultCodeEnum.AI_CONTEXT_SELECTION_NOT_SUPPORTED));
        return Mono.defer(() -> {
            var query = query(selection, question, context);
            return authorized(query, context, true).flatMap(ready ->
                    query.engine().find(ready.scope(), ready.document(), question, ArticlePassageRetrieval.MAX_EVIDENCE)
                            .publishOn(Schedulers.boundedElastic())
                            .map(hits -> ArticleAiContextAdapter.supplementalEvidence(ready.document().json(), required, hits, topK))
                            .delayUntil(result -> recheck(query, context, ready)));
        }).onErrorResume(ArticleFailure.class, failure -> failure.code() == INDEX_NOT_READY ? Mono.just(List.of()) : Mono.error(failure));
    }

    public Mono<TrialPreview> trial(ResourceSelection selection, String question, String chapter, String conversation,
                                    ExecutionContext context) {
        return Mono.defer(() -> {
            if (trialCache == null) return Mono.error(ArticleChatTrialCache.invalid());
            return trialCache.permit(audience(selection, conversation, context)).then(Mono.defer(() -> {
                        if (retained(selection)) return cachedVersion(versionIndex(), selection, question, chapter, conversation, context);
                        if (contextualBm25) return currentFormal(selection, context)
                                .then(cachedVersion(versionIndex(), selection, question, chapter, conversation, context))
                                .delayUntil(result -> currentFormal(selection, context));
                        return cached(query(selection, question, context), chapter, conversation, context);
                    }))
                    .map(TrialResult::preview)
                    .timeout(Duration.between(Instant.now(), context.deadline()),
                            Mono.error(new AdmissionException(ResultCodeEnum.AI_DEADLINE_EXCEEDED)));
        }).onErrorMap(ArticleFailure.class, failure -> new AdmissionException(failure.code() == SOURCE_CHANGED
                ? ResultCodeEnum.AI_VERSION_CONFLICT : ResultCodeEnum.AI_ARTICLE_INDEX_NOT_READY));
    }

    public Mono<ResourceSelection> apply(ResourceSelection selection, String token, Set<Integer> indices,
                                  String conversation, ExecutionContext context) {
        return Mono.defer(() -> {
            if (trialCache == null) return Mono.error(ArticleChatTrialCache.invalid());
            var audience = audience(selection, conversation, context);
            return trialCache.get(token, audience).switchIfEmpty(Mono.error(ArticleChatTrialCache::invalid)).flatMap(result -> {
                var entries = result.items();
                if (indices.stream().anyMatch(index -> index < 0 || index >= entries.size())) return Mono.error(ArticleChatTrialCache.invalid());
                var chosen = IntStream.range(0, entries.size()).filter(indices::contains).mapToObj(entries::get).toList();
                if (chosen.isEmpty()) return Mono.error(ArticleChatTrialCache.invalid());
                var refs = chosen.stream().map(ArticleChatTrialCache.Evidence::reference).toList();
                var check = retained(selection) ? sources.pin(new ResourceSelection(selection.resourceType(), selection.resourceId(),
                        selection.version(), selection.draftId(), selection.draftRevision(), null, null), context).then()
                        : currentFormal(selection, context);
                return check.then(sources.contents(refs, context)).map(texts -> {
                    var fixed = IntStream.range(0, refs.size()).mapToObj(i -> {
                        String digest = ContentDigests.sha256(texts.get(i));
                        if (!digest.equals(ContentDigests.sha256(chosen.get(i).markdown()))) throw ArticleChatTrialCache.invalid();
                        return new ArticleChatTrialCache.SignedEvidence(ArticleAiContextAdapter.requiredEvidence(refs.get(i)), digest);
                    }).toList();
                    var credential = trialCache.sign(new ArticleChatTrialCache.Proof(audience, fixed));
                    return new ResourceSelection(selection.resourceType(), selection.resourceId(), selection.version(),
                            selection.draftId(), selection.draftRevision(),
                            ArticleAiContextAdapter.ChatPassages.TRIAL_SELECTION, null, credential);
                });
            });
        });
    }

    private Mono<TrialResult> cachedVersion(ArticleChatVersionIndex versionIndex, ResourceSelection selection, String question,
                                             String chapter, String conversation, ExecutionContext context) {
        var audience = audience(selection, conversation, context);
        return versionIndex.ready(selection, context).flatMap(work -> {
            var engine = retrieval.getIfAvailable();
            if (engine == null) return Mono.error(new ArticleFailure(INDEX_NOT_READY));
            String fingerprint = ContentDigests.key("article-chat-md1", engine.strategyVersion(), work.key(),
                    Long.toString(work.fence()), Integer.toString(topK), java.util.Objects.toString(chapter, ""));
            String key = trialCache.key(audience, fingerprint, question);
            return trialCache.prepare(key, audience, () -> versionIndex.search(work, question, topK, chapter)
                            .flatMap(refs -> sources.contents(refs, context).map(texts ->
                                    IntStream.range(0, refs.size()).mapToObj(i ->
                                            new ArticleChatTrialCache.Evidence(refs.get(i), texts.get(i))).toList()))
                            .delayUntil(result -> versionIndex.recheck(selection, work, context)))
                    .delayUntil(result -> versionIndex.recheck(selection, work, context))
                    .map(cached -> new TrialResult(key, topK, cached));
        });
    }

    private static boolean retained(ResourceSelection selection) {
        return ArticleAiContextAdapter.ChatPassages.RETAINED_VERSION.equals(selection.rangeRef());
    }

    private Mono<List<ResourceVersionRef>> fixed(ResourceSelection selection, ChatMaterialPreparation prepared, ExecutionContext context) {
        var audience = audience(selection, prepared.conversationId(), context);
        var proof = trialCache.verify(selection.credential(), audience);
        var refs = proof.items().stream().map(ArticleChatTrialCache.SignedEvidence::reference).toList();
        return sources.contents(refs, context).map(texts -> {
            for (int i = 0; i < refs.size(); i++) {
                if (!ContentDigests.sha256(texts.get(i)).equals(proof.items().get(i).excerptDigest())) {
                    throw ArticleChatTrialCache.invalid();
                }
            }
            prepared.remember(context, refs, texts);
            return refs;
        });
    }

    private Mono<TrialResult> cached(Query query, String conversation, ExecutionContext context) {
        return cached(query, null, conversation, context);
    }

    private Mono<TrialResult> cached(Query query, String chapter, String conversation, ExecutionContext context) {
        var audience = audience(query.selection(), conversation, context);
        return authorized(query, context, false).flatMap(facts -> {
            var scope = facts.scope();
            String fingerprint = ContentDigests.key("article-chat-md1", query.engine().strategyVersion(), query.model(), facts.digest(),
                    Long.toString(scope.version()), Long.toString(scope.fence()), Integer.toString(topK),
                    java.util.Objects.toString(chapter, ""));
            String key = trialCache.key(audience, fingerprint, query.question());
            return trialCache.prepare(key, audience, () -> authorized(query, context, true)
                            .filter(body -> sameIndex(facts, body))
                            .switchIfEmpty(Mono.error(() -> new ArticleFailure(SOURCE_CHANGED)))
                            .flatMap(ready -> query.engine().find(ready.scope(), ready.document(), query.question(), topK, chapter)
                                    .publishOn(Schedulers.boundedElastic()).map(refs -> {
                                        var texts = ArticleAiContextAdapter.fixedEvidence(refs, ready.document().json());
                                        return IntStream.range(0, refs.size())
                                                .mapToObj(i -> new ArticleChatTrialCache.Evidence(refs.get(i), texts.get(i))).toList();
                                    }).delayUntil(result -> recheck(query, context, facts))))
                    .delayUntil(result -> recheck(query, context, facts))
                    .map(cached -> new TrialResult(key, topK, cached));
        });
    }

    private Mono<Void> recheck(Query query, ExecutionContext context, Ready before) {
        return authorized(query, context, false).filter(current -> sameIndex(before, current))
                .switchIfEmpty(Mono.error(() -> new ArticleFailure(SOURCE_CHANGED))).then();
    }

    private static boolean sameIndex(Ready before, Ready current) {
        return before.scope().equals(current.scope()) && before.digest().equals(current.digest());
    }

    private Mono<Ready> authorized(Query query, ExecutionContext context, boolean loadBody) {
        return transactions.readOnly(() -> sources.pin(whole(query.selection()), context)
                .flatMap(ref -> state(query.target(), query.revision(), query.model(), loadBody)));
    }

    private Mono<Void> currentFormal(ResourceSelection selection, ExecutionContext context) {
        var expected = ArticleAiContextAdapter.fixedVersion(selection.version());
        var target = target(selection, context);
        return transactions.readOnly(() -> sources.pin(whole(selection), context).then(database.sql("""
                SELECT current_revision FROM arte_article_document
                WHERE tenant_id = :tenant AND workspace_id = :space AND id = :article AND state = 'ACTIVE'
                """).bind("tenant", target.scope().tenantId()).bind("space", target.scope().workspaceId())
                .bind("article", target.articleId()).mapValue(Long.class).one()))
                .filter(rev -> rev == expected).switchIfEmpty(Mono.error(ArticleChatTrialCache::invalid)).then();
    }

    private Query query(ResourceSelection selection, String question, ExecutionContext context) {
        var engine = retrieval.getIfAvailable();
        if (engine == null) throw new ArticleFailure(INDEX_NOT_READY);
        return new Query(selection, question, target(selection, context), ArticleAiContextAdapter.fixedVersion(selection.version()),
                engine.modelKey(), engine);
    }

    private static Target target(ResourceSelection selection, ExecutionContext context) {
        return new Target(new Scope(context.authorization().tenantId(), context.authorization().workspaceId()), selection.resourceId());
    }

    private static ResourceSelection whole(ResourceSelection selection) {
        return new ResourceSelection(selection.resourceType(), selection.resourceId(), selection.version(), null, null, null, null);
    }

    private static ArticleChatTrialCache.Audience audience(ResourceSelection selection, String conversation, ExecutionContext context) {
        return ArticleChatTrialCache.Audience.from(context, conversation, selection.resourceId(), selection.version(),
                selection.draftId(), selection.draftRevision());
    }

    public record TrialEvidence(int index, ResourceVersionRef reference, String markdown, int characters, int estimatedInputTokens) {
    }

    public record TrialPreview(String token, int topK, Instant expiresAt, List<TrialEvidence> evidence) {
    }

    private record TrialResult(String token, int topK, ArticleChatTrialCache.Cached data) {
        TrialPreview preview() {
            var entries = data.items();
            var visible = IntStream.range(0, entries.size()).mapToObj(i -> {
                var entry = entries.get(i);
                String text = entry.markdown();
                int previewEnd = text.offsetByCodePoints(0, Math.min(2_048, text.codePointCount(0, text.length())));
                var digest = ContentDigests.sha256(text);
                var fragment = new ContextSnapshot.Fragment(ContextSnapshot.Origin.USER_SELECTED,
                        new SourceRef(ContentDigests.key(entry.reference().resourceId(), digest), entry.reference(), digest),
                        text, text.length());
                int tokens = TextInputs.resourceText(fragment).getBytes(StandardCharsets.UTF_8).length;
                return new TrialEvidence(i, entry.reference(), text.substring(0, previewEnd), text.length(), tokens);
            }).toList();
            return new TrialPreview(token, topK, data.expiresAt(), visible);
        }
    }

    private record Query(ResourceSelection selection, String question, Target target, long revision,
                         String model, ArticlePassageRetrieval engine) {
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
