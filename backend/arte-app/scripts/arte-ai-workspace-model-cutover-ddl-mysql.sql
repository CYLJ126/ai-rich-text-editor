-- Additive migration after tenant catalog and workspace AI governance DDL.
CREATE TABLE IF NOT EXISTS arte_ai_workspace_model_cutover
(
    tenant_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '切换所属租户',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '切换执行空间',
    version bigint NOT NULL COMMENT '切换操作的 CAS 版本',
    payload longtext NOT NULL COMMENT '固定替换版本、配置和预算版本、审批编号及切换状态',
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (version > 0)
) ENGINE=InnoDB COMMENT='空间模型迁移与显式回切记录';
