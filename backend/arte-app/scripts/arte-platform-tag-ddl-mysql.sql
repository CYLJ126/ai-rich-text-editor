-- Install after the platform workspace schema. The tag tree starts empty.
CREATE TABLE IF NOT EXISTS arte_platform_tag
(
    tenant_id       varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户',
    workspace_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属工作空间',
    id              varchar(64) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '稳定标签 ID',
    parent_id       varchar(64) CHARACTER SET ascii COLLATE ascii_bin      NULL COMMENT '同空间父标签 ID，空值表示根层',
    sort_rank       bigint                                                 NOT NULL COMMENT '同一父节点下的顺序',
    name            varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '标签显示名',
    normalized_name varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '名称规范化结果，归档时保留',
    state           varchar(16) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT 'ACTIVE 活跃，ARCHIVED 已归档',
    version         bigint                                                 NOT NULL COMMENT '节点乐观锁版本',
    created_by      varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '创作者稳定主体 ID',
    created_at      datetime(6)                                            NOT NULL COMMENT 'UTC 创建时间',
    archived_at     datetime(6)                                            NULL COMMENT 'UTC 归档时间',
    PRIMARY KEY (tenant_id, workspace_id, id),
    UNIQUE KEY uk_platform_tag_name (tenant_id, workspace_id, normalized_name),
    KEY ix_platform_tag_tree (tenant_id, workspace_id, parent_id, state, sort_rank, id),
    KEY ix_platform_tag_archived (tenant_id, workspace_id, state, archived_at, id),
    CHECK (sort_rank >= 0 AND version >= 0),
    CHECK ((state = 'ACTIVE' AND archived_at IS NULL) OR (state = 'ARCHIVED' AND archived_at IS NOT NULL)),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    FOREIGN KEY (tenant_id, workspace_id, parent_id) REFERENCES arte_platform_tag (tenant_id, workspace_id, id)
    ) ENGINE = InnoDB COMMENT ='工作空间公共标签树';

CREATE TABLE IF NOT EXISTS arte_platform_resource_tag
(
    binding_key   char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '完整空间、资源和标签身份的长度前缀摘要',
    tenant_id     varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户',
    workspace_id  varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '资源和标签的同一归属空间',
    resource_type varchar(96) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '平台登记的资源类型',
    resource_id   varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '资源稳定 ID，实际归属由领域适配核验',
    tag_id        varchar(64) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '关联标签 ID',
    bound_by      varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '绑定者稳定主体 ID',
    bound_at      datetime(6)                                            NOT NULL COMMENT 'UTC 绑定时间',
    PRIMARY KEY (binding_key),
    KEY ix_platform_resource_tag_target (tenant_id, workspace_id, resource_type, resource_id(192)),
    KEY ix_platform_resource_tag_reverse (tenant_id, workspace_id, tag_id, resource_type, resource_id(192)),
    FOREIGN KEY (tenant_id, workspace_id, tag_id) REFERENCES arte_platform_tag (tenant_id, workspace_id, id)
    ) ENGINE = InnoDB COMMENT ='公共标签与领域资源的关联';
