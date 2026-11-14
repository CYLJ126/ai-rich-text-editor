package com.arte.core.spi.tag;

import com.arte.core.pojo.access.Action;
import com.arte.core.pojo.access.ResourceDescriptor;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.TrustedActor;
import com.arte.core.pojo.tag.ResourceTags.Target;

import java.util.Optional;

/**
 * 一个资源类型的可信标签适配。领域提供者负责状态与归属，公共授权服务负责读写资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public interface ResourceTagAdapter {

    ResourceType resourceType();

    Action readAction();

    Action editAction();

    /**
     * 读取当前业务范围内的资源描述。current=true 时在调用方写事务中锁定资源并读取最新事实。
     */
    Optional<ResourceDescriptor> describe(ResourceRef resource, boolean current);

    /**
     * 在原事务更新领域版本及其派生工作，返回新的资源版本。失败须抛出并回滚。
     */
    long bindingsChanged(TrustedActor actor, Target target, long expectedResourceVersion, String operationId);
}
