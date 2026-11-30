package com.arte.app.platform.ai;

import com.arte.ai.pojo.model.ModelAccessCandidate;
import com.arte.ai.pojo.model.ModelResource;
import com.arte.ai.pojo.model.ModelResourceVersion;
import com.arte.core.enums.platform.PlatformErrorCodeEnum;
import com.arte.core.exception.platform.PlatformException;
import com.arte.core.pojo.platform.Scope;

import java.util.Objects;

/**
 * 模型调整访问控制规则
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 17:22 ✾
 */
final class ModelAclRules {

    private ModelAclRules() {
    }

    static void validate(Scope scope, ModelAccessCandidate candidate, ModelResourceVersion version, ModelResource resource) {
        if (!version.resource().equals(resource.resource()) || !scope.tenantId().equals(resource.ownership().tenantId())
                || resource.ownership().workspaceId() != null && !scope.workspaceId().equals(resource.ownership().workspaceId())
                || !candidate.binding().definition().equals(version.publication().binding().definition())
                || !Objects.equals(resource.bindingId(), candidate.binding().definition().id())
                || !candidate.publication(version.publication()).contentDigest().equals(version.publication().contentDigest())) {
            throw unavailable();
        }
    }

    static PlatformException unavailable() {
        return new PlatformException(PlatformErrorCodeEnum.AUTHORITY_UNAVAILABLE, "model-acl");
    }
}
