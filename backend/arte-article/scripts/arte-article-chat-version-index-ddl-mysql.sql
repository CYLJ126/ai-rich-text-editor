CREATE TABLE IF NOT EXISTS arte_article_chat_version_index
(
    index_key   CHAR(64) CHARACTER SET ascii    NOT NULL COMMENT '索引范围快照的规范化摘要，用于复用同一来源和配置的构建任务',
    scope_data  JSON                            NOT NULL COMMENT '索引范围快照，含租户和工作空间、固定文章修订或草稿版本及正文摘要、草稿归属和索引配置标识',
    state       VARCHAR(16) CHARACTER SET ascii NOT NULL COMMENT '索引状态：PENDING 待构建、RUNNING 构建中、DONE 就绪、FAILED 失败、EXPIRED 已过期',
    fence       BIGINT                          NOT NULL COMMENT '任务领取代次，每次领取递增，用于隔离各代索引并阻止旧任务回写状态',
    expires_at  DATETIME(6)                     NOT NULL COMMENT '版本索引有效期截止时间，过期后停止使用并进入清理（UTC）',
    lease_until DATETIME(6)                     NULL COMMENT '构建任务租约到期时间，租约超时后仍有效的任务可重新领取（UTC）',
    PRIMARY KEY (index_key),
    INDEX idx_article_chat_version_work (state, expires_at, lease_until)
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4
    COMMENT = '文章聊天历史修订和已同步私有草稿的按需检索索引任务及状态';
