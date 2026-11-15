-- 在启用 arte.ai-new-chat-command.gate-enabled 前，对 AI 执行数据库执行本脚本。
-- 启用 send-enabled 前，先在所有受理会话写入的节点启用会话门控。
-- 回退时先关闭 send-enabled，保留会话门控和可处理已登记命令的执行节点。

create table if not exists arte_ai_chat_defaults
(
    conversation_key char(64) character set ascii collate ascii_bin not null comment '会话 ID 的摘要'
    primary key,
    payload          longtext                                       not null comment '会话默认配置快照，包含配置版本、默认助手及工具'
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天会话默认配置表';

create table if not exists arte_ai_chat_defaults_receipt
(
    command_key    char(64) character set ascii collate ascii_bin not null comment '会话默认配置修改命令的幂等键摘要'
    primary key,
    request_digest char(64) character set ascii collate ascii_bin not null comment '规范化配置修改请求的摘要，用于核对原键重放',
    payload        longtext                                       not null comment '首次成功应用的配置快照，用于返回原命令回执'
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天会话默认配置修改回执表';

create table if not exists arte_ai_chat_confirmation_scope
(
    conversation_key char(64) character set ascii collate ascii_bin not null comment '会话 ID 的摘要'
    primary key,
    version_no       bigint                                         not null comment '确认范围版本，保存或撤回时递增',
    payload          longtext                                       null comment '已授权沿用的确认范围快照，撤回后为空'
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天会话可沿用的确认范围表';

create table if not exists arte_ai_chat_confirmation
(
    ticket_key char(64) character set ascii collate ascii_bin not null comment '发送预检确认票据 ID 的摘要'
    primary key,
    expires_ms bigint                                         not null comment '票据到期时间（UTC Unix 毫秒）',
    claimed_by char(64) character set ascii collate ascii_bin null comment '已使用该票据的发送命令键摘要，未使用时为空',
    payload    longtext                                       not null comment '票据快照，包含归属、预检计划及当时的确认范围版本',
    key idx_ai_chat_confirmation_expiry (expires_ms)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天发送预检确认票据表';

create table if not exists arte_ai_chat_command
(
    command_key      char(64) character set ascii collate ascii_bin not null comment '发送命令的原幂等键摘要'
    primary key,
    conversation_key char(64) character set ascii collate ascii_bin not null comment '会话 ID 的摘要',
    active_key       char(64) character set ascii collate ascii_bin null comment '待确认时保存会话键，受理或结案后清空',
    execution_key    char(64) character set ascii collate ascii_bin not null comment '预分配的下游执行 ID 的摘要',
    operation_key    varchar(256)                                   not null comment '调用方提交的原幂等键，用于核对发送结果',
    expires_ms       bigint                                         not null comment '原发送命令的截止时间（UTC Unix 毫秒）',
    registered_ms    bigint                                         not null comment '发送命令的登记时间（UTC Unix 毫秒）',
    state            varchar(16)                                    not null comment '发送状态：PENDING 待确认、ACCEPTED 已受理、NOT_ACCEPTED 未受理',
    accepted_ms      bigint                                         null comment '下游执行受理时间（UTC Unix 毫秒），未受理时为空',
    reason           varchar(64)                                    null comment '未受理的原因代码',
    payload          longtext                                       not null comment '原发送命令快照，含预检计划、固定执行身份及可用的受理回执',
    unique key uk_ai_chat_command_active (active_key),
    unique key uk_ai_chat_command_execution (execution_key),
    key idx_ai_chat_command_expiry (state, expires_ms, command_key),
    key idx_ai_chat_command_recent (conversation_key, registered_ms, command_key)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天发送命令及受理回执表';
