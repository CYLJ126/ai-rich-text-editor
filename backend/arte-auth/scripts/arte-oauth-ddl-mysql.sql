-- 新环境显式初始化。框架表列契约对应 Spring Security 7.2.0 的 JDBC schema。
-- JDBC 会话必须为 UTC。平台表与 OAuth 表使用同一个 MySQL 数据库。
CREATE TABLE oauth2_registered_client (
    id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    client_id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    client_id_issued_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    client_secret varchar(200),
    client_secret_expires_at timestamp NULL,
    client_name varchar(200) NOT NULL,
    client_authentication_methods varchar(1000) NOT NULL,
    authorization_grant_types varchar(1000) NOT NULL,
    redirect_uris varchar(1000),
    post_logout_redirect_uris varchar(1000),
    scopes varchar(1000) NOT NULL,
    client_settings varchar(2000) NOT NULL,
    token_settings varchar(2000) NOT NULL
) ENGINE=InnoDB;

CREATE TABLE oauth2_authorization (
    id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    registered_client_id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    principal_name varchar(256) COLLATE utf8mb4_bin NOT NULL,
    authorization_grant_type varchar(100) NOT NULL,
    authorized_scopes varchar(1000),
    attributes blob,
    state varchar(500) CHARACTER SET ascii COLLATE ascii_bin UNIQUE,
    authorization_code_value blob,
    authorization_code_issued_at timestamp NULL,
    authorization_code_expires_at timestamp NULL,
    authorization_code_metadata blob,
    access_token_value blob,
    access_token_issued_at timestamp NULL,
    access_token_expires_at timestamp NULL,
    access_token_metadata blob,
    access_token_type varchar(100),
    access_token_scopes varchar(1000),
    oidc_id_token_value blob,
    oidc_id_token_issued_at timestamp NULL,
    oidc_id_token_expires_at timestamp NULL,
    oidc_id_token_metadata blob,
    refresh_token_value blob,
    refresh_token_issued_at timestamp NULL,
    refresh_token_expires_at timestamp NULL,
    refresh_token_metadata blob,
    user_code_value blob,
    user_code_issued_at timestamp NULL,
    user_code_expires_at timestamp NULL,
    user_code_metadata blob,
    device_code_value blob,
    device_code_issued_at timestamp NULL,
    device_code_expires_at timestamp NULL,
    device_code_metadata blob,
    created_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (registered_client_id) REFERENCES oauth2_registered_client(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE oauth2_authorization_consent (
    registered_client_id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    principal_name varchar(256) COLLATE utf8mb4_bin NOT NULL,
    authorities varchar(1000) NOT NULL,
    PRIMARY KEY (registered_client_id, principal_name),
    FOREIGN KEY (registered_client_id) REFERENCES oauth2_registered_client(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE arte_oauth_client_state (
    client_id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    enabled boolean NOT NULL,
    disable_epoch bigint NOT NULL CHECK (disable_epoch >= 0),
    FOREIGN KEY (client_id) REFERENCES oauth2_registered_client(client_id)
) ENGINE=InnoDB;

CREATE TABLE arte_oauth_grant (
    grant_id char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    authorization_id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    code_digest char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    subject_id varchar(256) COLLATE utf8mb4_bin NOT NULL,
    account_epoch bigint NOT NULL CHECK (account_epoch >= 0),
    client_id varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_epoch bigint NOT NULL CHECK (client_epoch >= 0),
    resource varchar(1024) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    granted_scope varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tenant_id varchar(256) COLLATE utf8mb4_bin NOT NULL,
    workspace_id varchar(256) COLLATE utf8mb4_bin NOT NULL,
    tenant_generation bigint NOT NULL CHECK (tenant_generation >= 0),
    workspace_generation bigint NOT NULL CHECK (workspace_generation >= 0),
    state varchar(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL CHECK (state IN ('PENDING', 'ACTIVE', 'REVOKED')),
    created_at timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    expires_at timestamp(6) NOT NULL,
    activated_at timestamp(6) NULL,
    revoked_at timestamp(6) NULL,
    revoke_reason varchar(40) CHARACTER SET ascii COLLATE ascii_bin,
    KEY ix_arte_oauth_grant_subject(subject_id, created_at),
    FOREIGN KEY (authorization_id) REFERENCES oauth2_authorization(id),
    FOREIGN KEY (client_id) REFERENCES arte_oauth_client_state(client_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
