package com.arte.core.pojo.reference;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.arte.core.utils.validation.ContractChecks;

import java.io.Serializable;

/**
 * 资源固定版本或草稿引用，范围由资源领域解释；同时有 version 和 draftId 时 version 为草稿基准版本。
 * 草稿必须有实际内容摘要；引用不携带全文或下载地址，不授予读取及外发权限。
 *
 * @param resourceType 资源类型标识
 * @param resourceId 资源 ID
 * @param version 固定版本；引用草稿时可填写草稿基准版本
 * @param draftId 草稿 ID；为 {@code null} 时引用固定版本
 * @param rangeRef 可选的资源片段引用，由所属业务领域解释
 * @param contentDigest 资源内容摘要，引用草稿时必填
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/4 22:01 ✾
 */
public record ResourceVersionRef(String resourceType, String resourceId, String version,
                                 @JsonProperty(required = false) String draftId,
                                 @JsonProperty(required = false) String rangeRef, String contentDigest,
                                 @JsonProperty(required = false)
                                 @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                 Long draftRevision) implements Serializable {

    public ResourceVersionRef(String resourceType, String resourceId, String version, String draftId, String rangeRef, String contentDigest) {
        this(resourceType, resourceId, version, draftId, rangeRef, contentDigest, null);
    }

    public ResourceVersionRef {
        ContractChecks.id(resourceType, "resourceType");
        ContractChecks.id(resourceId, "resourceId");
        ContractChecks.optionalId(version, "version");
        ContractChecks.optionalId(draftId, "draftId");
        ContractChecks.optionalId(rangeRef, "rangeRef");
        ContractChecks.require(version != null || draftId != null, "Resource version or draft identity is required");
        if (version != null) {
            ContractChecks.require(!version.equalsIgnoreCase("latest"), "Resource version must be fixed");
        }
        ContractChecks.require(draftRevision == null || draftId != null && draftRevision >= 0, "Invalid draft revision");
        if (contentDigest != null || draftId != null) {
            ContractChecks.digest(contentDigest, "contentDigest");
        }
    }
}
