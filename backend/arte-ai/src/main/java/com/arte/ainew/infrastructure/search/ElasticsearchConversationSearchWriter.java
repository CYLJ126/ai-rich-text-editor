package com.arte.ainew.infrastructure.search;

import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.get.GetResult;
import co.elastic.clients.elasticsearch.core.search.ResponseBody;
import com.arte.core.es.ElasticsearchBulkBatches;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.pojo.search.SearchIndexRecord;
import com.arte.ainew.pojo.search.SearchSync.Desired;
import com.arte.ainew.pojo.search.SearchSync.Mutation;
import com.arte.ainew.pojo.search.SearchSync.Scope;
import com.arte.ainew.pojo.search.SearchSync.WriteResult;
import com.arte.ainew.spi.search.ConversationSearchWriter;
import tools.jackson.databind.json.JsonMapper;

import java.io.StringReader;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import java.util.*;

/**
 * 固定物理目标，逐项同步版本检查；归档额外按会话清理未知残留。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public final class ElasticsearchConversationSearchWriter implements ConversationSearchWriter {

    private final ReactiveElasticsearchClient client;
    private final NewAiSearchProperties properties;
    private final Set<String> verified = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public ElasticsearchConversationSearchWriter(ReactiveElasticsearchClient client, NewAiSearchProperties properties) {
        this.properties = Objects.requireNonNull(properties);
        var options = co.elastic.clients.transport.rest5_client.Rest5ClientOptions.of(Objects.requireNonNull(client)._transportOptions()).toBuilder();
        var timeout = org.apache.hc.core5.util.Timeout.ofMilliseconds(properties.limits().requestTimeout().toMillis());
        options.restClientRequestOptionsBuilder().setRequestConfig(org.apache.hc.client5.http.config.RequestConfig.custom()
                .setResponseTimeout(timeout).setConnectionRequestTimeout(timeout).build());
        this.client = client.withTransportOptions(options.build());
    }

    private void target(String g) {
        if (g == null || !g.matches("[a-z][a-z0-9_-]{0,127}") || !g.startsWith(properties.index().generationPrefix() + "-")
                || g.equals(properties.index().readAlias()) || g.equals(properties.index().writeAlias()))
            throw new IllegalArgumentException("Physical search generation required");
    }

    private Mono<Void> physical(String g) {
        return Mono.defer(() -> {
            target(g);
            if (verified.contains(g)) return Mono.empty();
            return client.indices().get(b -> b.index(g)).doOnNext(response -> {
                if (!response.indices().keySet().equals(Set.of(g)))
                    throw new IllegalArgumentException("Search target is not a physical index");
                var mapping = response.indices().get(g).mappings();
                if (mapping == null || mapping.meta().get("rulesVersion") == null
                        || !properties.index().rulesVersion().equals(mapping.meta().get("rulesVersion").to(String.class)))
                    throw new IllegalStateException("Physical generation rules mismatch");
                verified.add(g);
            }).then();
        });
    }

    @Override
    public List<WriteResult> write(String generation, List<Mutation> mutations, Runnable beforeSend) {
        return write(generation, mutations, () -> Mono.fromRunnable(beforeSend), null).block();
    }

    @Override
    public Mono<List<WriteResult>> write(String generation, List<Mutation> mutations, Supplier<Mono<Void>> beforeSend, Scheduler io) {
        return physical(generation).then(Mono.defer(() -> {
            if (mutations.isEmpty()) return Mono.just(List.of());
            if (mutations.size() > 256) throw new IllegalArgumentException("Index bulk exceeds source limit");
            var deleteIds = mutations.stream().filter(m -> m.desired() == Desired.DELETE).map(m -> m.record().entryKey()).toList();
            return findDeletes(generation, deleteIds).flatMap(current -> {
                var pending = prepareWrite(generation, mutations, current);
                return pending.bulk() == null ? Mono.just(List.copyOf(pending.results()))
                        : send(pending.bulk(), beforeSend).map(items -> writeResults(generation, mutations, pending, items));
            });
        }));
    }

    @SuppressWarnings("rawtypes")
    private Mono<Map<String, GetResult<Map>>> findDeletes(String generation, List<String> ids) {
        if (ids.isEmpty()) return Mono.just(Map.of());
        return client.mget(b -> b.index(generation).ids(ids).sourceIncludes("sourceRevision"), Map.class).map(response -> {
            if (response.docs().size() != ids.size()) throw new IllegalStateException("Incomplete delete precondition read");
            Map<String, GetResult<Map>> records = new HashMap<>();
            for (int n = 0; n < ids.size(); n++) {
                var item = response.docs().get(n);
                if (item.isResult() && item.result().id().equals(ids.get(n))) records.put(ids.get(n), item.result());
            }
            return records;
        });
    }

    @SuppressWarnings("rawtypes")
    private PendingWrite prepareWrite(String g, List<Mutation> mutations, Map<String, GetResult<Map>> currentDeletes) {
        var bulk = new BulkRequest.Builder();
        var positions = new ArrayList<Integer>();
        var results = new ArrayList<WriteResult>(Collections.nCopies(mutations.size(), null));
        for (int n = 0; n < mutations.size(); n++) {
            var m = mutations.get(n);
            var r = m.record();
            if (m.desired() == Desired.DELETE) {
                var current = currentDeletes.get(r.entryKey());
                if (current == null) {
                    results.set(n, new WriteResult(r.entryKey(), false, "DELETE_READ_FAILED"));
                    continue;
                }
                if (!current.found()) {
                    results.set(n, new WriteResult(r.entryKey(), true, null));
                    continue;
                }
                Object observed = current.source() == null ? null : current.source().get("sourceRevision");
                if (observed instanceof Number revision && revision.longValue() > r.sourceRevision()) {
                    results.set(n, new WriteResult(r.entryKey(), false, "VERSION_CONFLICT"));
                    continue;
                }
                bulk.operations(op -> op.delete(d -> d.index(g).id(r.entryKey()).ifSeqNo(current.seqNo()).ifPrimaryTerm(current.primaryTerm())));
            } else {
                // 物理删除会推进 ES 内部版本；业务同步版本独立放在 _source 中仲裁。
                bulk.operations(op -> op.update(u -> u.index(g).id(r.entryKey()).action(action -> action
                        .script(script -> script.lang("painless").source(src -> src.scriptString("if (ctx._source.sourceRevision != null && ctx._source.sourceRevision > params.doc.sourceRevision) { ctx.op = 'noop'; } else { ctx._source = params.doc; }"))
                                .params("doc", co.elastic.clients.json.JsonData.of(r.source())))
                        .scriptedUpsert(true).upsert(r.source()))));
            }
            positions.add(n);
        }
        return new PendingWrite(positions.isEmpty() ? null : bulk.build(), positions, results);
    }

    private Mono<List<BulkResponseItem>> send(BulkRequest request, Supplier<Mono<Void>> beforeSend) {
        var batches = ElasticsearchBulkBatches.partition(request.operations(), client._transport().jsonpMapper());
        return Flux.fromIterable(batches).concatMap(batch -> Mono.defer(beforeSend)
                .then(Mono.defer(() -> client.bulk(bulk -> bulk.operations(batch))))
                .flatMapIterable(response -> {
                    if (response.items().size() != batch.size()) throw new IllegalStateException("Incomplete index bulk");
                    return response.items();
                }), 1).collectList();
    }

    private List<WriteResult> writeResults(String g, List<Mutation> mutations, PendingWrite pending, List<BulkResponseItem> items) {
        var positions = pending.positions();
        var results = pending.results();
        for (int i = 0; i < positions.size(); i++) {
            int n = positions.get(i);
            var item = items.get(i);
            var mutation = mutations.get(n);
            if (!item.id().equals(mutation.record().entryKey()) || !g.equals(item.index()))
                throw new IllegalStateException("Mismatched index bulk item");
            boolean obsolete = "noop".equals(item.result());
            boolean ok = !obsolete && item.error() == null && (item.status() >= 200 && item.status() < 300 || mutation.desired() == Desired.DELETE && item.status() == 404);
            results.set(n, new WriteResult(item.id(), ok, ok ? null : obsolete || item.status() == 409 ? "VERSION_CONFLICT" : "ES_ITEM_FAILED"));
        }
        return List.copyOf(results);
    }

    @Override
    public boolean purgeArchived(String generation, Scope scope, Runnable beforeDelete) {
        return Boolean.TRUE.equals(purgeArchived(generation, scope, () -> Mono.fromRunnable(beforeDelete), null).block());
    }

    @Override
    public Mono<Boolean> purgeArchived(String generation, Scope scope, Supplier<Mono<Void>> beforeDelete, Scheduler io) {
        return physical(generation).then(Mono.defer(() -> client.search(b -> b.index(generation).size(100).seqNoPrimaryTerm(true)
                .source(s -> s.fetch(false)).allowPartialSearchResults(false).timeout(properties.limits().requestTimeout().toMillis() + "ms")
                .query(q -> q.term(t -> t.field("conversationKey").value(SearchIndexRecord.key(scope.owner(), scope.conversationId()))))
                .sort(s -> s.field(f -> f.field("entryKey").order(SortOrder.Asc))), Void.class)))
                .map(response -> preparePurge(generation, response)).flatMap(pending -> {
                    if (pending.bulk() == null) return Mono.just(true);
                    return send(pending.bulk(), beforeDelete).map(items -> {
                        if (items.stream().anyMatch(i -> i.error() != null || i.status() != 200 && i.status() != 404))
                            throw new IllegalStateException("Archive purge needs retry");
                        return pending.count() < 100;
                    });
                });
    }

    private PendingPurge preparePurge(String g, ResponseBody<Void> response) {
        ElasticsearchConversationSearchIndex.requireComplete(response.timedOut(), response.shards().failed().intValue(), Boolean.TRUE.equals(response.terminatedEarly()));
        if (response.hits().hits().isEmpty()) return new PendingPurge(null, 0);
        var bulk = new BulkRequest.Builder();
        for (var hit : response.hits().hits()) {
            if (hit.seqNo() == null || hit.primaryTerm() == null)
                throw new IllegalStateException("Missing conditional delete token");
            bulk.operations(op -> op.delete(d -> d.index(g).id(hit.id()).ifSeqNo(hit.seqNo()).ifPrimaryTerm(hit.primaryTerm())));
        }
        return new PendingPurge(bulk.build(), response.hits().hits().size());
    }

    /**
     * 条件版本已备齐、等待最后资格确认的索引批次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:42 ✾
     */
    private record PendingWrite(BulkRequest bulk, List<Integer> positions, List<WriteResult> results) {
    }

    /**
     * 已查询 ES 序列号、等待归档资格复核的清理批次。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:42 ✾
     */
    private record PendingPurge(BulkRequest bulk, int count) {
    }

    @Override
    public void createGeneration(String generation) {
        createGeneration(generation, null).block();
    }

    @Override
    public Mono<Void> createGeneration(String g, Scheduler io) {
        return Mono.defer(() -> {
            target(g);
            return client.info().flatMap(info -> {
                if (!properties.index().expectedServerVersion().equals(info.version().number()))
                    throw new IllegalStateException("Elasticsearch version differs from configured generation");
                String schema = JsonMapper.builder().build().writeValueAsString(SearchIndexSchema.create(properties.index()));
                return client.indices().create(b -> b.index(g).withJson(new StringReader(schema)));
            }).doOnNext(result -> {
                if (!result.acknowledged() || !result.shardsAcknowledged())
                    throw new IllegalStateException("Generation creation not acknowledged");
            }).then();
        });
    }

    @Override
    public void activateGeneration(String generation) {
        activateGeneration(generation, null).block();
    }

    @Override
    public Mono<Void> activateGeneration(String g, Scheduler io) {
        return physical(g).then(Mono.defer(() -> client.indices().refresh(b -> b.index(g))))
                .then(Mono.defer(() -> client.indices().updateAliases(b -> b
                        .actions(a -> a.remove(r -> r.index("*").alias(properties.index().readAlias()).mustExist(false)))
                        .actions(a -> a.remove(r -> r.index("*").alias(properties.index().writeAlias()).mustExist(false)))
                        .actions(a -> a.add(add -> add.index(g).alias(properties.index().readAlias())))
                        .actions(a -> a.add(add -> add.index(g).alias(properties.index().writeAlias()).isWriteIndex(true))))))
                .doOnNext(result -> {
                    if (!result.acknowledged()) throw new IllegalStateException("Alias switch not acknowledged");
                }).then();
    }
}
