package com.arte.app.platform.persistence.entity;

import com.arte.app.pojo.platform.PlatformCommandDto;

/** Test mapping for JDBC command receipt comparisons. */

public class PlatformCommandFixtureRow extends PlatformCommandDto {

    private String operationId;

    @Override
    public String getOperationId() {
        return operationId;
    }

    @Override
    public void setOperationId(String operationId) {
        this.operationId = operationId;
        super.setOperationId(operationId);
    }

    public static PlatformCommandFixtureRow from(PlatformCommandDto source) {
        var row = new PlatformCommandFixtureRow();
        row.setOperationId(source.getOperationId());
        row.setIdentityDigest(source.getIdentityDigest());
        row.setActorId(source.getActorId());
        row.setTenantId(source.getTenantId());
        row.setWorkspaceId(source.getWorkspaceId());
        row.setCommandType(source.getCommandType());
        row.setOperationKey(source.getOperationKey());
        row.setRequestDigest(source.getRequestDigest());
        row.setResultSchema(source.getResultSchema());
        row.setReceipt(source.getReceipt());
        row.setVersion(source.getVersion());
        return row;
    }
}
