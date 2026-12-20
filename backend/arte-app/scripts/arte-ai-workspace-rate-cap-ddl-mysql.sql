-- Additive migration after public workspace and AI governance DDL.
CREATE TABLE IF NOT EXISTS arte_ai_workspace_rate_cap
(
    tenant_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '审批所属租户',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '审批适用空间',
    payload longtext NOT NULL COMMENT '租户批准的精确费率和分主体额度上限',
    version bigint NOT NULL COMMENT '审批 CAS 版本',
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (version > 0)
) ENGINE=InnoDB COMMENT='租户审批的空间 AI 费率和额度上限';
