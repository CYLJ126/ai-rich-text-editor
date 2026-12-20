-- Deploy to all API and Worker databases before asking the platform to retire legacy model adoption.
CREATE TABLE IF NOT EXISTS arte_ai_legacy_model_retirement
(
    id int NOT NULL COMMENT '平台唯一行，固定为 1',
    version bigint NOT NULL COMMENT '平台退役 CAS 版本',
    retired boolean NOT NULL COMMENT '是否永久关闭旧模型目录的新采用和执行',
    PRIMARY KEY (id),
    CHECK (id = 1 AND version >= 0)
) ENGINE=InnoDB COMMENT='平台旧模型目录退役开关';

INSERT INTO arte_ai_legacy_model_retirement (id, version, retired)
SELECT 1, 0, FALSE WHERE NOT EXISTS (SELECT 1 FROM arte_ai_legacy_model_retirement WHERE id = 1);
