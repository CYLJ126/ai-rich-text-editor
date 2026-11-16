-- 已有环境增量：在工具绑定迁移之后执行。既有绑定与调用记录按原协议保留。
create table if not exists arte_ai_tool_active_binding
(
    slot_key       char(64) not null comment '本人、执行空间及稳定工具 ID 的摘要',
    row_version    bigint   not null comment '从 1 开始的生效指向版本',
    operation_key  char(64) not null comment '本人作用域内的幂等操作摘要',
    request_digest char(64) not null comment '原启用请求摘要',
    snapshot       text     not null comment '不可变生效回执及固定方案引用',
    primary key (slot_key, row_version),
    unique key uk_tool_active_operation (operation_key)
    ) engine = InnoDB comment 'AI TOOL 个人生效版本及启用回执';
