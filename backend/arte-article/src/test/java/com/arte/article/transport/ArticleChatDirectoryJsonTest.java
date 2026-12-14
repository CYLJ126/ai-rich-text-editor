package com.arte.article.transport;

import com.arte.article.contract.ArticleChatDirectory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArticleChatDirectoryJsonTest {
    private final JsonMapper json = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();

    @Test
    void omittedWorkspaceReadsOnlyTheCurrentArticle() {
        var request = json.readValue("""
                {"target":{"scope":{"tenantId":"tenant","workspaceId":"space"},"articleId":"article"},
                 "title":"","window":{"normalSize":20}}
                """, ArticleChatDirectory.Window.class);
        assertFalse(request.workspace());
    }

    @Test
    void subsequentPagesAllowOmittedOptionalFlagsAndKeepExplicitWorkspaceScope() {
        String request = """
                {"target":{"scope":{"tenantId":"tenant","workspaceId":"space"},"articleId":"article"},
                 "page":{"pinned":false,"size":20,"cursor":"next"}%s}
                """;
        var article = json.readValue(request.formatted(""), ArticleChatDirectory.Page.class);
        assertFalse(article.workspace());
        assertFalse(article.page().includeTotal());
        var workspace = json.readValue(request.formatted(",\"workspace\":true"), ArticleChatDirectory.Page.class);
        assertTrue(workspace.workspace());
        assertFalse(workspace.page().includeTotal());
    }
}
