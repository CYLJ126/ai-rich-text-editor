package com.arte.app.platform.article;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.contract.ArticleOrganization.Folder;
import com.arte.core.pojo.platform.Scope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ArticleFolderPathTest {
    private static final Scope SCOPE = new Scope("tenant", "workspace");
    private static final Folder ROOT = new Folder(SCOPE, "root", null, "Root", 0, 1);
    private static final Folder MIDDLE = new Folder(SCOPE, "middle", "root", "Middle", 0, 1);
    private static final Folder LEAF = new Folder(SCOPE, "leaf", "middle", "Leaf", 0, 1);
    private static final List<Folder> ANCESTORS = List.of(LEAF, MIDDLE, ROOT);

    @Test
    void returnsVisibleFoldersInRootToLeafOrder() {
        assertEquals(List.of(ROOT, MIDDLE, LEAF), R2dbcArticleWritingQueries.visibleFolderPath(ANCESTORS,
                Set.of("root", "middle", "leaf")));
    }

    @Test
    void stopsAtTheFirstHiddenAncestorAndRedactsItsId() {
        var detached = new Folder(SCOPE, LEAF.id(), null, LEAF.name(), LEAF.rank(), LEAF.version());
        assertEquals(List.of(detached), R2dbcArticleWritingQueries.visibleFolderPath(ANCESTORS, Set.of("root", "leaf")));
        assertEquals(List.of(), R2dbcArticleWritingQueries.visibleFolderPath(ANCESTORS, Set.of("root", "middle")));
    }

    @Test
    void refusesAnInvalidCycle() {
        assertThrows(ArticleFailure.class, () -> R2dbcArticleWritingQueries.visibleFolderPath(
                List.of(LEAF, MIDDLE, LEAF), Set.of("middle", "leaf")));
    }
}
