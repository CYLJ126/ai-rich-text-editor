package com.arte.core.spi.access;

import com.arte.core.pojo.access.GrantRecipient;
import com.arte.core.pojo.access.ResourceAccessViews.GrantView;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.platform.TrustedActor;

import java.time.Instant;
import java.util.Collection;

/**
 * 领域容器分享在本地事务内使用的授权端口，来源标识仅由服务端生成。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 22:40 ✾
 */
public interface ContainerGrantService {

    /**
     * 在取得租户／空间门控之前锁定操作者和全部直接接收主体。
     */
    void prepareSubjects(TrustedActor actor, Collection<String> recipients);

    /**
     * 校验接收对象当前身份、范围、共享策略及期限。调用者先检查容器分享权限。
     */
    void validateRecipient(TrustedActor actor, Scope scope, ResourceRef container, GrantRecipient recipient, Instant expiresAt);

    /**
     * 预览同一授予路径，并在指定主体场景检查其当前是否已可读。
     */
    Boolean previewRead(TrustedActor actor, Scope scope, ResourceRef article, GrantRecipient recipient, Instant expiresAt);

    /**
     * 校验撤销容器分享的资格，归档状态只允许收回既有来源。
     */
    void requireShareReduction(TrustedActor actor, Scope scope, ResourceRef container);

    /**
     * 核对已取得主体门控的成员当前能否阅读和管理这篇文章。
     */
    boolean canReadAndManageArticle(Scope scope, ResourceRef article, String subjectId);

    /**
     * 核验发起人与接收对象后授予文章读取，并在同一事务登记授权。
     * 调用者必须在提交前写入与返回 grantId 绑定的领域来源。
     */
    GrantView grantRead(TrustedActor actor, Scope scope, ResourceRef article, GrantRecipient recipient,
                        Instant expiresAt, String sourceId, long expectedAclVersion);

    /**
     * 在受权的领域变更事务内推进来源相关的授权版本及所属范围授权代次。
     */
    void sourceChanged(TrustedActor actor, Scope scope, ResourceRef resource, String operationId);
}
