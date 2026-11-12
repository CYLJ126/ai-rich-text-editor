package com.arte.app.platform.article;

import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.arte.article.contract.ArticleSearch.Kind;
import com.arte.article.spi.ArticleSearchIndex.Projection;
import com.arte.article.spi.ArticleSearchIndex.Ref;
import com.arte.article.spi.ArticleSearchIndex.Text;
import com.arte.core.pojo.platform.Scope;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ArticleElasticsearchIndexTest {
    @Test
    void realIndexSeparatesNamespacesAndRejectsStaleWritesAfterTombstone() throws Exception {
        String port = System.getProperty("article.search.test.es.port");
        assumeTrue(port != null, "requires an isolated local Elasticsearch node");
        try (Rest5Client client = Rest5Client.builder(new HttpHost("http", "127.0.0.1", Integer.parseInt(port))).build()) {
            ArticleElasticsearchIndex index = new ArticleElasticsearchIndex(client, "ac4test-" + UUID.randomUUID().toString().substring(0, 8));
            Scope scope = new Scope("tenant", "space");
            Scope other = new Scope("tenant", "other");
            Projection privateVersion = new Projection(scope, Kind.PRIVATE, "doc", 1, 1, List.of(new Text("中文标题", "字面*问?正文")));
            index.put("initial", privateVersion);
            index.put("initial", new Projection(scope, Kind.PUBLIC, "delivery", 0, 1, List.of(new Text("对外公告", "公开正文"))));
            index.refresh("initial");
            assertEquals(Set.of(new Ref("doc", 1)), index.match("initial", Kind.PRIVATE, scope, List.of("doc"), "*问?"));
            assertTrue(index.match("initial", Kind.PRIVATE, other, List.of("doc"), "正文").isEmpty());
            assertTrue(index.match("initial", Kind.PUBLIC, scope, List.of("doc"), "正文").isEmpty());
            assertEquals(Set.of(new Ref("delivery", 1)), index.match("initial", Kind.PUBLIC, scope, List.of("delivery"), "公告"));
            index.put("initial", new Projection(scope, Kind.PRIVATE, "doc", 2, 1, List.of()));
            index.put("initial", privateVersion);
            index.refresh("initial");
            assertTrue(index.match("initial", Kind.PRIVATE, scope, List.of("doc"), "正文").isEmpty());
            index.put("rebuild", new Projection(scope, Kind.PRIVATE, "doc", 3, 1, privateVersion.items()));
            index.refresh("rebuild");
            assertEquals(Set.of(new Ref("doc", 1)), index.match("rebuild", Kind.PRIVATE, scope, List.of("doc"), "正文"));
            assertTrue(index.match("initial", Kind.PRIVATE, scope, List.of("doc"), "正文").isEmpty());
        }
    }
}
