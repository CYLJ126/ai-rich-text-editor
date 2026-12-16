package com.arte.article.contract;

import java.io.Serial;
import java.io.Serializable;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 面向调用方的文章失败，消息只包含可公开的错误说明。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 20:44 ✾
 */
public final class ArticleFailure extends RuntimeException {

    @Serial
    private static final long serialVersionUID = -1835038174910933470L;

    private final ArticleErrorCode code;
    private final DocumentIssue documentIssue;

    public ArticleFailure(ArticleErrorCode code) {
        this(code, null);
    }

    private ArticleFailure(ArticleErrorCode code, DocumentIssue documentIssue) {
        super(documentIssue == null ? code.getDescription() : code.getDescription() + "：" + documentIssue.description());
        this.code = code;
        this.documentIssue = documentIssue;
    }

    public ArticleErrorCode code() {
        return code;
    }

    public DocumentIssue documentIssue() {
        return documentIssue;
    }

    public static ArticleFailure withReason(ArticleErrorCode code, String reason) {
        return new ArticleFailure(code, new DocumentIssue(List.of(), reason));
    }

    public static ArticleFailure invalidDocument(List<Integer> path, String reason) {
        return new ArticleFailure(ArticleErrorCode.INVALID_DOCUMENT, new DocumentIssue(List.copyOf(path), reason));
    }

    public static ArticleFailure invalidCanvas(String path) {
        return new ArticleFailure(ArticleErrorCode.CANVAS_INVALID_SOURCE,
                new DocumentIssue(List.of(), "白板内容无效：" + path));
    }

    public static ArticleFailure invalidCanvasAi(String path, String reason) {
        return new ArticleFailure(ArticleErrorCode.CANVAS_AI_INVALID_OUTPUT, new DocumentIssue(List.of(), path + "：" + reason));
    }

    /**
     * 正文中从一开始计数的子节点路径，以及不含正文原文的校验说明。
     */
    public record DocumentIssue(List<Integer> path, String reason) implements Serializable {
        private String description() {
            if (path.isEmpty()) return reason;
            String position = "第 " + path.getFirst() + " 个正文块";
            if (path.size() > 1) {
                position += "（内部位置 " + path.subList(1, path.size()).stream()
                        .map(String::valueOf).collect(Collectors.joining(" → ")) + "）";
            }
            return position + "，" + reason;
        }
    }
}
