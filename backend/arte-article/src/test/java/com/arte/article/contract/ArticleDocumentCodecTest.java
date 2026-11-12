package com.arte.article.contract;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.pojo.ArticleContentLimits;
import org.junit.jupiter.api.Test;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证正文校验、规范化和节点标识。
 */
class ArticleDocumentCodecTest {

    private final ArticleDocumentCodec codec = new ArticleDocumentCodec(ArticleContentLimits.defaults());

    @Test
    void canonicalizesObjectOrderAndDefaultsWhilePreservingText() {
        String first = """
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p"},
                "content":[{"type":"text","text":"中文 😀","marks":[{"type":"bold"}]}]}]}
                """;
        String second = """
                {"content":[{"content":[{"marks":[{"type":"bold"}],"text":"中文 😀","type":"text"}],
                "attrs":{"nodeId":"p","textAlign":null},"type":"paragraph"}],"type":"doc"}
                """;
        ArticleDocumentCodec.Document normalized = validate(first);
        assertEquals(normalized, validate(second));
        assertEquals(normalized, validate(normalized.json()));
        assertEquals("中文 😀", normalized.plainText());
    }

    @Test
    void rejectsAmbiguousUnsafeAndInvalidTrees() {
        rejects("""
                {"type":"doc","type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p"}}]}
                """);
        rejects("""
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p"}},
                {"type":"paragraph","attrs":{"nodeId":"p"}}]}
                """);
        rejects("""
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p"},"content":[
                {"type":"text","text":"unsafe","marks":[{"type":"link","attrs":{"href":"javascript:alert(1)"}}]}]}]}
                """);
        rejects("""
                {"type":"doc","content":[{"type":"paragraph","attrs":{"nodeId":"p"},"content":[
                {"type":"heading","attrs":{"nodeId":"heading","level":2}}]}]}
                """);
    }

    private void rejects(String json) {
        ArticleFailure failure = assertThrows(ArticleFailure.class, () -> validate(json));
        assertEquals(ArticleErrorCode.INVALID_DOCUMENT, failure.code());
    }

    private ArticleDocumentCodec.Document validate(String json) {
        return codec.validate(new ArticleContracts.DocumentInput(SCHEMA_VERSION, json));
    }
}
