package com.arte.article.api;

import com.arte.article.contract.ArticleContracts;
import com.arte.core.pojo.platform.CommandReceipt;
import com.arte.core.pojo.platform.TrustedActor;

/**
 * 提交文章创建和保存命令。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public interface ArticleCommandService {

    /**
     * 创建私有文章并保存初始正文。
     */
    CommandReceipt<ArticleContracts.SaveReceipt> create(TrustedActor actor, ArticleContracts.Create command);

    /**
     * 按预期版本保存正式正文。
     */
    CommandReceipt<ArticleContracts.SaveReceipt> save(TrustedActor actor, ArticleContracts.Save command);
}
