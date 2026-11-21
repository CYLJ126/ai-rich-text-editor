package com.arte.ainew.infrastructure.search;

import co.elastic.clients.elasticsearch.nodes.NodesInfoRequest;
import co.elastic.clients.elasticsearch.nodes.info.NodesInfoMetric;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.json.JsonpSerializable;
import com.arte.ainew.config.NewAiSearchProperties;
import com.arte.ainew.spi.search.ConversationSearchIndexLock;
import com.arte.ainew.spi.search.ConversationSearchSyncStore;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import com.arte.ainew.spi.search.ConversationSearchWriter;
import lombok.Getter;
import tools.jackson.databind.json.JsonMapper;

import java.io.Serial;
import java.io.StringWriter;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 会话搜索启动初始化器
 * <p>
 * 负责准备搜索索引、同步进度及读写别名。
 * 通过别名级互斥协调多实例初始化，仅补齐缺失资源，保留已有别名指向和映射。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/17 07:25 ✾
 */
public final class ConversationSearchBootstrap {

    private final ReactiveElasticsearchClient elasticsearchClient;
    private final ConversationSearchIndexLock searchIndexLock;
    private final ConversationSearchSyncStore searchSyncStore;
    private final ConversationSearchIndexLock.Reactive reactiveLock;
    private final ConversationSearchSyncStore.Reactive reactiveStore;
    private final ConversationSearchWriter searchWriter;
    private final NewAiSearchProperties properties;
    private final JsonMapper json = JsonMapper.builder().build();
    @Getter
    private volatile boolean ready;

    public ConversationSearchBootstrap(ReactiveElasticsearchClient elasticsearchClient, ConversationSearchIndexLock searchIndexLock, ConversationSearchSyncStore searchSyncStore,
                                       ConversationSearchWriter searchWriter, NewAiSearchProperties properties) {
        this(elasticsearchClient, searchIndexLock, searchSyncStore, null, null, searchWriter, properties);
    }

    public ConversationSearchBootstrap(ReactiveElasticsearchClient client, ConversationSearchIndexLock searchIndexLock,
                                       ConversationSearchSyncStore searchSyncStore, ConversationSearchIndexLock.Reactive reactiveLock,
                                       ConversationSearchSyncStore.Reactive reactiveStore, ConversationSearchWriter searchWriter,
                                       NewAiSearchProperties properties) {
        this.searchIndexLock = searchIndexLock;
        this.searchSyncStore = searchSyncStore;
        this.reactiveLock = reactiveLock;
        this.reactiveStore = reactiveStore;
        this.searchWriter = searchWriter;
        this.properties = properties;
        var options = co.elastic.clients.transport.rest5_client.Rest5ClientOptions.of(client._transportOptions()).toBuilder();
        var timeout = org.apache.hc.core5.util.Timeout.ofMilliseconds(properties.limits().requestTimeout().toMillis());
        options.restClientRequestOptionsBuilder().setRequestConfig(org.apache.hc.client5.http.config.RequestConfig.custom()
                .setResponseTimeout(timeout).setConnectionRequestTimeout(timeout).build());
        this.elasticsearchClient = client.withTransportOptions(options.build());
    }

    /**
     * ApplicationReady 后由后台线程调用；任何一步失败都保留已完成步骤，下一次重新核验。
     */
    public synchronized void initialize() throws Exception {
        if (ready) return;
        searchIndexLock.locked(() -> {
            prepare();
            return null;
        });
        ready = true;
    }

    public Mono<Void> initialize(Scheduler io) {
        if (reactiveStore == null) return Mono.<Void>fromCallable(() -> {
            initialize();
            return null;
        }).subscribeOn(io);
        return Mono.defer(() -> ready ? Mono.empty() : reactiveLock.locked(() ->
                probe().flatMap(index ->
                        reactiveStore.status(index.target()).flatMap(status ->
                                verifyOrCreate(index, !"NOT_READY".equals(status.state()), io))
                                .then(reactiveStore.register(index.target(), properties.index().rulesVersion()))
                                .then(Mono.defer(() -> bind(index))))).doOnSuccess(ignored -> ready = true));
    }

    private void prepare() throws Exception {
        var index = Objects.requireNonNull(probe().block());
        verifyOrCreate(index, !"NOT_READY".equals(searchSyncStore.status(index.target()).state()), Schedulers.boundedElastic()).block();
        searchSyncStore.register(index.target(), properties.index().rulesVersion());
        bind(index).block();
    }

    private Mono<InitialIndex> probe() {
        return elasticsearchClient.info().flatMap(info -> {
            if (!properties.index().expectedServerVersion().equals(info.version().number()))
                return Mono.error(failure("ES_VERSION_MISMATCH"));
            var request = NodesInfoRequest.of(b -> b.metric(NodesInfoMetric.Plugins));
            // Spring Data 未封装节点信息接口，使用同一传输层的官方异步端点。
            return Mono.fromFuture(() -> elasticsearchClient._transport()
                    .performRequestAsync(request, NodesInfoRequest._ENDPOINT, elasticsearchClient._transportOptions()));
        }).flatMap(nodes -> {
            if (nodes.nodeStats() == null || nodes.nodeStats().failed() != 0
                    || nodes.nodeStats().total() != nodes.nodes().size()) throw failure("INCOMPLETE_NODE_INFORMATION");
            if (nodes.nodes().isEmpty() || nodes.nodes().values().stream().anyMatch(node -> node.plugins().stream().noneMatch(plugin ->
                    "analysis-ik".equals(plugin.name()) && properties.index().expectedIkVersion().equals(plugin.version()))))
                throw failure("IK_VERSION_MISMATCH");
            return Mono.zip(alias(properties.index().readAlias()), alias(properties.index().writeAlias()), (readAlias, writeAlias) -> {
                String read = readAlias.orElse(null);
                String write = writeAlias.orElse(null);
                if (read != null && write != null && !read.equals(write)) throw failure("ALIASES_DISAGREE");
                return new InitialIndex(properties.sync().generation(), read, write, read != null ? read : write);
            });
        }).timeout(properties.limits().requestTimeout());
    }

    private Mono<Void> verifyOrCreate(InitialIndex index, boolean registered, Scheduler io) {
        String target = index.target();
        String active = index.active();
        return elasticsearchClient.indices().exists(b -> b.index(target)).flatMap(exists -> {
            if (exists.value()) return Mono.empty();
            if (registered) return Mono.error(failure("REGISTERED_INDEX_MISSING"));
            if (active != null) return Mono.error(failure("REBUILD_TARGET_NOT_PREPARED"));
            return searchWriter.createGeneration(target, io).onErrorResume(ElasticsearchException.class, error ->
                    "resource_already_exists_exception".equals(error.error().type()) ? Mono.empty() : Mono.error(error));
        }).then(Mono.defer(() -> validate(target)))
                .then(Mono.defer(() -> active != null && !active.equals(target) ? validate(active) : Mono.empty()));
    }

    private Mono<Void> bind(InitialIndex index) {
        String binding = index.active() == null ? index.target() : index.active();
        Mono<Void> write = index.read() != null && index.write() != null ? Mono.empty() :
                elasticsearchClient.indices().updateAliases(b -> {
                    if (index.read() == null)
                        b.actions(a -> a.add(add -> add.index(binding).alias(properties.index().readAlias())));
                    if (index.write() == null)
                        b.actions(a -> a.add(add -> add.index(binding).alias(properties.index().writeAlias()).isWriteIndex(true)));
                    return b;
                }).doOnNext(response -> {
                    if (!response.acknowledged()) throw failure("ALIAS_NOT_ACKNOWLEDGED");
                }).then();
        return write.then(Mono.defer(() -> Mono.zip(alias(properties.index().readAlias()), alias(properties.index().writeAlias()))))
                .doOnNext(aliases -> {
                    if (!binding.equals(aliases.getT1().orElse(null)) || !binding.equals(aliases.getT2().orElse(null)))
                        throw failure("ALIASES_CHANGED");
                }).then();
    }

    /**
     * 持有别名互斥锁时读取的物理代次与别名分布。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 13:44 ✾
     */
    private record InitialIndex(String target, String read, String write, String active) {
    }

    private Mono<Optional<String>> alias(String name) {
        // 同名普通索引不能冒充别名。
        return elasticsearchClient.indices().getAlias(b -> b.name(name)).map(response -> {
            var aliases = response.aliases();
            if (aliases.size() != 1) throw failure("ALIAS_MULTIPLE_TARGETS");
            var entry = aliases.entrySet().iterator().next();
            var definition = entry.getValue().aliases().get(name);
            if (definition == null || definition.filter() != null || definition.routing() != null
                    || definition.searchRouting() != null || definition.indexRouting() != null
                    || Boolean.TRUE.equals(definition.isHidden())
                    || name.equals(properties.index().writeAlias()) && !Boolean.TRUE.equals(definition.isWriteIndex()))
                throw failure("ALIAS_DEFINITION_MISMATCH");
            return Optional.of(entry.getKey());
        }).onErrorResume(ElasticsearchException.class, error -> {
            if (error.status() != 404) return Mono.error(error);
            return elasticsearchClient.indices().exists(b -> b.index(name)).map(exists -> {
                if (exists.value()) throw failure("ALIAS_NAME_OCCUPIED");
                return Optional.empty();
            });
        });
    }

    private Mono<Void> validate(String generation) {
        if (!generation.startsWith(properties.index().generationPrefix() + "-") || generation.equals(properties.index().readAlias()) || generation.equals(properties.index().writeAlias()))
            return Mono.error(failure("GENERATION_NAME_MISMATCH"));
        return elasticsearchClient.indices().get(b -> b.index(generation)).doOnNext(response -> {
            var indices = response.indices();
            if (!indices.keySet().equals(Set.of(generation))) throw failure("PHYSICAL_INDEX_REQUIRED");
            var state = indices.get(generation);
            Map<String, Object> expected = SearchIndexSchema.create(properties.index());
            requireSubset(expected.get("mappings"), asMap(state.mappings()), "MAPPING_MISMATCH");
            var settings = asMap(state.settings().index());
            @SuppressWarnings("unchecked") var desired = (Map<String, Object>) expected.get("settings");
            requireSubset(desired.get("analysis"), settings.get("analysis"), "ANALYZER_MISMATCH");
            if (!String.valueOf(properties.index().shards()).equals(String.valueOf(settings.get("number_of_shards"))))
                throw failure("SHARD_COUNT_MISMATCH");
        }).then();
    }

    private Map<?, ?> asMap(JsonpSerializable value) {
        if (value == null) return Map.of();
        var out = new StringWriter();
        var mapper = elasticsearchClient._transport().jsonpMapper();
        try (var generator = mapper.jsonProvider().createGenerator(out)) {
            value.serialize(generator, mapper);
        }
        return json.readValue(out.toString(), Map.class);
    }

    private void requireSubset(Object expected, Object actual, String code) {
        if (expected instanceof Map<?, ?> fields && actual instanceof Map<?, ?> found) {
            fields.forEach((key, value) -> requireSubset(value, found.get(key), code));
        } else if (!Objects.equals(expected, actual)) throw failure(code);
    }

    /**
     * 安全错误码可写入日志，不包含连接地址、依赖响应或用户内容。
     */
    public static final class InitializationFailure extends IllegalStateException {

        @Serial
        private static final long serialVersionUID = -381865743952795297L;

        private InitializationFailure(String code) {
            super(code);
        }
    }

    private InitializationFailure failure(String code) {
        return new InitializationFailure(code);
    }
}
