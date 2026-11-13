package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.spi.platform.PublicTransactionRunner;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ArticleSemanticStoreTest {
    @Test
    void onlyCurrentTaskPublishesAndCleanupCannotClearNewVersion() throws Exception {
        String schema = Files.readString(Path.of("scripts/arte-article-semantic-search-ddl-mysql.sql"))
                .replace(" character set ascii collate ascii_bin", "")
                .replaceAll("(?im)^\\h*engine\\h*=.*\\R", "");
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "", true)) {
            ScriptUtils.executeSqlScript(source.getConnection(), new ByteArrayResource(schema.getBytes(StandardCharsets.UTF_8)));
            ArticleSemanticStore store = new ArticleSemanticStore(new ArticlePersistenceContext(source, mock(PublicTransactionRunner.class)));
            Target target = new Target(new Scope("tenant", "space"), "doc");
            String model = "a".repeat(64);
            Instant now = Instant.parse("2026-11-13T00:00:00Z");
            store.dirty(target, 1, null, now);
            assertTrue(store.due(now).isEmpty());
            Instant due = now.plusSeconds(5);
            var stale = store.claim(store.due(due).getFirst(), due).orElseThrow();
            store.dirty(target, 2, null, due);
            assertFalse(store.publish(stale, model, due));
            assertFalse(store.renew(stale, due));
            assertTrue(store.applied(model, List.of("doc")).isEmpty());

            Instant next = due.plusSeconds(5);
            var current = store.claim(store.due(next).getFirst(), next).orElseThrow();
            assertTrue(store.publish(current, model, next));
            assertEquals(Map.of("doc", new ArticleSemanticStore.Applied(2, current.fence())), store.applied(model, List.of("doc")));
            var oldCleanup = store.pendingCleanup(model).getFirst();
            store.dirty(target, 3, null, next);
            Instant last = next.plusSeconds(5);
            assertTrue(store.publish(store.claim(store.due(last).getFirst(), last).orElseThrow(), model, last));
            store.cleaned(oldCleanup, model);
            assertEquals(3, store.pendingCleanup(model).getFirst().version());
        }
    }
}
