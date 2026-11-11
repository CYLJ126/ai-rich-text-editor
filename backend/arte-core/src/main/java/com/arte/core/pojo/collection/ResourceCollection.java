package com.arte.core.pojo.collection;

import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.access.ResourceType;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.util.Objects;

import static com.arte.core.constant.platform.PlatformResourceTypes.COLLECTION;

/**
 * 工作空间内的有序资源集合
 * <p>
 * 成员类型由领域模块选择，成员关系和集合元信息分别提供版本。
 * 资源归属及访问资格由领域的资源描述与公共授权服务核验。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 19:50 ✾
 */
public record ResourceCollection(Scope scope, ResourceRef resource,
                                 ResourceType memberType, String name,
                                 String description, long version,
                                 long membershipVersion) {

    public ResourceCollection {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(memberType, "memberType");
        PlatformChecks.require(resource.type().equals(COLLECTION), "collection resource type required");
        PlatformChecks.require(scope.tenantId().equals(resource.tenantId()), "collection tenant must match scope");
        name = PlatformChecks.name(name);
        description = PlatformChecks.description(description);
        PlatformChecks.version(version, "version");
        PlatformChecks.version(membershipVersion, "membershipVersion");
    }
}
