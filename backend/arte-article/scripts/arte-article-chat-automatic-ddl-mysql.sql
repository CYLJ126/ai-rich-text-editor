CREATE TABLE IF NOT EXISTS arte_article_chat_auto_preparation
(
    preparation_key CHAR(64) CHARACTER SET ascii NOT NULL COMMENT '自动选材准备编号，由执行归属、会话、输入草稿键及其版本生成',
    owner_digest    CHAR(64) CHARACTER SET ascii NOT NULL COMMENT '发起者归属摘要，包含租户 ID、工作空间 ID 和主体 ID',
    input_digest    CHAR(64) CHARACTER SET ascii NOT NULL COMMENT '完整输入的规范化摘要，用于校验同一准备编号的重复请求',
    payload         JSON                         NOT NULL COMMENT '输入与判别报价快照，含问题、文章修订、模型绑定、能力、预算、费用上限及报价指纹',
    quote_until     DATETIME(6)                  NOT NULL COMMENT '用户可确认问题判别报价的截止时间（UTC）',
    prepare_until   DATETIME(6)                  NOT NULL COMMENT '自动选材可使用本次判别结果的截止时间（UTC）',
    execution_until DATETIME(6)                  NULL COMMENT '用户确认后固定的问题判别执行截止时间，未确认时为空（UTC）',
    PRIMARY KEY (preparation_key),
    INDEX idx_article_chat_auto_expiry (prepare_until)
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4
    COMMENT = '文章聊天自动选材准备记录，用于登记问题判别报价、确认和执行期限';
