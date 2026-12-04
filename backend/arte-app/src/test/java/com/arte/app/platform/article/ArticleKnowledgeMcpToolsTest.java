package com.arte.app.platform.article;

import com.arte.article.application.ArticleAiContextAdapter;
import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.article.transport.ArticleKnowledgeMcpTools;
import com.arte.core.constant.McpRequestAttributes;
import com.arte.core.pojo.platform.Scope;
import io.modelcontextprotocol.common.McpTransportContext;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;
import org.springframework.ai.mcp.annotation.context.McpModernRequestContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ArticleKnowledgeMcpToolsTest {

    @Test
    void forwardsOnlyAuthenticationFromTheCurrentTransportRequest() {
        var queries = mock(ArticleWritingQueries.class, withSettings().mockMaker(MockMakers.PROXY));
        var sources = mock(ArticleAiContextAdapter.ReactiveSources.class, withSettings().mockMaker(MockMakers.PROXY));
        var revisions = mock(ArticleRevisionCommands.class, withSettings().mockMaker(MockMakers.PROXY));
        var context = mock(McpModernRequestContext.class, withSettings().mockMaker(MockMakers.PROXY));
        var auth = UsernamePasswordAuthenticationToken.authenticated("user", null, List.of());
        var scope = new Scope("tenant", "space");
        var tools = new ArticleKnowledgeMcpTools(queries, sources, revisions);
        when(context.transportContext()).thenReturn(McpTransportContext.create(Map.of("authorization", "untrusted")));
        assertThrows(AccessDeniedException.class, () -> tools.search(context, scope, "测试", 3, null).block());
        verifyNoInteractions(queries, sources, revisions);

        var expected = new ArticleKnowledgeService.SearchResults(List.of(), null, false);
        when(queries.knowledgeSearch(auth, scope, "测试", null, 3)).thenReturn(Mono.just(expected));
        when(context.transportContext()).thenReturn(McpTransportContext.create(Map.of(McpRequestAttributes.AUTHENTICATED_REQUEST, auth)));
        assertThrows(AccessDeniedException.class, () -> tools.search(context, scope, "测试", 3, null).block());

        when(context.transportContext()).thenReturn(McpTransportContext.create(Map.of(
                McpRequestAttributes.AUTHENTICATED_REQUEST, auth, McpRequestAttributes.RECHECK_REQUEST_SESSION, Mono.empty())));
        when(queries.requireKnowledgeDelivery(auth, scope, List.of())).thenReturn(Mono.empty());
        assertEquals(expected, tools.search(context, scope, "测试", 3, null).block());

        when(queries.requireKnowledgeDelivery(auth, scope, List.of())).thenReturn(Mono.error(new AccessDeniedException("Resource revoked")));
        assertThrows(AccessDeniedException.class, () -> tools.search(context, scope, "测试", 3, null).block());

        when(context.transportContext()).thenReturn(McpTransportContext.create(Map.of(
                McpRequestAttributes.AUTHENTICATED_REQUEST, auth,
                McpRequestAttributes.RECHECK_REQUEST_SESSION, Mono.error(new AccessDeniedException("Session revoked")))));
        assertThrows(AccessDeniedException.class, () -> tools.search(context, scope, "测试", 3, null).block());
    }
}
