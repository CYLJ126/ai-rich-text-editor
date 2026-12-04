-- 阶段 2 独立初始化。先执行平台和 arte-oauth-ddl-mysql.sql。
CREATE TABLE arte_oauth_catalog_subject (
    subject_id char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    client_id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    tenant_id varchar(256) COLLATE utf8mb4_bin NOT NULL,
    workspace_id varchar(256) COLLATE utf8mb4_bin NOT NULL,
    enabled boolean NOT NULL,
    security_epoch bigint NOT NULL CHECK (security_epoch >= 0),
    created_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    FOREIGN KEY (client_id) REFERENCES arte_oauth_client_state(client_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace(tenant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='目录巡检 SERVICE 主体与唯一授权空间，独立于用户账号和成员身份';
