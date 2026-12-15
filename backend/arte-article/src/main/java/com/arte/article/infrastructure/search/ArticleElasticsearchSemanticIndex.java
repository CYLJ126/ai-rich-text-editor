package com.arte.article.infrastructure.search;

import co.elastic.clients.elasticsearch._types.Conflicts;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.core.es.ElasticsearchBulkBatches;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文章语义索引
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/13 17:40 ✾
 */
public final class ArticleElasticsearchSemanticIndex implements ArticleSemanticIndex {
    private static final JsonMapper JSON = JsonMapper.builder().propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
    private static final ClassPathResource MAPPING =
            new ClassPathResource("es/mappings/article-chunks-" + SCHEMA_VERSION + ".json");
    private static final List<QuestionAlias> QUESTION_ALIASES = List.of(
            new QuestionAlias("安静时段", List.of("quiet hours", "quiet period")),
            new QuestionAlias("告示", List.of("notice")),
            new QuestionAlias("补办", List.of("replacement")),
            new QuestionAlias("回执", List.of("receipt")),
            new QuestionAlias("领取", List.of("collect", "collected", "pickup")),
            new QuestionAlias("激活", List.of("activation", "activate")),
            new QuestionAlias("卡", List.of("card")));

    private record QuestionAlias(String term, List<String> phrases) {
    }

    private final ReactiveElasticsearchClient client;
    private final JsonNode mapping = readMapping();
    private final String prefix;
    private final Set<String> ready = ConcurrentHashMap.newKeySet();

    public ArticleElasticsearchSemanticIndex(ReactiveElasticsearchClient client, String namespace) {
        if (!namespace.matches("[a-z0-9][a-z0-9-]{0,31}"))
            throw new IllegalArgumentException("Invalid article ES namespace");
        this.client = client;
        this.prefix = "arte-article-chunks-" + SCHEMA_VERSION + "-" + namespace + "-";
    }

    @Override
    public Map<String, float[]> existing(Model model, Target target, Collection<String> digests) {
        return existingReactive(model, target, digests).block();
    }

    @Override
    public Mono<Map<String, float[]>> existingReactive(Model model, Target target, Collection<String> digests) {
        if (digests.isEmpty()) return Mono.just(Map.of());
        Map<String, Object> filters = Map.of("filter", List.of(
                term("scope", scope(target.scope())), term("article_id", target.articleId()), terms("digest", digests),
                Map.of("exists", Map.of("field", "vector"))));
        return hits(name(model), Map.of("size", digests.size(), "track_total_hits", false,
                        "_source", List.of("digest"), "fields", List.of("vector"),
                        "collapse", Map.of("field", "digest"), "query", Map.of("bool", filters)), true)
                .map(hits -> {
                    Map<String, float[]> vectors = new HashMap<>();
                    for (var hit : hits) {
                        var field = hit.fields().get("vector");
                        if (field == null) continue;
                        JsonNode values = field.to(JsonNode.class);
                        JsonNode vector = values.path(0).isArray() ? values.path(0) : values;
                        if (vector.size() != model.dimension()) continue;
                        float[] result = new float[vector.size()];
                        for (int i = 0; i < result.length; i++) result[i] = (float) vector.path(i).asDouble();
                        vectors.put(Objects.requireNonNull(hit.source()).path("digest").asString(), result);
                    }
                    return vectors;
                });
    }

    @Override
    public void put(Model model, Target target, long version, long fence, long revision, List<Passage> passages) {
        putReactive(model, target, version, fence, revision, passages).block();
    }

    @Override
    public Mono<Void> putReactive(Model model, Target target, long version, long fence, long revision, List<Passage> passages) {
        String name = name(model);
        List<BulkOperation> operations = passages.stream().map(passage -> {
            JsonNode document = JSON.valueToTree(Map.ofEntries(
                    Map.entry("scope", scope(target.scope())), Map.entry("tenant_id", target.scope().tenantId()),
                    Map.entry("workspace_id", target.scope().workspaceId()), Map.entry("article_id", target.articleId()),
                    Map.entry("article_key", ArticleSemanticIndex.articleKey(target.articleId(), version, fence)),
                    Map.entry("version", version), Map.entry("fence", fence), Map.entry("revision", revision),
                    Map.entry("chunk_id", passage.chunkId()), Map.entry("chunk_ordinal", passage.chunkOrdinal()),
                    Map.entry("chunk_type", passage.chunkType()), Map.entry("heading_path", passage.headingPath()),
                    Map.entry("source_ranges", passage.sourceRanges()), Map.entry("from", passage.from()), Map.entry("to", passage.to()),
                    Map.entry("digest", passage.digest()), Map.entry("content", passage.content())));
            return BulkOperation.of(op -> op.index(write -> write.index(name).id(passage.id()).document(document)));
        }).toList();
        return ensure(model, name).then(Mono.defer(() -> bulk(name, operations)));
    }

    @Override
    public void putVectors(Model model, List<Vector> vectors) {
        putVectorsReactive(model, vectors).block();
    }

    @Override
    public Mono<Void> putVectorsReactive(Model model, List<Vector> vectors) {
        String name = name(model);
        return bulk(name, vectors.stream().map(vector -> BulkOperation.of(op -> op.update(update -> update.index(name)
                .id(vector.id()).action(action -> action.doc(Map.of("vector", vector.values())))))).toList());
    }

    private Mono<Void> bulk(String name, List<BulkOperation> operations) {
        var batches = ElasticsearchBulkBatches.partition(operations, client._transport().jsonpMapper());
        return Flux.fromIterable(batches).concatMap(batch ->
                client.bulk(request -> request.operations(batch).refresh(Refresh.WaitFor)).doOnNext(response -> {
                    if (response.items().size() != batch.size()) {
                        throw new IllegalStateException("Incomplete article chunk bulk");
                    }
                    for (int i = 0; i < batch.size(); i++) {
                        var operation = batch.get(i);
                        var item = response.items().get(i);
                        String id = operation.isIndex() ? operation.index().id() : operation.update().id();
                        if (!name.equals(item.index()) || !id.equals(item.id())) {
                            throw new IllegalStateException("Mismatched article chunk bulk item");
                        }
                        if (item.error() != null || item.status() < 200 || item.status() >= 300) {
                            throw new IllegalStateException("Article chunk bulk item failed, HTTP " + item.status());
                        }
                    }
                }), 1).then();
    }

    @Override
    public void prune(Model model, Target target, long beforeVersion, long beforeFence) {
        pruneReactive(model, target, beforeVersion, beforeFence).block();
    }

    @Override
    public Mono<Void> pruneReactive(Model model, Target target, long beforeVersion, long beforeFence) {
        Map<String, Object> olderVersion = Map.of("range", Map.of("version", Map.of("lt", beforeVersion)));
        Map<String, Object> sameVersion = Map.of("term", Map.of("version", beforeVersion));
        Map<String, Object> lowerFence = Map.of("range", Map.of("fence", Map.of("lt", beforeFence)));
        Map<String, Object> olderAttempt = Map.of("bool", Map.of("filter", List.of(sameVersion, lowerFence)));
        List<Object> filters = List.of(term("scope", scope(target.scope())), term("article_id", target.articleId()),
                Map.of("bool", Map.of("should", List.of(olderVersion, olderAttempt), "minimum_should_match", 1)));
        String body = JSON.writeValueAsString(Map.of("query", Map.of("bool", Map.of("filter", filters))));
        return client.deleteByQuery(request -> request.index(name(model)).refresh(true).conflicts(Conflicts.Proceed)
                        .withJson(new StringReader(body))).doOnNext(response -> {
                    if (Boolean.TRUE.equals(response.timedOut()) || !response.failures().isEmpty()) {
                        throw new IllegalStateException("Article vector cleanup incomplete");
                    }
                }).then().onErrorResume(ElasticsearchException.class,
                        failure -> failure.status() == 404 ? Mono.empty() : Mono.error(failure));
    }

    @Override
    public List<Hit> nearest(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions, int limit) {
        return nearest(model, scopes, query, excludedVersions, limit, false);
    }

    @Override
    public List<Hit> nearest(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions, int limit,
                             boolean missingAllowed) {
        return nearest(model, scopes, query, excludedVersions, limit, missingAllowed, null);
    }

    @Override
    public List<Hit> nearest(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions, int limit,
                             boolean missingAllowed, List<String> articleIds) {
        return nearestReactive(model, scopes, query, excludedVersions, limit, missingAllowed, articleIds).block();
    }

    @Override
    public Mono<List<Hit>> nearestReactive(Model model, List<Scope> scopes, float[] query, Collection<String> excludedVersions,
                                            int limit, boolean missingAllowed, List<String> articleIds) {
        if (articleIds != null && articleIds.isEmpty()) return Mono.just(List.of());
        return search(model, limit, "knn", List.of(Map.of("field", "vector", "query_vector", query, "k", limit,
                "num_candidates", limit * 3, "filter", filters(scopes, excludedVersions, articleIds))), missingAllowed);
    }

    @Override
    public List<Hit> fullText(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions, int limit) {
        return fullText(model, scopes, query, excludedVersions, limit, null);
    }

    @Override
    public List<Hit> fullText(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions, int limit,
                              List<String> articleIds) {
        return fullTextReactive(model, scopes, query, excludedVersions, limit, articleIds).block();
    }

    @Override
    public Mono<List<Hit>> fullTextReactive(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions,
                                            int limit, List<String> articleIds) {
        if (articleIds != null && articleIds.isEmpty()) return Mono.just(List.of());
        List<Object> textMatches = List.of(
                Map.of("match", Map.of("content", Map.of("query", query, "operator", "and"))),
                Map.of("match", Map.of("content", Map.of("query", query, "operator", "and", "analyzer", "ik_max_word"))));
        return search(model, limit, "query", Map.of("bool", Map.of("filter", filters(scopes, excludedVersions, articleIds),
                "should", textMatches, "minimum_should_match", 1)), true);
    }

    @Override
    public Mono<List<Hit>> questionTextReactive(Model model, List<Scope> scopes, String question, int limit, List<String> articleIds) {
        if (articleIds.isEmpty()) return Mono.just(List.of());
        return search(model, limit, "query", Map.of("bool", Map.of("filter", filters(scopes, Set.of(), articleIds),
                "should", List.of(questionTextQuery(question)), "minimum_should_match", 1)), true);
    }

    @Override
    public Mono<List<Hit>> articleKeywords(Model model, PassageScope scope, String question, int limit) {
        return search(model, limit, "query", Map.of("bool", Map.of("filter", fixedPassageFilters(scope),
                "must", questionTextQuery(question))), false);
    }

    @Override
    public Mono<List<Hit>> articleVectors(Model model, PassageScope scope, float[] query, int limit) {
        return search(model, limit, "knn", List.of(Map.of("field", "vector", "query_vector", query, "k", limit,
                "num_candidates", limit * 3, "filter", fixedPassageFilters(scope))), false);
    }

    private static List<Object> fixedPassageFilters(PassageScope scope) {
        Target target = scope.target();
        List<Object> filters = new ArrayList<>(List.of(term("scope", scope(target.scope())), term("article_id", target.articleId()),
                term("revision", scope.revision()),
                term("article_key", ArticleSemanticIndex.articleKey(target.articleId(), scope.version(), scope.fence()))));
        if (!scope.chapterChunks().isEmpty()) filters.add(Map.of("terms", Map.of("chunk_id", scope.chapterChunks().stream().sorted().toList())));
        return List.copyOf(filters);
    }

    static Map<String, Object> questionTextQuery(String question) {
        Map<String, Object> lexical = Map.of("match", Map.of("content", Map.of("query", question, "analyzer", "ik_smart",
                "operator", "or", "minimum_should_match", "2<-85%")));
        var concepts = QUESTION_ALIASES.stream().filter(alias -> question.contains(alias.term()))
                .map(alias -> bestMatch(alias.phrases().stream().map(ArticleElasticsearchSemanticIndex::englishPhrase).toList()))
                .toList();
        if (concepts.size() < 2) return lexical;
        Map<String, Object> expanded = Map.of("bool", Map.of("should", concepts, "minimum_should_match", 2));
        if (question.contains("激活") && question.contains("卡")) {
            expanded = Map.of("bool", Map.of("should", List.of(expanded, englishPhrase("card activation")),
                    "minimum_should_match", 1));
        }
        return bestMatch(List.of(lexical, expanded));
    }

    private static Map<String, Object> englishPhrase(String phrase) {
        return Map.of("match_phrase", Map.of("content", Map.of("query", phrase, "analyzer", "standard")));
    }

    private static Map<String, Object> bestMatch(List<Map<String, Object>> queries) {
        return Map.of("dis_max", Map.of("queries", queries, "tie_breaker", 0));
    }

    private List<Object> filters(List<Scope> scopes, Collection<String> excludedVersions, List<String> articleIds) {
        List<Object> filters = new ArrayList<>();
        if (!scopes.isEmpty())
            filters.add(terms("scope", scopes.stream().map(ArticleElasticsearchSemanticIndex::scope).toList()));
        if (articleIds != null) filters.add(terms("article_id", articleIds));
        if (!excludedVersions.isEmpty())
            filters.add(Map.of("bool", Map.of("must_not", terms("article_key", excludedVersions))));
        return filters;
    }

    private Mono<List<Hit>> search(Model model, int limit, String clause, Object query, boolean missingAllowed) {
        return hits(name(model), Map.of(
                "size", limit, "track_total_hits", false,
                "_source", List.of("tenant_id", "workspace_id", "article_id", "version", "fence", "revision", "chunk_id", "from", "to"),
                "sort", List.of(Map.of("_score", Map.of("order", "desc")), Map.of("article_id", Map.of("order", "asc")),
                        Map.of("version", Map.of("order", "desc")), Map.of("fence", Map.of("order", "desc")),
                        Map.of("chunk_id", Map.of("order", "asc")), Map.of("from", Map.of("order", "asc"))),
                clause, query), missingAllowed).map(hits -> hits.stream().map(hit -> {
            JsonNode source = Objects.requireNonNull(hit.source());
            Target target = new Target(new Scope(source.path("tenant_id").asString(), source.path("workspace_id").asString()),
                    source.path("article_id").asString());
            return new Hit(target, source.path("version").asLong(), source.path("fence").asLong(), source.path("revision").asLong(),
                    source.path("chunk_id").asString(), source.path("from").asInt(), source.path("to").asInt(),
                    hit.score() == null ? 0 : hit.score());
        }).toList());
    }

    private Mono<Void> ensure(Model model, String index) {
        return Mono.defer(() -> {
            if (ready.contains(index)) return Mono.empty();
            JsonNode definition = mapping.deepCopy();
            ObjectNode properties = (ObjectNode) definition.at("/mappings/properties");
            if (model.dimension() == 0) {
                properties.remove("vector");
            } else {
                ((ObjectNode) properties.path("vector")).put("dims", model.dimension());
            }
            return client.indices().create(request -> request.index(index)
                            .withJson(new StringReader(JSON.writeValueAsString(definition)))).then()
                    .onErrorResume(ElasticsearchException.class, failure ->
                            "resource_already_exists_exception".equals(failure.error().type()) ? Mono.empty() : Mono.error(failure))
                    .doOnSuccess(ignored -> ready.add(index));
        });
    }

    private Mono<List<co.elastic.clients.elasticsearch.core.search.Hit<JsonNode>>> hits(
            String index, Map<String, Object> body, boolean missingAllowed) {
        return client.search(request -> request.index(index).allowPartialSearchResults(false)
                        .withJson(new StringReader(JSON.writeValueAsString(body))), JsonNode.class)
                .map(response -> {
                    if (response.timedOut() || response.shards().failed().intValue() > 0) {
                        throw new IllegalStateException("Article vector search incomplete");
                    }
                    return response.hits().hits();
                }).onErrorResume(ElasticsearchException.class,
                        failure -> missingAllowed && failure.status() == 404
                                ? Mono.just(List.of()) : Mono.error(new IllegalStateException("Article vector search failed", failure)));
    }

    private static JsonNode readMapping() {
        try (InputStream stream = MAPPING.getInputStream()) {
            return JSON.readTree(stream);
        } catch (IOException failure) {
            throw new IllegalStateException("Article vector mapping unavailable", failure);
        }
    }

    private String name(Model model) {
        if (!model.key().matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid article chunk model key");
        return prefix + model.key();
    }

    private static String scope(Scope scope) {
        return ContentDigests.key(scope.tenantId(), scope.workspaceId());
    }

    private static Map<String, Object> term(String field, Object value) {
        return Map.of("term", Map.of(field, value));
    }

    private static Map<String, Object> terms(String field, Collection<String> values) {
        return Map.of("terms", Map.of(field, values));
    }
}
