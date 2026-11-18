package com.arte.app.platform.article;

import com.arte.article.application.ArticleKnowledgeService;
import com.arte.article.spi.ArticleActorResolver;
import com.arte.article.transport.ArticleKnowledgeMcpTools;
import com.arte.core.constant.McpRequestAttributes;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;
import io.modelcontextprotocol.common.McpTransportContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.context.McpSyncRequestContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ArticleKnowledgeMcpToolsTest {

    @Test
    void forwardsOnlyAuthenticationFromTheCurrentTransportRequest() {
        var identities = mock(ArticleActorResolver.class);
        var knowledge = mock(ArticleKnowledgeService.class);
        var context = mock(McpSyncRequestContext.class);
        var auth = mock(Authentication.class);
        var actor = mock(TrustedActor.class);
        var scope = new Scope("tenant", "space");
        var tools = new ArticleKnowledgeMcpTools(identities, knowledge);
        when(identities.authenticatedActor(null)).thenThrow(new AccessDeniedException("Missing authentication"));
        when(context.transportContext()).thenReturn(McpTransportContext.create(Map.of("authorization", "untrusted")));
        assertThrows(AccessDeniedException.class, () -> tools.search(context, scope, "测试", 3, null));
        verifyNoInteractions(knowledge);

        when(context.transportContext()).thenReturn(McpTransportContext.create(Map.of(McpRequestAttributes.AUTHENTICATED_REQUEST, auth)));
        when(identities.authenticatedActor(auth)).thenReturn(actor);
        var expected = new ArticleKnowledgeService.SearchResults(List.of(), null, false);
        when(knowledge.search(actor, scope, "测试", null, 3)).thenReturn(expected);
        assertEquals(expected, tools.search(context, scope, "测试", 3, null));
    }
}
