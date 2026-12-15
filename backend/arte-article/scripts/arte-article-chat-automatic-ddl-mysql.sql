CREATE TABLE IF NOT EXISTS arte_article_chat_auto_preparation
(
    preparation_key CHAR(64) CHARACTER SET ascii NOT NULL,
    owner_digest    CHAR(64) CHARACTER SET ascii NOT NULL,
    input_digest    CHAR(64) CHARACTER SET ascii NOT NULL,
    payload         JSON                        NOT NULL,
    quote_until     DATETIME(6)                  NOT NULL,
    prepare_until   DATETIME(6)                  NOT NULL,
    execution_until DATETIME(6)                  NULL,
    PRIMARY KEY (preparation_key),
    INDEX idx_article_chat_auto_expiry (prepare_until)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
