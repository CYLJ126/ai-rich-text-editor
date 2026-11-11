package com.arte.article.contract;

import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleDeliveryPolicy;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ArticleContractTest {
    @Test
    void javaBoundaryMatchesTheSharedEditorSchema() throws Exception {
        try (var stream = getClass().getResourceAsStream("/com/arte/article/contract/article-schema-v1.json")) {
            assertNotNull(stream);
            var schema = JsonMapper.builder().build().readTree(stream);
            var limits = schema.path("limits");
            assertEquals(ArticleContracts.SCHEMA_VERSION, schema.path("schemaVersion").asString());
            assertEquals(ArticleContentLimits.defaults(), new ArticleContentLimits(
                    limits.path("maxUtf8Bytes").asInt(), limits.path("maxNodes").asInt(), limits.path("maxDepth").asInt()));
            assertEquals("block+", schema.path("nodes").path("doc").path("content").asString());
            assertFalse(schema.path("nodes").path("text").path("attrs").has("nodeId"));
        }
        assertThrows(IllegalArgumentException.class, () -> ArticleContracts.version(ArticleContracts.MAX_SAFE_VERSION + 1));
        assertThrows(IllegalArgumentException.class, () -> new ArticleContracts.DocumentInput("future", "{}"));
    }

    @Test
    void deliveryPolicyCanOnlyNarrowExplicitTenantAndWorkspaceRules() {
        var tenant = new ArticleDeliveryPolicy.Rule(1, true, Set.of("media.example", "internal.example"));
        var workspace = new ArticleDeliveryPolicy.Rule(3, false, Set.of("media.example", "extra.example"));
        var applied = ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, workspace);
        assertFalse(applied.publicPublication());
        assertEquals(Set.of("media.example"), applied.remoteImageHosts());
        assertEquals(3, applied.workspaceVersion());
        assertEquals(Set.of(), ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, null).remoteImageHosts());
        assertFalse(ArticleDeliveryPolicy.EffectiveRules.intersect(null, workspace).publicPublication());
    }

    @Test
    void linksAndPublicFollowRequireTheirOwnPoliciesAtBothLevels() {
        var tenantLinks = new ArticleDeliveryPolicy.LinkRules(Duration.ofDays(7), true, false);
        var workspaceLinks = new ArticleDeliveryPolicy.LinkRules(Duration.ofHours(12), false, true);
        var tenant = new ArticleDeliveryPolicy.Rule(1, true, true, tenantLinks, Set.of());
        var workspace = new ArticleDeliveryPolicy.Rule(2, false, false, workspaceLinks, Set.of());
        var applied = ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, workspace);

        assertFalse(applied.publicPublication());
        assertFalse(applied.publicFollowLatest());
        assertEquals(new ArticleDeliveryPolicy.LinkRules(Duration.ofHours(12), false, false), applied.shareLinks());
        assertNull(ArticleDeliveryPolicy.EffectiveRules.intersect(null, workspace).shareLinks());
        var publicationOnly = new ArticleDeliveryPolicy.Rule(3, true, Set.of());
        applied = ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, publicationOnly);
        assertTrue(applied.publicPublication());
        assertFalse(applied.publicFollowLatest());
        assertNull(applied.shareLinks());
        assertThrows(IllegalArgumentException.class,
                () -> new ArticleDeliveryPolicy.LinkRules(Duration.ZERO, true, true));
    }

    @Test
    void revisionEventCarriesOnlyFixedScopeAndVersionReferences() {
        var scope = new Scope("tenant", "workspace");
        var event = new ArticleRevisionCommitted(scope, "doc-1", 8, 3)
                .toPublicEvent("event-1", Instant.EPOCH);
        assertEquals(scope.tenantId(), event.scope().tenantId());
        assertEquals(scope.workspaceId(), event.scope().workspaceId());
        assertEquals(8, event.version());
        assertEquals("article:revision:committed", event.eventType());
        assertEquals(1, event.schemaVersion());
        assertEquals(Map.of("articleId", "doc-1", "revisionNo", "3"), event.attributes());
        assertThrows(IllegalArgumentException.class, () -> new ArticleRevisionCommitted(scope, "doc-1", 8, 0));
    }
}
