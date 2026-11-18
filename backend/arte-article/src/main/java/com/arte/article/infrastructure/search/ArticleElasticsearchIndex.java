package com.arte.article.infrastructure.search;

import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.core.pojo.platform.Scope;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static com.arte.article.contract.ArticleContracts.*;

/**
 * 将私有和公开关键词投影写入独立的版本化索引。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleElasticsearchIndex implements ArticleSearchIndex {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String METADATA_SCHEMA = "v2";
    private static final ClassPathResource METADATA_MAPPING = new ClassPathResource("es/mappings/article-metadata-v2.json");
    private static final ClassPathResource PUBLIC_MAPPING = new ClassPathResource("es/mappings/article-keyword-v1.json");
    private final Rest5Client client;
    private final String namespace;
    private final Set<String> ready = ConcurrentHashMap.newKeySet();

    public ArticleElasticsearchIndex(Rest5Client client, String namespace) {
        if (!namespace.matches("[a-z0-9][a-z0-9-]{0,31}")) {
            throw new IllegalArgumentException("Invalid article ES namespace");
        }
        this.client = client;
        this.namespace = namespace;
    }

    @Override
    public void put(String generation, Projection projection) {
        resourceId(projection.id());
        String name = index(projection.kind(), generation);
        ensure(name, projection.kind());
        Map<String, Object> document = new HashMap<>(Map.of(
                "tenant_id", projection.scope().tenantId(), "workspace_id", projection.scope().workspaceId(),
                "resource_id", projection.id(), "source_version", projection.sourceVersion(),
                "content_version", projection.contentVersion(), "generation", generation, "tombstone", projection.tombstone(),
                "title", projection.items().stream().map(Text::title).toList()));
        if (projection.kind() == Kind.PRIVATE) {
            document.put("projection_key", ArticleSearchIndex.projectionKey(projection.id(), generation));
            document.put("summary", projection.items().stream().map(Text::summary).toList());
            Facets facets = projection.facets();
            if (facets != null) {
                document.put("author", facets.author());
                document.put("catalog_id", facets.catalogId());
                document.put("character_count", facets.characterCount());
                document.put("tag_ids", facets.tagIds());
                document.put("tag_names", facets.tagNames());
                document.put("update_time", facets.updateTime().toString());
                document.put("create_time", facets.createTime().toString());
            }
        } else {
            document.put("body", projection.items().stream().map(Text::body).toList());
        }
        Request request;
        if (projection.publicTags()) {
            long tagRevision = projection.facets() == null ? 0 : projection.facets().tagRevision();
            document.put("tag_revision", tagRevision);
            request = new Request("POST", "/" + name + "/_update/" + projection.id());
            request.addParameter("retry_on_conflict", "6");
            request.setJsonEntity(JSON.writeValueAsString(Map.of("scripted_upsert", true, "upsert", Map.of(),
                    "script", Map.of("source", """
                            def incoming = params.document;
                            def old = ctx._source;
                            if (ctx.op == 'create' || old.source_version < incoming.source_version ||
                                (old.source_version == incoming.source_version &&
                                 (incoming.tombstone || (!old.tombstone &&
                                  (old.tag_revision == null || old.tag_revision <= incoming.tag_revision))))) {
                                ctx._source = incoming;
                            } else {
                                ctx.op = 'noop';
                            }
                            """, "params", Map.of("document", document)))));
        } else {
            request = new Request("PUT", "/" + name + "/_doc/" + projection.id());
            long version = Math.addExact(Math.multiplyExact(projection.sourceVersion(), 2), projection.tombstone() ? 2 : 1);
            request.addParameter("version_type", "external_gte");
            request.addParameter("version", Long.toString(version));
            request.setJsonEntity(JSON.writeValueAsString(document));
        }
        try {
            int status = client.performRequest(request).getStatusCode();
            if (status >= 300 && (status != 409 || projection.publicTags()))
                throw new IllegalStateException("Article index write failed, HTTP " + status);
        } catch (ResponseException failure) {
            if (failure.getResponse().getStatusCode() != 409 || projection.publicTags()) {
                throw new IllegalStateException("Article index write failed");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Article index write unavailable");
        }
    }

    @Override
    public List<TitleHit> searchTitles(List<Scope> scopes, String keyword, Collection<String> excludedKeys, int limit, Filters facets) {
        return searchTitles(scopes, keyword, excludedKeys, limit, facets, false);
    }

    @Override
    public List<TitleHit> searchTitles(List<Scope> scopes, String keyword, Collection<String> excludedKeys, int limit,
                                       Filters facets, boolean titleOnly) {
        List<Object> filters = new ArrayList<>();
        filters.add(term("tombstone", false));
        if (!scopes.isEmpty()) {
            var selected = scopes.stream().map(scope -> Map.of("bool", Map.of("filter", List.of(
                    term("tenant_id", scope.tenantId()), term("workspace_id", scope.workspaceId()))))).toList();
            filters.add(Map.of("bool", Map.of("should", selected, "minimum_should_match", 1)));
        }
        if (!excludedKeys.isEmpty())
            filters.add(Map.of("bool", Map.of("must_not", Map.of("terms", Map.of("projection_key", excludedKeys)))));
        if (facets != null) {
            if (facets.author() != null) filters.add(term("author", facets.author()));
            if (facets.catalogId() != null) filters.add(term("catalog_id", facets.catalogId()));
            facets.tagIds().forEach(id -> filters.add(term("tag_ids", id)));
            facets.tagNames().forEach(tag -> filters.add(term("tag_names", tag)));
            range(filters, "character_count", facets.minCharacterCount(), facets.maxCharacterCount());
            range(filters, "update_time", iso(facets.updatedFrom()), iso(facets.updatedTo()));
            range(filters, "create_time", iso(facets.createdFrom()), iso(facets.createdTo()));
        }
        Request request = new Request("POST", "/" + privatePrefix() + "*/_search");
        request.addParameter("allow_no_indices", "true");
        request.addParameter("allow_partial_search_results", "false");
        request.setJsonEntity(JSON.writeValueAsString(Map.of(
                "size", limit, "track_total_hits", false,
                "sort", List.of(Map.of("_score", "desc"), Map.of("resource_id", "asc"), Map.of("projection_key", "asc")),
                "_source", List.of("tenant_id", "workspace_id", "resource_id", "generation", "content_version"),
                "query", Map.of("bool", Map.of("filter", filters, "must", titleOnly
                        ? Map.of("match", Map.of("title", Map.of("query", keyword, "operator", "and")))
                        : titleQuery(keyword))))));
        try {
            Response response = client.performRequest(request);
            if (response.getStatusCode() >= 300) throw new IllegalStateException("Article metadata search failed");
            JsonNode result = json(response);
            if (result.path("timed_out").asBoolean() || result.path("_shards").path("failed").asInt() > 0) {
                throw new IllegalStateException("Article metadata search incomplete");
            }
            List<TitleHit> matches = new ArrayList<>();
            for (JsonNode hit : result.path("hits").path("hits")) {
                JsonNode source = hit.path("_source");
                Target target = new Target(new Scope(source.path("tenant_id").asString(), source.path("workspace_id").asString()),
                        source.path("resource_id").asString());
                matches.add(new TitleHit(target, source.path("generation").asString(), source.path("content_version").asLong(),
                        hit.path("_score").asDouble()));
            }
            return matches;
        } catch (IOException failure) {
            throw new IllegalStateException("Article metadata search unavailable", failure);
        }
    }

    private static String iso(Instant time) {
        return time == null ? null : time.toString();
    }

    private static void range(List<Object> filters, String field, Object from, Object to) {
        if (from == null && to == null) return;
        Map<String, Object> bounds = new HashMap<>();
        if (from != null) bounds.put("gte", from);
        if (to != null) bounds.put("lte", to);
        filters.add(Map.of("range", Map.of(field, bounds)));
    }

    private static Map<String, Object> titleQuery(String keyword) {
        return Map.of("multi_match", Map.of("query", keyword, "fields", List.of("title^2", "summary"), "operator", "and"));
    }

    private static Map<String, Object> term(String field, Object value) {
        return Map.of("term", Map.of(field, value));
    }

    @Override
    public Set<Ref> match(String generation, Kind kind, Scope scope, List<String> ids, String keyword) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        String name = index(kind, generation);
        String wildcard = "*" + keyword.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?") + "*";
        Map<String, Object> wildcardParams = Map.of("value", wildcard, "case_insensitive", true);
        Request request = new Request("POST", "/" + name + "/_search");
        Map<String, Object> textQuery = kind == Kind.PRIVATE ? titleQuery(keyword) : Map.of("bool", Map.of(
                "should", List.of(Map.of("wildcard", Map.of("title", wildcardParams)),
                        Map.of("wildcard", Map.of("body", wildcardParams))), "minimum_should_match", 1));
        request.setJsonEntity(JSON.writeValueAsString(Map.of(
                "size", ids.size(), "track_total_hits", false, "_source", List.of("resource_id", "content_version"),
                "query", Map.of("bool", Map.of(
                        "filter", List.of(Map.of("terms", Map.of("resource_id", ids)),
                                Map.of("term", Map.of("tenant_id", scope.tenantId())),
                                Map.of("term", Map.of("workspace_id", scope.workspaceId())),
                                Map.of("term", Map.of("generation", generation)),
                                Map.of("term", Map.of("tombstone", false))),
                        "must", textQuery)))));
        try {
            JsonNode payload = json(client.performRequest(request));
            if (payload.path("timed_out").asBoolean(false) || payload.path("_shards").path("failed").asInt(0) > 0) {
                throw new IllegalStateException("Article index result is partial");
            }
            Set<Ref> result = new HashSet<>();
            for (JsonNode hit : payload.path("hits").path("hits")) {
                JsonNode source = hit.path("_source");
                result.add(new Ref(source.path("resource_id").asString(), source.path("content_version").asLong()));
            }
            return result;
        } catch (IOException failure) {
            throw new IllegalStateException("Article index search unavailable");
        }
    }

    @Override
    public void refresh(String generation) {
        for (Kind kind : Kind.values()) {
            String name = index(kind, generation);
            ensure(name, kind);
            try {
                JsonNode result = json(client.performRequest(new Request("POST", "/" + name + "/_refresh")));
                if (result.path("_shards").path("failed").asInt(0) > 0) {
                    throw new IllegalStateException("Article index refresh incomplete");
                }
            } catch (IOException failure) {
                throw new IllegalStateException("Article index refresh unavailable");
            }
        }
    }

    private void ensure(String name, Kind kind) {
        if (ready.contains(name)) {
            return;
        }
        try {
            if (client.performRequest(new Request("HEAD", "/" + name)).getStatusCode() == 200) {
                if (kind == Kind.PRIVATE) extendMetadataMapping(name);
                ready.add(name);
                return;
            }
        } catch (ResponseException failure) {
            if (failure.getResponse().getStatusCode() != 404) {
                throw new IllegalStateException("Article index status unavailable");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Article index status unavailable");
        }
        Request create = new Request("PUT", "/" + name);
        try {
            ClassPathResource mapping = kind == Kind.PRIVATE ? METADATA_MAPPING : PUBLIC_MAPPING;
            create.setJsonEntity(mapping.getContentAsString(StandardCharsets.UTF_8));
            Response response = client.performRequest(create);
            if (response.getStatusCode() >= 300 && !alreadyExists(response)) {
                throw new IllegalStateException("Article index creation failed");
            }
        } catch (ResponseException failure) {
            try {
                if (!alreadyExists(failure.getResponse())) {
                    throw new IllegalStateException("Article index creation failed");
                }
            } catch (IOException unavailable) {
                throw new IllegalStateException("Article index creation unavailable");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Article index creation unavailable");
        }
        ready.add(name);
    }

    private void extendMetadataMapping(String name) throws IOException {
        try (InputStream stream = METADATA_MAPPING.getInputStream()) {
            Request update = new Request("PUT", "/" + name + "/_mapping");
            update.setJsonEntity(JSON.writeValueAsString(JSON.readTree(stream).path("mappings")));
            int status = client.performRequest(update).getStatusCode();
            if (status >= 300)
                throw new IllegalStateException("Article metadata mapping update failed, HTTP " + status);
        }
    }

    private String index(Kind kind, String generation) {
        if (!generation.matches("[a-z0-9][a-z0-9-]{0,63}")) {
            throw new IllegalArgumentException("Invalid article index generation");
        }
        return (kind == Kind.PRIVATE ? privatePrefix() : PUBLIC_INDEX_PREFIX + "v1-" + namespace + "-") + generation;
    }

    private String privatePrefix() {
        return PRIVATE_INDEX_PREFIX + METADATA_SCHEMA + "-" + namespace + "-";
    }

    private static boolean alreadyExists(Response response) throws IOException {
        return "resource_already_exists_exception".equals(json(response).path("error").path("type").asString());
    }

    private static JsonNode json(Response response) throws IOException {
        try (InputStream content = response.getEntity().getContent()) {
            return JSON.readTree(content);
        }
    }
}
