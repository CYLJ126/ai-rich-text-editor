package com.arte.article.spi;

import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

/**
 * 在响应式事务中对正式文章修订执行写命令。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 17:46 ✾
 */
public interface ArticleRevisionCommands {
    Mono<CommandReceipt<Checkpoint>> checkpoint(Authentication authentication, CommandMeta meta, Target target, long revisionNo, String name);
}
