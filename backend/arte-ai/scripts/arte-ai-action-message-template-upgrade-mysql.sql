-- 已执行旧版 arte-ai-action-configuration-migration.sql 的实例执行此升级。
ALTER TABLE arte_ai_action_revision
    ADD COLUMN message_template_json MEDIUMTEXT COMMENT '个人消息模板覆盖 JSON，空值沿用原模板' AFTER overrides_json;
