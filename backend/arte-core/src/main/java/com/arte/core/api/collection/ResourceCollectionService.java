package com.arte.core.api.collection;

import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.collection.CollectionMemberChange;
import com.arte.core.pojo.collection.ResourceCollection;
import com.arte.core.pojo.platform.*;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.Objects;

/**
 * 领域模块实现的集合查询与成员管理接口
 * <p>
 * 集合和成员各自经过统一授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public interface ResourceCollectionService {

    /**
     * 查询经集合读取授权的元信息。
     */
    ResourceCollection get(TrustedActor actor, Scope scope, ResourceRef collection);

    /**
     * 按授权过滤后分页，成员版本、结果和可见总数来自同一读取快照。
     */
    MemberPage listMembers(TrustedActor actor, Scope scope, ResourceRef collection, PageQuery page);

    /**
     * 在同一事务内校验集合编辑权限、成员真实范围及领域资格，再按预期成员版本提交关系变更。
     * 同一命令重放使用原回执。无变化保留成员版本，实际变化推进一次成员版本。
     * 回执的 resultVersion 对应 membershipVersion。
     */
    CommandReceipt<ResourceCollection> changeMembers(TrustedActor actor, CollectionMemberChange command);

    record MemberPage(long membershipVersion, PageResult<ResourceRef> members) {

        public MemberPage {
            PlatformChecks.version(membershipVersion, "membershipVersion");
            Objects.requireNonNull(members, "members");
        }
    }
}
