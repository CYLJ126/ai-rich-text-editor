package com.arte.article.contract;

import com.arte.article.application.ArticleDocumentCodec;
import com.arte.article.pojo.ArticleContentLimits;
import com.arte.article.transport.ArticleWritingErrors;
import com.arte.core.pojo.ResultContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.arte.article.contract.ArticleContracts.SCHEMA_VERSION;
import static org.junit.jupiter.api.Assertions.*;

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

    @Test
    void validatesImageAlignmentAndAcceptsOldImagesWithoutIt() {
        String image = """
                {"type":"doc","content":[{"type":"image","attrs":{"nodeId":"image", "src":"https://example.test/image.png"%s}}]}
                """;
        assertEquals(validate(image.formatted("")), validate(image.formatted(",\"alignment\":null")));
        for (String alignment : List.of("left", "center", "right")) {
            String field = "\"alignment\":\"" + alignment + "\"";
            assertTrue(validate(image.formatted("," + field)).json().contains(field));
        }
        rejects(image.formatted(",\"alignment\":\"justify\""));
    }

    @Test
    void pointsToTheInvalidImageInsidePastedContentWithoutReturningItsAddress() {
        var failure = assertThrows(ArticleFailure.class, () -> validate("""
                {"type":"doc","content":[
                  {"type":"paragraph","attrs":{"nodeId":"before"}},
                  {"type":"blockquote","attrs":{"nodeId":"quote"},"content":[
                    {"type":"image","attrs":{"nodeId":"photo","src":"http://pasted.example/private.png"}}
                  ]}
                ]}
                """));
        var response = new ArticleWritingErrors().failure(failure);
        var result = (ResultContext<?>) response.getBody();
        assertEquals(422, response.getStatusCode().value());
        assertEquals("INVALID_DOCUMENT", result.getCode());
        assertEquals(List.of(2, 1), ((ArticleFailure.DocumentIssue) result.getData()).path());
        assertTrue(result.getDesc().contains("第 2 个正文块（内部位置 1）"));
        assertTrue(result.getDesc().contains("图片地址无效"));
        assertFalse(result.getDesc().contains("pasted.example"));
    }

    private void rejects(String json) {
        ArticleFailure failure = assertThrows(ArticleFailure.class, () -> validate(json));
        assertEquals(ArticleErrorCode.INVALID_DOCUMENT, failure.code());
    }

    private ArticleDocumentCodec.Document validate(String json) {
        return codec.validate(new ArticleContracts.DocumentInput(SCHEMA_VERSION, json));
    }
}
