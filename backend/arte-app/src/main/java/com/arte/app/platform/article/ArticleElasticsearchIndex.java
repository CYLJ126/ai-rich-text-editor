package com.arte.app.platform.article;

import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.core.pojo.platform.Scope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static com.arte.article.contract.ArticleContracts.*;

/**
 * 将私有和公开关键词投影写入独立的版本化索引。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
final class ArticleElasticsearchIndex implements ArticleSearchIndex {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SCHEMA = "v1";
    private static final String MAPPING = """
            {"mappings":{"dynamic":"strict","properties":{
              "tenant_id":{"type":"keyword"}, "workspace_id":{"type":"keyword"},
              "resource_id":{"type":"keyword"}, "content_version":{"type":"long"},
              "source_version":{"type":"long"}, "generation":{"type":"keyword"}, "tombstone":{"type":"boolean"},
              "title":{"type":"wildcard"}, "body":{"type":"wildcard"}
            }}}
            """;
    private final Rest5Client client;
    private final String namespace;
    private final Set<String> ready = ConcurrentHashMap.newKeySet();

    ArticleElasticsearchIndex(Rest5Client client, String namespace) {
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
        ensure(name);
        Request request = new Request("PUT", "/" + name + "/_doc/" + projection.id());
        // 删除同代文档时墓碑优先，后续正式版本仍可覆盖旧墓碑。
        long version = Math.addExact(Math.multiplyExact(projection.sourceVersion(), 2), projection.tombstone() ? 2 : 1);
        request.addParameter("version_type", "external_gte");
        request.addParameter("version", Long.toString(version));
        request.setJsonEntity(JSON.writeValueAsString(Map.of(
                "tenant_id", projection.scope().tenantId(), "workspace_id", projection.scope().workspaceId(),
                "resource_id", projection.id(), "source_version", projection.sourceVersion(),
                "content_version", projection.contentVersion(), "generation", generation, "tombstone", projection.tombstone(),
                "title", projection.items().stream().map(Text::title).toList(),
                "body", projection.items().stream().map(Text::body).toList())));
        try {
            client.performRequest(request);
        } catch (ResponseException failure) {
            if (failure.getResponse().getStatusCode() != 409) {
                throw new IllegalStateException("Article index write failed");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Article index write unavailable");
        }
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
        request.setJsonEntity(JSON.writeValueAsString(Map.of(
                "size", ids.size(), "track_total_hits", false, "_source", List.of("resource_id", "content_version"),
                "query", Map.of("bool", Map.of(
                        "filter", List.of(Map.of("terms", Map.of("resource_id", ids)),
                                Map.of("term", Map.of("tenant_id", scope.tenantId())),
                                Map.of("term", Map.of("workspace_id", scope.workspaceId())),
                                Map.of("term", Map.of("generation", generation)),
                                Map.of("term", Map.of("tombstone", false))),
                        "should", List.of(Map.of("wildcard", Map.of("title", wildcardParams)),
                                Map.of("wildcard", Map.of("body", wildcardParams))),
                        "minimum_should_match", 1)))));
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
            ensure(name);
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

    private void ensure(String name) {
        if (ready.contains(name)) {
            return;
        }
        try {
            if (client.performRequest(new Request("HEAD", "/" + name)).getStatusCode() == 200) {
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
        create.setJsonEntity(MAPPING);
        try {
            client.performRequest(create);
        } catch (ResponseException failure) {
            try {
                if (!json(failure.getResponse()).path("error").path("type").asString("").equals("resource_already_exists_exception")) {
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

    private String index(Kind kind, String generation) {
        if (!generation.matches("[a-z0-9][a-z0-9-]{0,63}")) {
            throw new IllegalArgumentException("Invalid article index generation");
        }
        return (kind == Kind.PRIVATE ? PRIVATE_INDEX_PREFIX : PUBLIC_INDEX_PREFIX) + SCHEMA + "-" + namespace + "-" + generation;
    }

    private static JsonNode json(Response response) throws IOException {
        try (InputStream content = response.getEntity().getContent()) {
            return JSON.readTree(content);
        }
    }
}
