package com.arte.article.spi;

import com.arte.article.contract.ArticleGovernance;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

/**
 * 在同一响应式事务中复核文章写作设置的范围权限并保存设置与回执。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 16:21 ✾
 */
public interface ArticleWritingSettingsCommands {

    Mono<CommandReceipt<ArticleGovernance.Changed>> saveProfile(Authentication authentication, ArticleGovernance.ChangeProfile input, CommandMeta meta);

    Mono<CommandReceipt<ArticleGovernance.Changed>> saveTerms(Authentication authentication, ArticleGovernance.ChangeTerms input, CommandMeta meta);
}
