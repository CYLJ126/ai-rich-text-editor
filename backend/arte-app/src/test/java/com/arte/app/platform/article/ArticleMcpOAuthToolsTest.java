package com.arte.app.platform.article;

import com.arte.article.application.ArticleAiContextAdapter.Excerpt;
import com.arte.core.enums.platform.PrincipalKindEnum;
import com.arte.core.enums.platform.PrincipalStatusEnum;
import com.arte.core.pojo.platform.Principal;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.utils.ContentDigests;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.context.McpModernRequestContext;
import org.springframework.ai.mcp.annotation.provider.tool.AsyncModernMcpToolProvider;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

import static com.arte.app.platform.article.ArticleMcpOAuthTools.GRANT_ATTRIBUTE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 回归文章 MCP 在交付前撤权及多工作空间边界上的拒绝行为。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
class ArticleMcpOAuthToolsTest {
    private final Scope scope = new Scope("tenant", "articles");
    private final Principal principal = new Principal("subject", PrincipalKindEnum.USER, PrincipalStatusEnum.ACTIVE);
    private final ArticleMcpGrants.Grant grant = new ArticleMcpGrants.Grant(new ArticleMcpGrants.TokenFacts(
            "grant", "subject", "client", "https://issuer.invalid/arte/mcp/article", "mcp:article:read", Instant.MAX),
            scope, new TrustedActor(principal, Instant.EPOCH), "account");
    private final ArticleMcpGrants grants = mock(ArticleMcpGrants.class);
    private final R2dbcArticleWritingQueries queries = mock(R2dbcArticleWritingQueries.class);
    private final R2dbcArticleSourceAuthorization sources = mock(R2dbcArticleSourceAuthorization.class);
    private final ArticleMcpOAuthTools tools = new ArticleMcpOAuthTools(grants, queries, sources, JsonMapper.builder().build());

    @Test
    void rejectsOtherWorkspaceBeforeReadingSource() {
        StepVerifier.create(tools.read(context(), new Scope("tenant", "other"), reference()))
                .expectErrorMessage("Article MCP resource unavailable").verify();
        verifyNoInteractions(grants, queries, sources);
    }

    @Test
    void preparedExcerptIsDiscardedWhenFinalGrantCheckRejectsIt() {
        var snapshot = mock(com.arte.core.application.workspace.WorkspaceAccessSupport.WorkspaceSnapshot.class);
        Sinks.One<Excerpt> excerpt = Sinks.one();
        AtomicInteger checks = new AtomicInteger();
        when(grants.read(eq(grant), any())).thenAnswer(call -> {
            Function<ArticleMcpGrants.Grant, Mono<?>> work = call.getArgument(1);
            if (checks.incrementAndGet() == 1) {
                return work.apply(grant);
            }
            return Mono.error(new ArticleMcpGrants.InvalidGrant());
        });
        when(queries.mcpWorkspace(principal, scope)).thenReturn(Mono.just(snapshot));
        when(sources.mcpExcerpt(eq(principal), eq(snapshot), any())).thenReturn(excerpt.asMono());
        StepVerifier.create(tools.read(context(), scope, reference())).then(() -> {
            assertEquals(1, checks.get());
            excerpt.emitValue(new Excerpt("title", null, "protected text", false), Sinks.EmitFailureHandler.FAIL_FAST);
        }).expectErrorMessage("Article MCP resource unavailable").verify();
        assertEquals(2, checks.get());
    }

    @Test
    void optionalOutputFieldsConformToPublishedSchemas() {
        JsonMapper json = JsonMapper.builder().build();
        var definitions = new AsyncModernMcpToolProvider(List.of(tools)).getTools();
        var examples = Map.of("article.v1.search", new ArticleMcpOAuthTools.SearchPage(List.of(
                        new ArticleMcpOAuthTools.Hit("title", reference(), "excerpt")), null),
                "article.v1.read_version", new ArticleMcpOAuthTools.ReadVersion("title", reference(), "text", false),
                "article.v1.list_collections", new ArticleMcpOAuthTools.CollectionPage(List.of(), null));
        for (var tool : definitions) {
            var definition = tool.definition();
            var validation = McpJsonDefaults.getSchemaValidator().validate(definition.outputSchema(),
                    json.convertValue(examples.get(definition.name()), Map.class));
            assertTrue(validation.valid(), validation::errorMessage);
        }
    }

    private McpModernRequestContext context() {
        McpModernRequestContext context = mock(McpModernRequestContext.class);
        when(context.transportContext()).thenReturn(McpTransportContext.create(Map.of(GRANT_ATTRIBUTE, grant)));
        return context;
    }

    private static ArticleMcpOAuthTools.FormalReference reference() {
        return new ArticleMcpOAuthTools.FormalReference("article", "1", ContentDigests.sha256("protected text"), null);
    }
}
