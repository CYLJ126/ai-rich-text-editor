CREATE TABLE IF NOT EXISTS arte_article_chat_version_index
(
    index_key    CHAR(64) CHARACTER SET ascii NOT NULL,
    scope_data   JSON                        NOT NULL,
    state        VARCHAR(16) CHARACTER SET ascii NOT NULL,
    fence        BIGINT                      NOT NULL,
    expires_at   DATETIME(6)                 NOT NULL,
    lease_until  DATETIME(6)                 NULL,
    PRIMARY KEY (index_key),
    INDEX idx_article_chat_version_work (state, expires_at, lease_until)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
