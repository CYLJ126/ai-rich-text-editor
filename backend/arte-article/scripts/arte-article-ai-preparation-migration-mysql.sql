CREATE TABLE IF NOT EXISTS arte_article_ai_preparation
(
    id         CHAR(64)   NOT NULL COMMENT '由文章、主体、空间和 AI 准备凭证派生的键' PRIMARY KEY,
    expires_ms BIGINT     NOT NULL COMMENT '准备凭证有效期截止时间，Unix 毫秒',
    plan_json  MEDIUMTEXT NOT NULL COMMENT '固定文章基准、选区、任务版本及 AI 准备引用',
    INDEX idx_article_ai_preparation_expiry (expires_ms)
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4 COMMENT = '文章 AI 写作任务准备记录表';
