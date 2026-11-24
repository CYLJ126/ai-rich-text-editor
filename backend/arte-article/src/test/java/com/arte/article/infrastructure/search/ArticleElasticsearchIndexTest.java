package com.arte.article.infrastructure.search;

import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.search.ResponseBody;
import co.elastic.clients.json.jackson.Jackson3JsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import co.elastic.clients.util.ObjectBuilder;
import org.springframework.data.elasticsearch.client.elc.ReactiveElasticsearchClient;
import com.arte.article.contract.ArticleErrorCode;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleSearch.Filters;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.spi.ArticleSearchIndex.Facets;
import com.arte.article.spi.ArticleSearchIndex.Projection;
import com.arte.article.spi.ArticleSearchIndex.Ref;
import com.arte.article.spi.ArticleSearchIndex.Text;
import com.arte.core.pojo.platform.Scope;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ArticleElasticsearchIndexTest {
    @Test
    void silentCandidateLookupIsDeferredAndCancelledAtTheSearchDeadline() {
        var client = mock(ReactiveElasticsearchClient.class);
        var cancelled = new AtomicBoolean();
        when(client.search(org.mockito.ArgumentMatchers.<Function<SearchRequest.Builder, ObjectBuilder<SearchRequest>>>any(),
                eq(JsonNode.class))).thenReturn(Mono.<ResponseBody<JsonNode>>never().doOnCancel(() -> cancelled.set(true)));
        var index = new ArticleElasticsearchIndex(client, "search-deadline");
        var lookup = index.matchReactive("initial", Kind.PRIVATE, new Scope("tenant", "space"), List.of("doc"), "标题");
        verifyNoInteractions(client);
        var failure = assertThrows(ArticleFailure.class, () -> lookup.block(Duration.ofSeconds(4)));
        assertEquals(ArticleErrorCode.INDEX_NOT_READY, failure.code());
        assertTrue(cancelled.get());
    }

    @Test
    void checkedConnectionFailureUsesTheIndexUnavailableContract() {
        var client = mock(ReactiveElasticsearchClient.class);
        when(client.search(org.mockito.ArgumentMatchers.<Function<SearchRequest.Builder, ObjectBuilder<SearchRequest>>>any(),
                eq(JsonNode.class))).thenReturn(Mono.error(new ConnectException("fixture ES unavailable")));
        var index = new ArticleElasticsearchIndex(client, "transport-failure");
        var failure = assertThrows(ArticleFailure.class, () -> index.matchReactive("initial", Kind.PRIVATE,
                new Scope("tenant", "space"), List.of("doc"), "标题").block(Duration.ofSeconds(2)));
        assertEquals(ArticleErrorCode.INDEX_NOT_READY, failure.code());
    }

    private Rest5Client client(String port) throws java.io.IOException {
        var builder = Rest5Client.builder(new HttpHost("http", "127.0.0.1", Integer.parseInt(port)));
        String profile = System.getProperty("article.search.test.es.credentials-profile");
        if (profile != null) {
            var properties = new java.util.Properties();
            try (var reader = java.nio.file.Files.newBufferedReader(java.nio.file.Path.of(profile))) {
                properties.load(reader);
            }
            String credentials = properties.getProperty("elasticsearch.username") + ":" + properties.getProperty("elasticsearch.password");
            builder.setDefaultHeaders(new org.apache.hc.core5.http.message.BasicHeader[]{
                    new org.apache.hc.core5.http.message.BasicHeader("Authorization", "Basic " + java.util.Base64.getEncoder()
                            .encodeToString(credentials.getBytes(java.nio.charset.StandardCharsets.UTF_8)))});
        }
        return builder.build();
    }

    @Test
    void publicTagProjectionRejectsAnOlderRenameOnTheSameArticleVersion() throws Exception {
        String port = System.getProperty("article.search.test.es.port");
        assumeTrue(port != null, "requires an isolated local Elasticsearch node");
        try (Rest5Client client = client(port)) {
            var reactive = new ReactiveElasticsearchClient(new Rest5ClientTransport(client, new Jackson3JsonpMapper()));
            var index = new ArticleElasticsearchIndex(reactive, "tagtest-" + UUID.randomUUID().toString().substring(0, 8));
            Scope scope = new Scope("tenant", "space");
            String generation = "initial";
            var time = Instant.parse("2026-11-14T00:00:00Z");
            var content = List.of(new Text("中文标题", "正文"));
            var old = new Facets("author", null, 2, List.of("tag-1"), List.of("旧名"), time, time, 0L);
            var renamed = new Facets("author", null, 2, List.of("tag-1"), List.of("新名"), time, time, 1L);
            index.put(generation, new Projection(scope, Kind.PRIVATE, "doc", 2, 1, content, old));
            index.put(generation, new Projection(scope, Kind.PRIVATE, "doc", 2, 1, content, renamed, true));
            index.put(generation, new Projection(scope, Kind.PRIVATE, "doc", 2, 1, content, old, true));
            index.refresh(generation);
            var latest = new Filters(null, null, null, null, List.of("tag-1"), List.of("新名"), null, null, null, null);
            var stale = new Filters(null, null, null, null, List.of("tag-1"), List.of("旧名"), null, null, null, null);
            assertEquals(1, index.searchTitles(List.of(scope), "标题", Set.of(), 10, latest).size());
            assertTrue(index.searchTitles(List.of(scope), "标题", Set.of(), 10, stale).isEmpty());
            index.put(generation, new Projection(scope, Kind.PRIVATE, "doc", 2, 1, List.of(), null, true));
            index.put(generation, new Projection(scope, Kind.PRIVATE, "doc", 2, 1, content, renamed, true));
            index.refresh(generation);
            assertTrue(index.searchTitles(List.of(scope), "标题", Set.of(), 10, latest).isEmpty());
        }
    }

    @Test
    void realIndexSeparatesNamespacesAndRejectsStaleWritesAfterTombstone() throws Exception {
        String port = System.getProperty("article.search.test.es.port");
        assumeTrue(port != null, "requires an isolated local Elasticsearch node");
        try (Rest5Client client = client(port)) {
            var reactive = new ReactiveElasticsearchClient(new Rest5ClientTransport(client, new Jackson3JsonpMapper()));
            var index = new ArticleElasticsearchIndex(reactive, "ac4test-" + UUID.randomUUID().toString().substring(0, 8));
            Scope scope = new Scope("tenant", "space");
            Scope other = new Scope("tenant", "other");
            Projection privateVersion = new Projection(scope, Kind.PRIVATE, "doc", 1, 1, List.of(new Text("中文标题", "字面*问?正文")));
            index.put("initial", privateVersion);
            index.put("initial", new Projection(scope, Kind.PUBLIC, "delivery", 0, 1, List.of(new Text("对外公告", "公开正文"))));
            index.refresh("initial");
            assertEquals(Set.of(new Ref("doc", 1)), index.match("initial", Kind.PRIVATE, scope, List.of("doc"), "标题"));
            assertTrue(index.match("initial", Kind.PRIVATE, other, List.of("doc"), "标题").isEmpty());
            assertTrue(index.match("initial", Kind.PUBLIC, scope, List.of("doc"), "正文").isEmpty());
            assertEquals(Set.of(new Ref("delivery", 1)), index.match("initial", Kind.PUBLIC, scope, List.of("delivery"), "公告"));
            index.put("initial", new Projection(scope, Kind.PRIVATE, "doc", 2, 1, List.of()));
            var independent = new Projection(scope, Kind.PRIVATE, "independent", 1, 1, privateVersion.items());
            index.putBatch("initial", List.of(privateVersion, independent)).block(java.time.Duration.ofSeconds(15));
            index.refresh("initial");
            assertEquals(Set.of(new Ref("independent", 1)),
                    index.match("initial", Kind.PRIVATE, scope, List.of("independent"), "标题"));
            assertTrue(index.match("initial", Kind.PRIVATE, scope, List.of("doc"), "标题").isEmpty());
            var largeBody = "正文".repeat(300_000);
            var collection = java.util.stream.IntStream.range(0, 5)
                    .mapToObj(position -> new Text("文章 " + position, largeBody + (position == 4 ? "最后一篇" : ""))).toList();
            index.putBatch("initial", List.of(new Projection(scope, Kind.PUBLIC, "collection", 1, 1, collection)))
                    .block(java.time.Duration.ofSeconds(30));
            index.refresh("initial");
            assertEquals(Set.of(new Ref("collection", 1)),
                    index.match("initial", Kind.PUBLIC, scope, List.of("collection"), "最后一篇"));
            index.put("rebuild", new Projection(scope, Kind.PRIVATE, "doc", 3, 1, privateVersion.items()));
            index.refresh("rebuild");
            assertEquals(Set.of(new Ref("doc", 1)), index.match("rebuild", Kind.PRIVATE, scope, List.of("doc"), "标题"));
            assertTrue(index.match("initial", Kind.PRIVATE, scope, List.of("doc"), "标题").isEmpty());
        }
    }
}
