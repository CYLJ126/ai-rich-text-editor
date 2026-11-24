package com.arte.article.infrastructure.search;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.article.spi.ArticleSearchIndex;
import com.arte.core.es.ElasticsearchBulkBatches;
import com.arte.core.pojo.platform.Scope;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.arte.article.contract.ArticleContracts.*;
import static com.arte.article.contract.ArticleErrorCode.INDEX_NOT_READY;

/**
 * 将私有和公开关键词投影写入独立的版本化索引。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 14:50 ✾
 */
public final class ArticleElasticsearchIndex implements ArticleSearchIndex {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration MATCH_TIMEOUT = Duration.ofSeconds(2);
    private static final String METADATA_SCHEMA = "v2";
    private static final ClassPathResource METADATA_MAPPING = new ClassPathResource("es/mappings/article-metadata-v2.json");
    private static final ClassPathResource PUBLIC_MAPPING = new ClassPathResource("es/mappings/article-keyword-v1.json");
    private final ReactiveElasticsearchClient client;
    private final String metadataMapping = mapping(METADATA_MAPPING);
    private final String publicMapping = mapping(PUBLIC_MAPPING);
    private final String metadataFields = JSON.writeValueAsString(JSON.readTree(metadataMapping).path("mappings"));
    private final String namespace;
    private final Set<String> ready = ConcurrentHashMap.newKeySet();

    public ArticleElasticsearchIndex(ReactiveElasticsearchClient client, String namespace) {
        if (!namespace.matches("[a-z0-9][a-z0-9-]{0,31}")) {
            throw new IllegalArgumentException("Invalid article ES namespace");
        }
        this.client = client;
        this.namespace = namespace;
    }

    @Override
    public void put(String generation, Projection projection) {
        putBatch(generation, List.of(projection)).block();
    }

    @Override
    public Mono<Void> putBatch(String generation, List<Projection> projections) {
        return Flux.fromIterable(projections.stream().collect(
                        Collectors.groupingBy(Projection::kind)).entrySet())
                .concatMap(group -> {
                    Kind kind = group.getKey();
                    String name = index(kind, generation);
                    if (kind == Kind.PUBLIC) {
                        return ensure(name, kind).thenMany(Flux.fromIterable(group.getValue()))
                                .concatMap(projection -> putPublication(name, generation, projection), 1);
                    }
                    var operations = group.getValue().stream().map(projection -> operation(name, generation, projection)).toList();
                    var batches = ElasticsearchBulkBatches.partition(operations, client._transport().jsonpMapper());
                    return ensure(name, kind).thenMany(Flux.fromIterable(batches))
                            .concatMap(batch -> write(name, batch), 1);
                }, 1).then();
    }

    private Mono<Void> write(String name, List<BulkOperation> batch) {
        return client.bulk(request -> request.operations(batch)).doOnNext(response -> {
            if (response.items().size() != batch.size()) {
                throw new IllegalStateException("Incomplete article index bulk");
            }
            for (int i = 0; i < batch.size(); i++) {
                BulkOperation operation = batch.get(i);
                var item = response.items().get(i);
                String id = operation.isIndex() ? operation.index().id() : operation.update().id();
                if (!name.equals(item.index()) || !id.equals(item.id())) {
                    throw new IllegalStateException("Mismatched article index bulk item");
                }
                if (operation.isIndex() && item.status() == 409) continue;
                if (item.error() != null || item.status() < 200 || item.status() >= 300) {
                    throw new IllegalStateException("Article index bulk item failed, HTTP " + item.status());
                }
            }
        }).then();
    }

    private BulkOperation operation(String name, String generation, Projection projection) {
        Map<String, Object> document = document(generation, projection);
        if (projection.publicTags()) {
            long tagRevision = projection.facets() == null ? 0 : projection.facets().tagRevision();
            document.put("tag_revision", tagRevision);
            return BulkOperation.of(op -> op.update(update -> update.index(name).id(projection.id()).retryOnConflict(6)
                    .action(action -> action.scriptedUpsert(true).upsert(Map.of()).script(script -> script.source(src -> src.scriptString("""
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
                            """)).params("document", JsonData.of(document))))));
        }
        return BulkOperation.of(op -> op.index(write -> write.index(name).id(projection.id()).document(document)
                .version(version(projection)).versionType(VersionType.ExternalGte)));
    }

    private Mono<Void> putPublication(String name, String generation, Projection projection) {
        return client.index(request -> request.index(name).id(projection.id()).document(document(generation, projection))
                        .version(version(projection)).versionType(VersionType.ExternalGte)).then()
                .onErrorResume(ElasticsearchException.class,
                        failure -> failure.status() == 409 ? Mono.empty() : Mono.error(failure));
    }

    private static long version(Projection projection) {
        return Math.addExact(Math.multiplyExact(projection.sourceVersion(), 2), projection.tombstone() ? 2 : 1);
    }

    private static Map<String, Object> document(String generation, Projection projection) {
        resourceId(projection.id());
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
        return document;
    }

    @Override
    public List<TitleHit> searchTitles(List<Scope> scopes, String keyword, Collection<String> excludedKeys, int limit, Filters facets) {
        return searchTitles(scopes, keyword, excludedKeys, limit, facets, false);
    }

    @Override
    public List<TitleHit> searchTitles(List<Scope> scopes, String keyword, Collection<String> excludedKeys, int limit,
                                       Filters facets, boolean titleOnly) {
        return searchTitlesReactive(scopes, keyword, excludedKeys, limit, facets, titleOnly).block();
    }

    @Override
    public Mono<List<TitleHit>> searchTitlesReactive(List<Scope> scopes, String keyword, Collection<String> excludedKeys,
                                                     int limit, Filters facets, boolean titleOnly) {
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
        return search(privatePrefix() + "*", true, Map.of(
                "size", limit, "track_total_hits", false,
                "sort", List.of(Map.of("_score", Map.of("order", "desc")), Map.of("resource_id", Map.of("order", "asc")),
                        Map.of("projection_key", Map.of("order", "asc"))),
                "_source", List.of("tenant_id", "workspace_id", "resource_id", "generation", "content_version"),
                "query", Map.of("bool", Map.of("filter", filters, "must", titleOnly
                        ? Map.of("match", Map.of("title", Map.of("query", keyword, "operator", "and")))
                        : titleQuery(keyword))))).map(hits -> hits.stream().map(hit -> {
            JsonNode source = Objects.requireNonNull(hit.source());
            Target target = new Target(new Scope(source.path("tenant_id").asString(), source.path("workspace_id").asString()),
                    source.path("resource_id").asString());
            return new TitleHit(target, source.path("generation").asString(), source.path("content_version").asLong(),
                    hit.score() == null ? 0 : hit.score());
        }).toList());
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
        return matchReactive(generation, kind, scope, ids, keyword).block();
    }

    @Override
    public Mono<Set<Ref>> matchReactive(String generation, Kind kind, Scope scope, List<String> ids, String keyword) {
        if (ids.isEmpty()) {
            return Mono.just(Set.of());
        }
        String name = index(kind, generation);
        String wildcard = "*" + keyword.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?") + "*";
        Map<String, Object> wildcardParams = Map.of("value", wildcard, "case_insensitive", true);
        Map<String, Object> textQuery = kind == Kind.PRIVATE ? titleQuery(keyword) : Map.of("bool", Map.of(
                "should", List.of(Map.of("wildcard", Map.of("title", wildcardParams)),
                        Map.of("wildcard", Map.of("body", wildcardParams))), "minimum_should_match", 1));
        return search(name, false, Map.of(
                "size", ids.size(), "track_total_hits", false, "_source", List.of("resource_id", "content_version"),
                "query", Map.of("bool", Map.of(
                        "filter", List.of(Map.of("terms", Map.of("resource_id", ids)),
                                Map.of("term", Map.of("tenant_id", scope.tenantId())),
                                Map.of("term", Map.of("workspace_id", scope.workspaceId())),
                                Map.of("term", Map.of("generation", generation)),
                                Map.of("term", Map.of("tombstone", false))),
                        "must", textQuery))))
                .timeout(MATCH_TIMEOUT, Mono.error(() -> new ArticleFailure(INDEX_NOT_READY)))
                .onErrorMap(IOException.class, failure -> new ArticleFailure(INDEX_NOT_READY))
                .map(hits -> {
                    Set<Ref> result = new HashSet<>();
                    for (var hit : hits) {
                        JsonNode source = Objects.requireNonNull(hit.source());
                        result.add(new Ref(source.path("resource_id").asString(), source.path("content_version").asLong()));
                    }
                    return result;
                });
    }

    private Mono<List<Hit<JsonNode>>> search(String name, boolean allowNoIndices, Map<String, Object> body) {
        return Mono.defer(() -> client.search(request -> request.index(name).allowNoIndices(allowNoIndices).allowPartialSearchResults(false)
                        .withJson(new StringReader(JSON.writeValueAsString(body))), JsonNode.class))
                .map(response -> {
                    if (response.timedOut() || response.shards().failed().intValue() > 0) {
                        throw new IllegalStateException("Article index result is partial");
                    }
                    return response.hits().hits();
                });
    }

    @Override
    public void refresh(String generation) {
        refreshReactive(generation).block();
    }

    @Override
    public Mono<Void> refreshReactive(String generation) {
        return Flux.fromArray(Kind.values()).concatMap(kind -> {
            String name = index(kind, generation);
            return ensure(name, kind).then(Mono.defer(() -> client.indices().refresh(request -> request.index(name))))
                    .doOnNext(response -> {
                        if (response.shards().failed().intValue() > 0) {
                            throw new IllegalStateException("Article index refresh incomplete");
                        }
                    });
        }, 1).then();
    }

    private Mono<Void> ensure(String name, Kind kind) {
        return Mono.defer(() -> {
            if (ready.contains(name)) return Mono.empty();
            return client.indices().exists(request -> request.index(name)).flatMap(exists -> {
                if (exists.value()) {
                    return kind == Kind.PRIVATE ? extendMetadataMapping(name) : Mono.empty();
                }
                String mapping = kind == Kind.PRIVATE ? metadataMapping : publicMapping;
                return client.indices().create(request -> request.index(name).withJson(new StringReader(mapping))).then()
                        .onErrorResume(ElasticsearchException.class, failure -> {
                            if (!"resource_already_exists_exception".equals(failure.error().type())) return Mono.error(failure);
                            return kind == Kind.PRIVATE ? extendMetadataMapping(name) : Mono.empty();
                        });
            }).doOnSuccess(ignored -> ready.add(name));
        });
    }

    private Mono<Void> extendMetadataMapping(String name) {
        return client.indices().putMapping(request -> request.index(name).withJson(new StringReader(metadataFields))).then();
    }

    private static String mapping(ClassPathResource resource) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Article index mapping unavailable", failure);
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
}
