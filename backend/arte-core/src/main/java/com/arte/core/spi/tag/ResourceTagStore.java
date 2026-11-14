package com.arte.core.spi.tag;

import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.PageQuery;
import com.arte.core.pojo.platform.PageResult;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.pojo.tag.ResourceTags.State;
import com.arte.core.pojo.tag.ResourceTags.Tag;
import com.arte.core.pojo.tag.ResourceTags.Target;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 公共标签存储。所有写入加入公共本地事务，写事务内的 current 读取不得使用历史快照。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public interface ResourceTagStore {

    Optional<Tag> find(Scope scope, String tagId, boolean current);

    Optional<Tag> byName(Scope scope, String normalizedName);

    PageResult<Tag> children(Scope scope, String parentId, PageQuery page);

    /**
     * 写事务中的当前活跃兄弟节点，按 rank、id 升序。
     */
    List<Tag> currentChildren(Scope scope, String parentId);

    /**
     * state 为空时搜索两种状态，归档专用查询按归档时间倒序。
     */
    PageResult<Tag> search(Scope scope, String normalizedTerm, State state, PageQuery page);

    boolean hasChildren(Scope scope, String parentId, boolean current);

    void insert(Scope scope, Tag tag);

    boolean update(Scope scope, Tag tag, long expectedVersion);

    List<Tag> bindings(Target target, boolean current);

    /**
     * 只写入变化的关系，保留其余绑定的操作者和时间。
     */
    void changeBindings(Target target, Set<String> added, Set<String> removed, String actor, Instant now);

    /**
     * 按资源类型、资源 ID 顺序向前读取一个批次。
     */
    List<ResourceRef> resources(Scope scope, String tagId, ResourceType type, ResourceRef after, int limit);

    void purgeBindings(Target target);
}
