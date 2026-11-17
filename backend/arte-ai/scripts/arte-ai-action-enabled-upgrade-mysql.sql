-- 对已安装 AI 任务配置表的数据库执行一次。已有任务默认启用。
ALTER TABLE arte_ai_action_configuration
    ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE COMMENT '本人在当前工作空间是否启用此任务';
