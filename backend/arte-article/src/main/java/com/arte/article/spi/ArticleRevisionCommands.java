package com.arte.article.spi;

import com.arte.article.contract.ArticleContracts.Create;
import com.arte.article.contract.ArticleContracts.Save;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleWriting.Checkpoint;
import com.arte.article.contract.ArticleWriting.Metadata;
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
    Mono<CommandReceipt<SaveReceipt>> create(Authentication authentication, Create command);

    Mono<CommandReceipt<Checkpoint>> checkpoint(Authentication authentication, CommandMeta meta, Target target, long revisionNo, String name);

    Mono<CommandReceipt<SaveReceipt>> save(Authentication authentication, Save command);

    Mono<CommandReceipt<SaveReceipt>> updateMetadata(Authentication authentication, CommandMeta meta, Target target, long expected, String title, Metadata metadata);

    Mono<CommandReceipt<SaveReceipt>> restore(Authentication authentication, CommandMeta meta, Target target, long expected, long sourceRevision);
}
