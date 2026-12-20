-- Additive migration for databases with arte-platform-ddl-mysql.sql already installed.
CREATE TABLE IF NOT EXISTS arte_ai_tenant_catalog_revision
(
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '目录所属租户',
    version      bigint       NOT NULL COMMENT '租户内不可变修订号',
    payload      longtext     NOT NULL COMMENT '连接、方案、费率版本及空间授权，不含密钥',
    published_by varchar(256) NOT NULL COMMENT '操作主体 ID',
    published_at datetime(6) NOT NULL COMMENT 'UTC 发布时间',
    PRIMARY KEY (tenant_id, version),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id),
    CHECK (version > 0)
) ENGINE=InnoDB COMMENT='租户 AI 目录修订';

CREATE TABLE IF NOT EXISTS arte_ai_tenant_catalog_head
(
    tenant_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '目录所属租户',
    version   bigint NOT NULL COMMENT '当前已发布修订',
    adoption_enabled boolean NOT NULL DEFAULT FALSE COMMENT '是否已切换本租户的模型新采用入口',
    PRIMARY KEY (tenant_id),
    FOREIGN KEY (tenant_id, version) REFERENCES arte_ai_tenant_catalog_revision (tenant_id, version)
) ENGINE=InnoDB COMMENT='租户 AI 目录当前修订';
