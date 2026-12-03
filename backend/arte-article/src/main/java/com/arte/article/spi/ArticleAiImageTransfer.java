package com.arte.article.spi;

import com.arte.article.contract.ArticleCollaboration.Attachment;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.TrustedActor;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

/**
 * 将文章独立生图的固定结果转换为同一空间内可供正文引用的文章附件。
 * <p>
 * 调用方只提交服务端生成的执行标识，产物及幂等身份均由实现解析。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 16:30 ✾
 */
public interface ArticleAiImageTransfer {
    Mono<Attachment> transfer(Authentication authentication, TrustedActor actor, Target target,
                              String conversationId, String invocationId);
}
