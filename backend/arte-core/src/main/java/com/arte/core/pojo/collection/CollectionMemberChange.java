package com.arte.core.pojo.collection;

import com.arte.core.enums.collection.CollectionMemberOperation;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.CommandMeta;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 集合成员写命令。集合自身和每个成员各占一次写门控检查，单次最多处理 99 个成员。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public record CollectionMemberChange(CommandMeta meta, Scope scope,
                                     ResourceRef collection, long expectedMembershipVersion,
                                     CollectionMemberOperation operation, List<ResourceRef> members) {

    public CollectionMemberChange {
        Objects.requireNonNull(meta, "meta");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(collection, "collection");
        Objects.requireNonNull(operation, "operation");
        PlatformChecks.require(collection.type().equals(COLLECTION), "collection resource type required");
        PlatformChecks.require(scope.tenantId().equals(collection.tenantId()), "collection tenant must match scope");
        PlatformChecks.version(expectedMembershipVersion, "expectedMembershipVersion");
        members = List.copyOf(members);
        PlatformChecks.require(!members.isEmpty() && members.size() <= 99, "member count must be 1..99");
        PlatformChecks.require(new HashSet<>(members).size() == members.size(), "duplicate member references");
        for (ResourceRef member : members) {
            PlatformChecks.require(scope.tenantId().equals(member.tenantId()), "member tenant must match scope");
            PlatformChecks.require(!collection.equals(member), "collection cannot reference itself as a member");
        }
    }

    /**
     * 领域在原写事务中完成授权并读取当前集合后调用。成员的真实空间仍由资源描述与授权服务核验。
     */
    public void validateAgainst(ResourceCollection current) {
        Objects.requireNonNull(current, "current");
        if (!scope.equals(current.scope()) || !collection.equals(current.resource())
                || members.stream().anyMatch(member -> !member.type().equals(current.memberType()))) {
            throw new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, meta.traceId());
        }
        if (expectedMembershipVersion != current.membershipVersion()) {
            throw new PlatformException(PlatformErrorCodeEnum.VERSION_CONFLICT, meta.traceId());
        }
    }

    /**
     * 使用原事务内按集合顺序读取的命中成员计算实际变更。调用方只需读取命令指定的成员。
     * 排序结果依次写入命中成员原占的位置。返回空清单表示保持成员版本。
     */
    public List<ResourceRef> membersToChange(List<ResourceRef> existingInOrder) {
        List<ResourceRef> existing = List.copyOf(existingInOrder);
        Set<ResourceRef> existingSet = Set.copyOf(existing);
        if (existingSet.size() != existing.size() || !members.containsAll(existingSet)) {
            throw new IllegalArgumentException("existing members must be a distinct subset of the command members");
        }
        return switch (operation) {
            case ADD -> members.stream().filter(member -> !existingSet.contains(member)).toList();
            case REMOVE -> existing;
            case REORDER -> {
                if (existing.size() != members.size()) {
                    throw new PlatformException(PlatformErrorCodeEnum.INVALID_ARGUMENT, meta.traceId());
                }
                yield existing.equals(members) ? List.of() : members;
            }
        };
    }
}
