package com.arte.article.spi;

import com.arte.core.pojo.platform.TrustedActor;

/**
 * app 的可信同步 HTTP 身份桥接
 * <p>
 * Worker 不模拟原登录，也不在异步线程读取 ThreadLocal。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public interface ArticleActorResolver {

    TrustedActor currentActor();

    /**
     * 必须在调用方原写事务中复核当前账户、会话及稳定主体。
     */
    TrustedActor currentActorInTransaction();
}
