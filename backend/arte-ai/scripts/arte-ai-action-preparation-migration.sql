CREATE TABLE IF NOT EXISTS arte_ai_action_preparation
(
    prepare_id     CHAR(36)   NOT NULL COMMENT '准备凭证标识，同时是固定输入快照的标识' PRIMARY KEY,
    owner_hash     CHAR(64)   NOT NULL COMMENT '租户、工作空间与主体的组合摘要',
    expires_ms     BIGINT     NOT NULL COMMENT '首次受理的截止时间，Unix 毫秒',
    plan_json      MEDIUMTEXT NOT NULL COMMENT '固定动作修订、模型、预算、费用上限及输入摘要',
    snapshot_json  MEDIUMTEXT COMMENT '待受理的实际输入快照，原子转存到执行快照后清空',
    operation_hash CHAR(64) COMMENT '首次权威受理绑定的操作键摘要，未受理时为空',
    INDEX idx_ai_action_preparation_expiry (operation_hash, expires_ms)
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4 COMMENT = 'AI 动作执行准备凭证及原操作绑定表';
