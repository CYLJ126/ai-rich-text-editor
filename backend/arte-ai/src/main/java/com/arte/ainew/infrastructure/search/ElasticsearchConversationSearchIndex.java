package com.arte.ainew.infrastructure.search;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.FieldValue;
import com.arte.ainew.common.search.SearchFailure;
import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.spi.search.ConversationSearchIndex;
import reactor.core.publisher.Mono;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import tools.jackson.databind.json.JsonMapper;

import java.io.StringReader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * ES 协议适配及第一阶段原型；不负责授权、不开放 HTTP、不启动索引写入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public final class ElasticsearchConversationSearchIndex implements ConversationSearchIndex {

    private final ReactiveElasticsearchClient client;
    private final NewAiSearchProperties properties;
    private final BooleanSupplier ready;
    private final JsonMapper json = JsonMapper.builder().build();

    public ElasticsearchConversationSearchIndex(ReactiveElasticsearchClient client, NewAiSearchProperties properties) {
        this(client, properties, () -> true);
    }

    public ElasticsearchConversationSearchIndex(ReactiveElasticsearchClient client, NewAiSearchProperties properties, BooleanSupplier ready) {
        this.client = Objects.requireNonNull(client);
        this.properties = Objects.requireNonNull(properties);
        this.ready = Objects.requireNonNull(ready);
    }

    @Override
    public Mono<Pit> open(Duration keepAlive) {
        return Mono.defer(() -> {
            requireReady(keepAlive);
            return client.indices().getAlias(b -> b.name(properties.index().readAlias()))
                    .flatMap(aliases -> {
                        var generations = aliases.aliases().keySet();
                        if (generations.size() != 1) return Mono.error(new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE));
                        String generation = generations.iterator().next();
                        return client.openPointInTime(b -> b.index(generation).keepAlive(t -> t.time(keepAlive.toMillis() + "ms"))
                                        .allowPartialSearchResults(false))
                                .flatMap(response -> {
                                    var pit = new Pit(response.id(), generation);
                                    if (response.shards().failed().intValue() == 0) return Mono.just(pit);
                                    return close(pit).onErrorResume(ignored -> Mono.empty())
                                            .then(Mono.error(new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE)));
                                });
                    });
        }).onErrorMap(ElasticsearchConversationSearchIndex::dependencyFailure);
    }

    @Override
    public Mono<Batch> read(Read request) {
        return Mono.defer(() -> {
            requireReady(request.keepAlive());
            // 全停用词仍执行 PIT 查询，以保持续租和查询语义。
            var hasTerms = "v2".equals(properties.index().rulesVersion())
                    ? client.indices().analyze(b -> b.index(request.pit().generation())
                            .analyzer("arte_search_query").text(request.query())).map(response -> !response.tokens().isEmpty())
                    : Mono.just(true);
            return hasTerms.flatMap(terms -> client.search(b -> b.withJson(new StringReader(
                                    json.writeValueAsString(SearchIndexDsl.search(request, properties, terms))))
                            .allowPartialSearchResults(false), Map.class))
                    .map(response -> {
                        requireComplete(response.timedOut(), response.shards().failed().intValue(), Boolean.TRUE.equals(response.terminatedEarly()));
                        var hits = new ArrayList<Hit>();
                        for (var hit : response.hits().hits()) {
                            if (hit.source() == null || !hit.id().equals(hit.source().get("entryKey")))
                                throw new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE);
                            @SuppressWarnings("unchecked") Map<String, Object> source = (Map<String, Object>) hit.source();
                            hits.add(new Hit(hit.id(), source, hit.sort().stream().map(ElasticsearchConversationSearchIndex::sortValue).toList(), hit.highlight()));
                        }
                        var pitId = response.pitId() == null ? request.pit().id() : response.pitId();
                        return new Batch(new Pit(pitId, request.pit().generation()), hits);
                    });
        }).onErrorMap(failure -> missing(failure) ? new SearchFailure(SearchFailure.Code.SEARCH_EXPIRED, failure) : dependencyFailure(failure));
    }

    @Override
    public Mono<Void> close(Pit pit) {
        return Mono.defer(() -> client.closePointInTime(b -> b.id(pit.id())).then())
                .onErrorResume(ElasticsearchConversationSearchIndex::missing, ignored -> Mono.empty())
                .onErrorMap(ElasticsearchConversationSearchIndex::dependencyFailure);
    }

    private static boolean missing(Throwable failure) {
        return failure instanceof ElasticsearchException exception && exception.status() == 404;
    }

    private static Throwable dependencyFailure(Throwable failure) {
        return failure instanceof SearchFailure || failure instanceof IllegalArgumentException ? failure
                : new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE, failure);
    }

    public static void requireComplete(boolean timedOut, int failedShards, boolean terminatedEarly) {
        if (timedOut || failedShards != 0 || terminatedEarly)
            throw new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE);
    }

    private static Object sortValue(FieldValue value) {
        if (value.isNull()) return null;
        if (value.isLong()) return value.longValue();
        if (value.isDouble()) return value.doubleValue();
        if (value.isString()) return value.stringValue();
        throw new SearchFailure(SearchFailure.Code.INCOMPLETE_RESPONSE);
    }

    private void requireReady(Duration keepAlive) {
        if (!ready.getAsBoolean()) throw new SearchFailure(SearchFailure.Code.DEPENDENCY_UNAVAILABLE);
        if (keepAlive == null || keepAlive.toMillis() < 1 || keepAlive.compareTo(properties.session().maxLifetime()) > 0)
            throw new IllegalArgumentException("Invalid PIT retention");
    }

}
