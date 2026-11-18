package com.arte.article.infrastructure.search;

import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSemanticIndex;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.ContentDigests;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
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

    private final Rest5Client client;
    private final String prefix;
    private final Set<String> ready = ConcurrentHashMap.newKeySet();

    public ArticleElasticsearchSemanticIndex(Rest5Client client, String namespace) {
        if (!namespace.matches("[a-z0-9][a-z0-9-]{0,31}"))
            throw new IllegalArgumentException("Invalid article ES namespace");
        this.client = client;
        this.prefix = "arte-article-chunks-" + SCHEMA_VERSION + "-" + namespace + "-";
    }

    @Override
    public Map<String, float[]> existing(Model model, Target target, Collection<String> digests) {
        String index = name(model);
        Map<String, Object> filters = Map.of("filter", List.of(
                term("scope", scope(target.scope())), term("article_id", target.articleId()), terms("digest", digests),
                Map.of("exists", Map.of("field", "vector"))));
        Request request = request("POST", index, "_search", Map.of(
                "size", digests.size(), "track_total_hits", false,
                "_source", List.of("digest"), "fields", List.of("vector"),
                "collapse", Map.of("field", "digest"), "query", Map.of("bool", filters)));
        Map<String, float[]> vectors = new HashMap<>();
        for (JsonNode hit : hits(request, true)) {
            JsonNode field = hit.path("fields").path("vector");
            JsonNode vector = field.path(0).isArray() ? field.path(0) : field;
            if (vector.size() != model.dimension()) continue;
            float[] values = new float[vector.size()];
            for (int i = 0; i < values.length; i++) values[i] = (float) vector.path(i).asDouble();
            vectors.put(hit.path("_source").path("digest").asString(), values);
        }
        return vectors;
    }

    @Override
    public void put(Model model, Target target, long version, long fence, long revision, List<Passage> passages) {
        String name = name(model);
        ensure(model, name);
        StringBuilder body = new StringBuilder();
        for (Passage passage : passages) {
            body.append(JSON.writeValueAsString(Map.of("index", Map.of("_id", passage.id())))).append('\n');
            body.append(JSON.writeValueAsString(Map.ofEntries(
                    Map.entry("scope", scope(target.scope())), Map.entry("tenant_id", target.scope().tenantId()),
                    Map.entry("workspace_id", target.scope().workspaceId()), Map.entry("article_id", target.articleId()),
                    Map.entry("article_key", ArticleSemanticIndex.articleKey(target.articleId(), version, fence)),
                    Map.entry("version", version), Map.entry("fence", fence), Map.entry("revision", revision),
                    Map.entry("chunk_id", passage.chunkId()), Map.entry("chunk_ordinal", passage.chunkOrdinal()),
                    Map.entry("chunk_type", passage.chunkType()), Map.entry("heading_path", passage.headingPath()),
                    Map.entry("source_ranges", passage.sourceRanges()), Map.entry("from", passage.from()), Map.entry("to", passage.to()),
                    Map.entry("digest", passage.digest()), Map.entry("content", passage.content())))).append('\n');
        }
        bulk(name, body);
    }

    @Override
    public void putVectors(Model model, List<Vector> vectors) {
        StringBuilder body = new StringBuilder();
        for (Vector vector : vectors) {
            body.append(JSON.writeValueAsString(Map.of("update", Map.of("_id", vector.id())))).append('\n');
            body.append(JSON.writeValueAsString(Map.of("doc", Map.of("vector", vector.values())))).append('\n');
        }
        bulk(name(model), body);
    }

    private void bulk(String name, StringBuilder body) {
        Request request = new Request("POST", "/" + name + "/_bulk");
        request.addParameter("refresh", "wait_for");
        request.setJsonEntity(body.toString());
        if (send(request, false).path("errors").asBoolean(true))
            throw new IllegalStateException("Article chunk bulk write failed");
    }

    @Override
    public void prune(Model model, Target target, long beforeVersion, long beforeFence) {
        Map<String, Object> olderVersion = Map.of("range", Map.of("version", Map.of("lt", beforeVersion)));
        Map<String, Object> sameVersion = Map.of("term", Map.of("version", beforeVersion));
        Map<String, Object> lowerFence = Map.of("range", Map.of("fence", Map.of("lt", beforeFence)));
        Map<String, Object> olderAttempt = Map.of("bool", Map.of("filter", List.of(sameVersion, lowerFence)));
        List<Object> filters = List.of(term("scope", scope(target.scope())), term("article_id", target.articleId()),
                Map.of("bool", Map.of("should", List.of(olderVersion, olderAttempt), "minimum_should_match", 1)));
        Request request = request("POST", name(model), "_delete_by_query",
                Map.of("query", Map.of("bool", Map.of("filter", filters))));
        request.addParameter("refresh", "true");
        request.addParameter("conflicts", "proceed");
        JsonNode response = send(request, true);
        if (response != null && (response.path("timed_out").asBoolean() || !response.path("failures").isEmpty())) {
            throw new IllegalStateException("Article vector cleanup incomplete");
        }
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
        if (articleIds != null && articleIds.isEmpty()) return List.of();
        return search(model, limit, "knn", Map.of("field", "vector", "query_vector", query, "k", limit,
                "num_candidates", limit * 3, "filter", filters(scopes, excludedVersions, articleIds)), missingAllowed);
    }

    @Override
    public List<Hit> fullText(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions, int limit) {
        return fullText(model, scopes, query, excludedVersions, limit, null);
    }

    @Override
    public List<Hit> fullText(Model model, List<Scope> scopes, String query, Collection<String> excludedVersions, int limit,
                              List<String> articleIds) {
        if (articleIds != null && articleIds.isEmpty()) return List.of();
        List<Object> textMatches = List.of(
                Map.of("match", Map.of("content", Map.of("query", query, "operator", "and"))),
                Map.of("match", Map.of("content", Map.of("query", query, "operator", "and", "analyzer", "ik_max_word"))));
        return search(model, limit, "query", Map.of("bool", Map.of("filter", filters(scopes, excludedVersions, articleIds),
                "should", textMatches, "minimum_should_match", 1)), true);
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

    private List<Hit> search(Model model, int limit, String clause, Map<String, Object> query, boolean missingAllowed) {
        Request request = request("POST", name(model), "_search", Map.of(
                "size", limit, "track_total_hits", false,
                "_source", List.of("tenant_id", "workspace_id", "article_id", "version", "fence", "revision", "chunk_id", "from", "to"),
                "sort", List.of(Map.of("_score", "desc"), Map.of("article_id", "asc"),
                        Map.of("version", "desc"), Map.of("fence", "desc"), Map.of("chunk_id", "asc"), Map.of("from", "asc")),
                clause, query));
        request.addParameter("allow_partial_search_results", "false");
        List<Hit> result = new ArrayList<>();
        for (JsonNode hit : hits(request, missingAllowed)) {
            JsonNode source = hit.path("_source");
            Target target = new Target(new Scope(source.path("tenant_id").asString(), source.path("workspace_id").asString()),
                    source.path("article_id").asString());
            result.add(new Hit(target, source.path("version").asLong(), source.path("fence").asLong(), source.path("revision").asLong(),
                    source.path("chunk_id").asString(), source.path("from").asInt(), source.path("to").asInt(),
                    hit.path("_score").asDouble()));
        }
        return result;
    }

    private void ensure(Model model, String index) {
        if (ready.contains(index)) return;
        Request create = new Request("PUT", "/" + index);
        try (InputStream stream = MAPPING.getInputStream()) {
            JsonNode mapping = JSON.readTree(stream);
            ObjectNode vector = (ObjectNode) mapping.at("/mappings/properties/vector");
            if (model.dimension() == 0) {
                ((ObjectNode) mapping.at("/mappings/properties")).remove("vector");
            } else {
                vector.put("dims", model.dimension());
            }
            create.setJsonEntity(JSON.writeValueAsString(mapping));
            Response response = client.performRequest(create);
            if (response.getStatusCode() >= 300 && !alreadyExists(response)) {
                throw new IllegalStateException("Article vector index creation failed");
            }
        } catch (ResponseException failure) {
            try {
                if (!alreadyExists(failure.getResponse())) {
                    throw new IllegalStateException("Article vector index creation failed");
                }
            } catch (IOException unavailable) {
                throw new IllegalStateException("Article vector index unavailable", unavailable);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Article vector index unavailable", failure);
        }
        ready.add(index);
    }

    private static boolean alreadyExists(Response response) throws IOException {
        return "resource_already_exists_exception".equals(json(response).path("error").path("type").asString());
    }

    private JsonNode hits(Request request, boolean missingAllowed) {
        JsonNode response = send(request, missingAllowed);
        if (response == null) return JSON.createArrayNode();
        if (response.path("timed_out").asBoolean() || response.path("_shards").path("failed").asInt() > 0) {
            throw new IllegalStateException("Article vector search incomplete");
        }
        JsonNode hits = response.path("hits").path("hits");
        if (!hits.isArray()) throw new IllegalStateException("Invalid article vector search response");
        return hits;
    }

    private JsonNode send(Request request, boolean missingAllowed) {
        try {
            Response response = client.performRequest(request);
            if (response.getStatusCode() >= 300) {
                if (missingAllowed && response.getStatusCode() == 404) return null;
                throw new IllegalStateException("Article vector index request failed, HTTP " + response.getStatusCode());
            }
            return json(response);
        } catch (ResponseException failure) {
            if (missingAllowed && failure.getResponse().getStatusCode() == 404) return null;
            throw new IllegalStateException("Article vector index request failed", failure);
        } catch (IOException failure) {
            throw new IllegalStateException("Article vector index unavailable", failure);
        }
    }

    private static Request request(String method, String index, String operation, Object payload) {
        Request request = new Request(method, "/" + index + "/" + operation);
        request.setJsonEntity(JSON.writeValueAsString(payload));
        return request;
    }

    private static JsonNode json(Response response) throws IOException {
        try (InputStream stream = response.getEntity().getContent()) {
            return JSON.readTree(stream);
        }
    }

    private String name(Model model) {
        if (!model.key().matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid article chunk model key");
        return prefix + model.key();
    }

    private static String scope(Scope scope) {
        return ContentDigests.key(scope.tenantId(), scope.workspaceId());
    }

    private static Map<String, Object> term(String field, String value) {
        return Map.of("term", Map.of(field, value));
    }

    private static Map<String, Object> terms(String field, Collection<String> values) {
        return Map.of("terms", Map.of(field, values));
    }
}
