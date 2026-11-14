package com.arte.core.api.tag;

import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.*;
import com.arte.core.pojo.tag.ResourceTags.Bindings;
import com.arte.core.pojo.tag.ResourceTags.Move;
import com.arte.core.pojo.tag.ResourceTags.Node;
import com.arte.core.pojo.tag.ResourceTags.Target;
import com.arte.core.spi.tag.ResourceTagAdapter;

import java.util.List;

/**
 * 工作空间标签树及受权资源绑定。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public interface ResourceTagService {

    PageResult<Node> list(TrustedActor actor, Scope scope, String parentId, PageQuery page);

    PageResult<Node> search(TrustedActor actor, Scope scope, String term, boolean includeArchived, PageQuery page);

    PageResult<Node> listArchived(TrustedActor actor, Scope scope, String term, PageQuery page);

    Node get(TrustedActor actor, Scope scope, String tagId);

    CommandReceipt<Node> create(TrustedActor actor, Scope scope, String parentId, String name, CommandMeta meta);

    CommandReceipt<Node> rename(TrustedActor actor, Scope scope, String tagId, String name, long expectedVersion, CommandMeta meta);

    CommandReceipt<Node> move(TrustedActor actor, Scope scope, Move move, CommandMeta meta);

    CommandReceipt<Node> archive(TrustedActor actor, Scope scope, String tagId, long expectedVersion, CommandMeta meta);

    CommandReceipt<Node> restore(TrustedActor actor, Scope scope, String tagId, String targetParentId, long expectedVersion, CommandMeta meta);

    Bindings getBindings(TrustedActor actor, Target target);

    CommandReceipt<Bindings> setBindings(TrustedActor actor, Target target, List<String> tagIds,
                                         long expectedResourceVersion, CommandMeta meta);

    PageResult<ResourceRef> listResources(TrustedActor actor, Scope scope, String tagId, ResourceType type, PageQuery page);

    /**
     * 内部最终清理。模块先在同一写事务取得空间门控和资源锁，然后在删除资源事实前，以注册的适配器调用。
     */
    void purgeBindingsInCurrentTransaction(ResourceTagAdapter caller, Target target);
}
