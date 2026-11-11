package com.arte.article.api;

import com.arte.article.contract.ArticleContracts;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;

/**
 * 文章命令提交接口
 * <p>
 * 唯一正式正文提交边界；AC1 实现，不注册返回成功的空服务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public interface ArticleCommandService {

    CommandReceipt<ArticleContracts.SaveReceipt> create(TrustedActor actor, ArticleContracts.Create command);

    CommandReceipt<ArticleContracts.SaveReceipt> save(TrustedActor actor, ArticleContracts.Save command);
}
