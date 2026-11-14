package com.arte.core.pojo.tag;

import com.arte.core.pojo.access.ResourceRef;
import com.arte.core.pojo.platform.Scope;
import com.arte.core.utils.platform.PlatformChecks;

import java.time.Instant;
import java.util.List;

/**
 * 公共标签树、资源绑定及写命令的数据契约。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 12:10 ✾
 */
public final class ResourceTags {

    public static final String TAG_RECEIPT = "tag:node:v1";
    public static final String BINDINGS_RECEIPT = "tag:bindings:v1";

    private ResourceTags() {
    }

    public enum State {ACTIVE, ARCHIVED}

    public enum Placement {BEFORE, AFTER, LAST}

    /**
     * 标签字典的存储记录。
     */
    public record Tag(String id, String parentId, long rank, String name, String normalizedName, State state,
                      long version, String createdBy, Instant createdAt, Instant archivedAt) {
    }

    /**
     * 对外节点及可见父级路径。路径从根到直接父级。
     */
    public record Node(String id, String parentId, long rank, String name, State state, long version,
                       Instant archivedAt, boolean hasChildren, List<PathItem> path, List<BranchChange> branchChanges) {
        public Node {
            path = List.copyOf(path);
            branchChanges = branchChanges == null ? List.of() : List.copyOf(branchChanges);
        }

        public Node(String id, String parentId, long rank, String name, State state, long version,
                    Instant archivedAt, boolean hasChildren, List<PathItem> path) {
            this(id, parentId, rank, name, state, version, archivedAt, hasChildren, path, List.of());
        }
    }

    /**
     * 写回执包含本次操作一并改变的父级展开状态和兄弟节点版本。
     */
    public record BranchChange(String id, long rank, long version, boolean hasChildren) {
    }

    public record PathItem(String id, String name, State state) {
    }

    /**
     * 请求中的范围仅用于定位，应用服务须校验资源真实归属。
     */
    public record Target(Scope scope, ResourceRef resource) {
        public Target {
            PlatformChecks.require(scope != null && resource != null, "scope and resource are required");
            PlatformChecks.require(scope.tenantId().equals(resource.tenantId()), "cross-tenant tag target");
        }
    }

    public record Bindings(Target target, long resourceVersion, List<Node> tags) {
        public Bindings {
            tags = List.copyOf(tags);
        }
    }

    /**
     * 在指定父级的兄弟节点前、后或末尾放置标签。
     */
    public record Move(String tagId, long expectedVersion, String targetParentId, Placement placement,
                       String siblingId, Long expectedSiblingVersion) {
        public Move {
            ResourceTags.tagId(tagId, "tagId");
            PlatformChecks.version(expectedVersion, "expectedVersion");
            optionalTagId(targetParentId, "targetParentId");
            PlatformChecks.require(placement != null, "placement required");
            if (placement == Placement.LAST) {
                PlatformChecks.require(siblingId == null && expectedSiblingVersion == null, "LAST has no sibling");
            } else {
                ResourceTags.tagId(siblingId, "siblingId");
                PlatformChecks.require(!tagId.equals(siblingId), "target sibling is the moving node");
                PlatformChecks.require(expectedSiblingVersion != null, "expectedSiblingVersion required");
                PlatformChecks.version(expectedSiblingVersion, "expectedSiblingVersion");
            }
        }
    }

    public static void tagId(String id, String field) {
        PlatformChecks.require(id != null && id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"), field + " is invalid");
    }

    public static void optionalTagId(String id, String field) {
        if (id != null) tagId(id, field);
    }
}
