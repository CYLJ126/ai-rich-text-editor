package com.arte.article.spi;

import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleCollaboration.DeliveryContent;
import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleSearch.PublicResults;
import reactor.core.publisher.Mono;

/**
 * 当前公开交付正文和已发布派生附件的响应式读取。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/20 17:27 ✾
 */
public interface ArticlePublicDeliveryQueries {
    Mono<PublicResults> searchPublic(String keyword, String cursor, int limit);

    default Mono<PublicResults> searchPublic(String keyword, String cursor, int limit, boolean indexed) {
        return searchPublic(keyword, cursor, limit);
    }

    Mono<PublicResults> recentPublic(String cursor, int limit);

    Mono<DeliveryContent> content(DeliveryKind kind, String id, String token);

    Mono<Binary> publicAttachment(DeliveryKind kind, String id, String token, long generation,
                                  String articleId, String attachmentId);
}
