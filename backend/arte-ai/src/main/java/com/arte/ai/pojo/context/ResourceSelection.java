package com.arte.ai.pojo.context;

import com.arte.ai.common.validation.ContractChecks;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.io.Serializable;

/**
 * User-selected expected version and range. The adapter supplies the authoritative digest.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 20:12 ✾
 */
public record ResourceSelection(String resourceType, String resourceId, String version, String draftId,
                                Long draftRevision, String rangeRef,
                                ResourceVersionRef reference,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String credential) implements Serializable {
    public static final String CHAT_DOCUMENT = "chat-document";

    public ResourceSelection(String resourceType, String resourceId, String version, String draftId,
                             Long draftRevision, String rangeRef, ResourceVersionRef reference) {
        this(resourceType, resourceId, version, draftId, draftRevision, rangeRef, reference, null);
    }

    public ResourceSelection {
        ContractChecks.id(resourceType, "resourceType");
        ContractChecks.id(resourceId, "resourceId");
        ContractChecks.id(version, "version");
        ContractChecks.require(!version.equalsIgnoreCase("latest"), "Select a fixed version");
        ContractChecks.optionalId(draftId, "draftId");
        ContractChecks.optionalId(rangeRef, "rangeRef");
        if (credential != null) ContractChecks.text(credential, "resource credential", 24_576);
        ContractChecks.require(draftId == null ? draftRevision == null : draftRevision != null && draftRevision >= 0,
                "Select a synchronized draft revision");
    }

    /**
     * The supplied reference is an expectation, including its content digest.
     */
    public boolean matches(ResourceVersionRef fixed) {
        return resourceType.equals(fixed.resourceType()) && resourceId.equals(fixed.resourceId()) && version.equals(fixed.version())
                && java.util.Objects.equals(draftId, fixed.draftId()) && java.util.Objects.equals(draftRevision, fixed.draftRevision())
                && java.util.Objects.equals(rangeRef, fixed.rangeRef()) && (reference == null || reference.equals(fixed));
    }
}
