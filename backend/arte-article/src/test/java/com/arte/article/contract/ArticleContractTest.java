package com.arte.article.contract;

import com.arte.article.application.ArticleDeliveryService;
import com.arte.article.application.ArticleDeliveryService.PolicyView;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.spi.ArticleDeliveryPolicy;
import com.arte.article.spi.ArticleDeliveryPolicy.Rule;
import com.arte.core.pojo.platform.PublicEvent;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.arte.article.contract.ArticleCollaboration.DeliveryKind.PUBLICATION;
import static com.arte.article.contract.ArticleCollaboration.DeliveryMode.FIXED;
import static com.arte.article.contract.ArticleCollaboration.DeliveryMode.FOLLOW;
import static com.arte.article.contract.ArticleErrorCode.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证正文结构版本、交付规则和修订事件契约。
 */
class ArticleContractTest {
    @Test
    void javaBoundaryMatchesTheSharedEditorSchema() throws Exception {
        try (InputStream stream = getClass().getResourceAsStream("/com/arte/article/contract/article-schema-v1.json")) {
            assertNotNull(stream);
            JsonNode schema = JsonMapper.builder().build().readTree(stream);
            JsonNode limits = schema.path("limits");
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
    void coverAcceptsHttpsAndLocalImageStoragePaths() {
        String local = "/arte/richText/file/local/image/2026/11/0123456789abcdef0123456789abcdef.png";
        assertEquals(local, new ArticleWriting.Metadata("", local).cover());
        assertDoesNotThrow(() -> new ArticleWriting.Metadata("", "https://example.com/cover.png"));
        String projectPath = "/img/cover/diagram%20one.svg?v=2";
        assertEquals(projectPath, new ArticleWriting.Metadata("", projectPath).cover());
        for (String invalid : List.of("//example.com/cover.png", local + ".svg", "/img/%2e%2e/arte/cover",
                "/%2fexample.com/cover.png", "/img/%5c/example.png", "/img/cover/%0a", "http://example.com/cover.png")) {
            assertThrows(IllegalArgumentException.class, () -> new ArticleWriting.Metadata("", invalid), invalid);
        }
    }

    @Test
    void deliveryPolicyCanOnlyNarrowExplicitTenantAndWorkspaceRules() {
        ArticleDeliveryPolicy.Rule tenant = new ArticleDeliveryPolicy.Rule(1, true, Set.of("media.example", "internal.example"));
        ArticleDeliveryPolicy.Rule workspace = new ArticleDeliveryPolicy.Rule(3, false, Set.of("media.example", "extra.example"));
        ArticleDeliveryPolicy.EffectiveRules applied = ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, workspace);
        assertFalse(applied.publicPublication());
        assertEquals(Set.of("media.example"), applied.remoteImageHosts());
        assertEquals(3, applied.workspaceVersion());
        assertEquals(Set.of(), ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, null).remoteImageHosts());
        assertFalse(ArticleDeliveryPolicy.EffectiveRules.intersect(null, workspace).publicPublication());
    }

    @Test
    void linksAndPublicFollowRequireTheirOwnPoliciesAtBothLevels() {
        ArticleDeliveryPolicy.LinkRules tenantLinks = new ArticleDeliveryPolicy.LinkRules(Duration.ofDays(7), true, false);
        ArticleDeliveryPolicy.LinkRules workspaceLinks = new ArticleDeliveryPolicy.LinkRules(Duration.ofHours(12), false, true);
        ArticleDeliveryPolicy.Rule tenant = new ArticleDeliveryPolicy.Rule(1, true, true, tenantLinks, Set.of());
        ArticleDeliveryPolicy.Rule workspace = new ArticleDeliveryPolicy.Rule(2, false, false, workspaceLinks, Set.of());
        ArticleDeliveryPolicy.EffectiveRules applied = ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, workspace);

        assertFalse(applied.publicPublication());
        assertFalse(applied.publicFollowLatest());
        assertEquals(new ArticleDeliveryPolicy.LinkRules(Duration.ofHours(12), false, false), applied.shareLinks());
        assertNull(ArticleDeliveryPolicy.EffectiveRules.intersect(null, workspace).shareLinks());
        ArticleDeliveryPolicy.Rule publicationOnly = new ArticleDeliveryPolicy.Rule(3, true, Set.of());
        applied = ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, publicationOnly);
        assertTrue(applied.publicPublication());
        assertFalse(applied.publicFollowLatest());
        assertNull(applied.shareLinks());
        assertThrows(IllegalArgumentException.class,
                () -> new ArticleDeliveryPolicy.LinkRules(Duration.ZERO, true, true));
    }

    @Test
    void publicFollowDenialIdentifiesTheBlockingPolicyLevels() {
        Rule allowsFollow = new Rule(1, true, true, null, Set.of());
        Rule fixedOnly = new Rule(1, true, Set.of());
        Rule disabled = new Rule(1, false, Set.of());

        assertFollowDenied(fixedOnly, allowsFollow, TENANT_PUBLICATION_FOLLOW_DENIED);
        assertFollowDenied(allowsFollow, fixedOnly, WORKSPACE_PUBLICATION_FOLLOW_DENIED);
        assertFollowDenied(fixedOnly, fixedOnly, TENANT_AND_WORKSPACE_PUBLICATION_FOLLOW_DENIED);
        assertFollowDenied(null, allowsFollow, TENANT_PUBLICATION_FOLLOW_DENIED);
        assertFollowDenied(allowsFollow, null, WORKSPACE_PUBLICATION_FOLLOW_DENIED);
        assertFollowDenied(null, disabled, TENANT_AND_WORKSPACE_PUBLICATION_FOLLOW_DENIED);

        var fixedPolicy = new PolicyView(fixedOnly, fixedOnly, ArticleDeliveryPolicy.EffectiveRules.intersect(fixedOnly, fixedOnly));
        assertDoesNotThrow(() -> ArticleDeliveryService.requireDeliveryRules(fixedPolicy, PUBLICATION, FIXED, null, Instant.EPOCH, true));
        var followPolicy = new PolicyView(allowsFollow, allowsFollow, ArticleDeliveryPolicy.EffectiveRules.intersect(allowsFollow, allowsFollow));
        assertDoesNotThrow(() -> ArticleDeliveryService.requireDeliveryRules(followPolicy, PUBLICATION, FOLLOW, null, Instant.EPOCH, true));
    }

    private static void assertFollowDenied(Rule tenant, Rule workspace, ArticleErrorCode expected) {
        var policy = new PolicyView(tenant, workspace, ArticleDeliveryPolicy.EffectiveRules.intersect(tenant, workspace));
        ArticleFailure failure = assertThrows(ArticleFailure.class,
                () -> ArticleDeliveryService.requireDeliveryRules(policy, PUBLICATION, FOLLOW, null, Instant.EPOCH, true));
        assertEquals(expected, failure.code());
        assertEquals(403, failure.code().httpStatus());
    }

    @Test
    void revisionEventCarriesOnlyFixedScopeAndVersionReferences() {
        Scope scope = new Scope("tenant", "workspace");
        PublicEvent event = new ArticleRevisionCommitted(scope, "doc-1", 8, 3)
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
