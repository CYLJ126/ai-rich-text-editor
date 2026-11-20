package com.arte.article.spi;

import com.arte.article.contract.ArticleGovernance;
import com.arte.article.contract.ArticleContracts.SaveReceipt;
import com.arte.article.contract.ArticleWriting.Target;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.Scope;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 在响应式事务中复核空间权限，处理写作设置及个人治理通知。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 16:21 ✾
 */
public interface ArticleWritingSettingsCommands {

    Mono<Void> markNoticeRead(Authentication authentication, ArticleGovernance.MarkRead input);

    Mono<List<ArticleGovernance.NoticeView>> inbox(Authentication authentication, Scope scope);

    Mono<Void> requestAccess(Authentication authentication, ArticleGovernance.AccessApplication input);

    Mono<ArticleGovernance.MaintenanceView> maintenance(Authentication authentication, Target target);

    Mono<ArticleGovernance.Links> links(Authentication authentication, Target target);

    Mono<CommandReceipt<ArticleGovernance.Changed>> link(Authentication authentication, CommandMeta meta, ArticleGovernance.CreateLink input);

    Mono<CommandReceipt<ArticleGovernance.Changed>> unlink(Authentication authentication, CommandMeta meta, Target target, String id);

    Mono<List<ArticleGovernance.Template>> templates(Authentication authentication, Scope scope);

    Mono<CommandReceipt<ArticleGovernance.Changed>> registerTemplate(Authentication authentication, CommandMeta meta,
                                                                      ArticleGovernance.CreateTemplate input);

    Mono<CommandReceipt<ArticleGovernance.Changed>> disableTemplate(Authentication authentication, CommandMeta meta,
                                                                     ArticleGovernance.DisableTemplate input);

    Mono<CommandReceipt<SaveReceipt>> useTemplate(Authentication authentication, CommandMeta meta, ArticleGovernance.UseTemplate input);

    Mono<List<ArticleGovernance.ReviewView>> reviews(Authentication authentication, Target target);

    Mono<List<String>> reviewers(Authentication authentication, Target target, long page);

    Mono<CommandReceipt<ArticleGovernance.Changed>> requestReview(Authentication authentication, CommandMeta meta,
                                                                  ArticleGovernance.RequestReview input);

    Mono<CommandReceipt<ArticleGovernance.Changed>> updateReview(Authentication authentication, CommandMeta meta,
                                                                 ArticleGovernance.UpdateReview input);

    Mono<CommandReceipt<ArticleGovernance.Changed>> maintain(Authentication authentication, CommandMeta meta,
                                                            ArticleGovernance.ChangeMaintenance input);

    Mono<ArticleGovernance.WritingSettings> settings(Authentication authentication, Scope scope);

    Mono<CommandReceipt<ArticleGovernance.Changed>> saveProfile(Authentication authentication, ArticleGovernance.ChangeProfile input, CommandMeta meta);

    Mono<CommandReceipt<ArticleGovernance.Changed>> saveTerms(Authentication authentication, ArticleGovernance.ChangeTerms input, CommandMeta meta);
}
