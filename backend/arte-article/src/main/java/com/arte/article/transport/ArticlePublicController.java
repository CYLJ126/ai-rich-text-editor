package com.arte.article.transport;

import com.arte.article.contract.ArticleCollaboration.DeliveryKind;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.spi.ArticlePublicDeliveryQueries;
import com.arte.article.spi.ArticleReadSessionExchange;
import com.arte.core.annotations.AnonymousAccess;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import static com.arte.article.contract.ArticleErrorCode.VERSION_CONFLICT;

/**
 * 提供匿名读者的文章与附件访问接口。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
@RestController
@RequestMapping(ArticlePublicController.PREFIX)
public class ArticlePublicController {

    static final String PREFIX = "/article-public";
    private static final String COOKIE = "arte_article_read";
    private final ArticlePublicDeliveryQueries deliveries;
    private final ArticleReadSessionExchange sessions;
    private final Map<String, Integer> attempts = new HashMap<>();
    private long minute;

    public ArticlePublicController(ArticlePublicDeliveryQueries deliveries, ArticleReadSessionExchange sessions) {
        this.deliveries = deliveries;
        this.sessions = sessions;
    }

    /**
     * 用来兑换阅读会话的分享密钥。
     *
     * @param secret 本次交换或签发的原始分享密钥
     */
    public record Secret(String secret) {
    }

    /**
     * 用分享密钥换取免登录阅读会话。
     */
    @AnonymousAccess
    @PostMapping("/links/{id}/session")
    public Mono<ResponseEntity<?>> exchange(@PathVariable String id, @RequestBody Secret secret, ServerWebExchange request) {
        var peer = request.getRequest().getRemoteAddress();
        if (!attempt(peer == null || peer.getAddress() == null ? null : peer.getAddress().getHostAddress())) {
            return Mono.just(ResponseEntity.status(429).headers(ArticleBinaryResponse.privateHeaders()).build());
        }
        String path = request.getRequest().getPath().contextPath().value() + PREFIX + "/links/" + id + "/";
        return sessions.exchange(id, secret.secret()).<ResponseEntity<?>>map(token -> {
            ResponseCookie cookie = ResponseCookie.from(COOKIE, token.value()).httpOnly(true).secure(true).sameSite("Strict")
                    .maxAge(token.age()).path(path).build();
            return ResponseEntity.noContent().headers(ArticleBinaryResponse.privateHeaders()).header(HttpHeaders.SET_COOKIE, cookie.toString()).build();
        }).onErrorResume(failure -> failure instanceof ArticleFailure || failure instanceof IllegalArgumentException,
                failure -> Mono.just(unavailable()));
    }

    /**
     * 读取公开发布或分享链接中的文章内容。
     */
    @AnonymousAccess
    @GetMapping({"/{channel:links}/{id}/content", "/{channel:publications}/{id}/content"})
    public Mono<ResponseEntity<?>> content(@PathVariable String channel, @PathVariable String id,
                                           @CookieValue(name = COOKIE, required = false) String token) {
        return Mono.defer(() -> deliveries.content(kind(channel), id, token))
                .<ResponseEntity<?>>map(body -> ResponseEntity.ok().headers(ArticleBinaryResponse.privateHeaders()).body(body))
                .onErrorReturn(failure -> failure instanceof ArticleFailure || failure instanceof IllegalArgumentException, unavailable());
    }

    /**
     * 按已交付版本读取公开附件。
     */
    @AnonymousAccess
    @GetMapping({"/{channel:links}/{id}/attachments/{generation}/{articleId}/{attachmentId}",
            "/{channel:publications}/{id}/attachments/{generation}/{articleId}/{attachmentId}"})
    public Mono<ResponseEntity<?>> attachment(@PathVariable String channel, @PathVariable String id, @PathVariable long generation,
                                               @PathVariable String articleId, @PathVariable String attachmentId,
                                               @CookieValue(name = COOKIE, required = false) String token,
                                               @RequestHeader(name = "Range", required = false) String range) {
        return Mono.defer(() -> deliveries.publicAttachment(kind(channel), id, token, generation, articleId, attachmentId))
                .<ResponseEntity<?>>map(file -> ArticleBinaryResponse.file(file, range, false))
                .onErrorResume(ArticleFailure.class, failure -> Mono.just(failure.code() == VERSION_CONFLICT
                        ? ResponseEntity.status(409).headers(ArticleBinaryResponse.privateHeaders()).build() : unavailable()))
                .onErrorReturn(IllegalArgumentException.class, unavailable());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, ServletRequestBindingException.class})
    public ResponseEntity<Void> malformedRequest() {
        return unavailable();
    }

    private synchronized boolean attempt(String address) {
        long now = Clock.systemUTC().millis() / 60_000;
        if (now != minute) {
            attempts.clear();
            minute = now;
        }
        if (!attempts.containsKey(address) && attempts.size() >= 4096) {
            return false;
        }
        return attempts.merge(address, 1, Integer::sum) <= 30;
    }

    private static DeliveryKind kind(String channel) {
        return channel.equals("links") ? DeliveryKind.LINK : DeliveryKind.PUBLICATION;
    }

    private static ResponseEntity<Void> unavailable() {
        return ResponseEntity.notFound().headers(ArticleBinaryResponse.privateHeaders()).build();
    }
}
