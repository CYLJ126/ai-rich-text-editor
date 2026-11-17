CREATE TABLE IF NOT EXISTS arte_ai_action_configuration
(
    id                        CHAR(64) NOT NULL COMMENT '由租户、工作空间、主体及任务标识派生的配置键摘要' PRIMARY KEY,
    configuration_version     BIGINT   NOT NULL COMMENT '配置乐观锁版本，保存修订或切换生效版本时递增',
    active_preset_id          VARCHAR(36) COMMENT '当前生效的个人预设标识，使用系统默认时为空',
    active_revision           BIGINT COMMENT '当前生效的个人预设修订号，使用系统默认时为空',
    active_definition_version VARCHAR
(
    128
) COMMENT '生效个人预设所基于的系统任务版本，使用系统默认时为空',
    enabled BOOLEAN NOT NULL DEFAULT TRUE COMMENT '本人在当前工作空间是否启用此任务'
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4 COMMENT ='AI 任务个人配置及生效版本表';

CREATE TABLE IF NOT EXISTS arte_ai_action_revision
(
    configuration_id      CHAR(64)     NOT NULL COMMENT '所属 AI 任务个人配置键摘要',
    preset_id             VARCHAR(36)  NOT NULL COMMENT '同一预设的稳定标识，各修订共用',
    preset_revision       BIGINT       NOT NULL COMMENT '预设的不可变修订号，从 1 开始递增',
    definition_version    VARCHAR(128) NOT NULL COMMENT '保存时固定的系统任务定义版本',
    overrides_json        MEDIUMTEXT   NOT NULL COMMENT '个人预设覆盖参数的 JSON 对象',
    message_template_json MEDIUMTEXT COMMENT '个人消息模板覆盖 JSON，空值沿用原模板',
    configuration_version BIGINT       NOT NULL COMMENT '创建该修订时的配置版本，用于历史记录排序与分页',
    PRIMARY KEY (configuration_id, preset_id, preset_revision),
    UNIQUE (configuration_id, configuration_version)
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4 COMMENT ='AI 任务个人预设修订历史表';

CREATE TABLE IF NOT EXISTS arte_ai_action_command
(
    configuration_id CHAR(64)   NOT NULL COMMENT '命令所属的 AI 任务个人配置键摘要',
    operation_hash   CHAR(64)   NOT NULL COMMENT '原操作键的摘要，用于配置命令去重和查找回执',
    request_digest   CHAR(64)   NOT NULL COMMENT '规范化命令请求的摘要，用于检测同键不同请求',
    receipt_json     MEDIUMTEXT NOT NULL COMMENT '原配置命令成功后的回执 JSON，用于幂等重放',
    PRIMARY KEY (configuration_id, operation_hash)
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4 COMMENT ='AI 任务个人配置命令回执表';
