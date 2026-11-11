package com.arte.article.contract;

import java.io.Serial;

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

    public ArticleFailure(ArticleErrorCode code) {
        super(code.getDescription());
        this.code = code;
    }

    public ArticleErrorCode code() {
        return code;
    }
}
