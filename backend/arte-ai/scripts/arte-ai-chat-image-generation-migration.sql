-- 存量数据库首次启用聊天生图前执行。新装由 arte-ai-ddl-mysql.sql 初始化。
alter table arte_ai_conversation
    add column active_media_invocation char(64) null comment '活动媒体调用 ID 哈希，与聊天占用独立';

alter table arte_ai_turn
    add column turn_kind varchar(16) not null default 'CHAT' comment 'CHAT 聊天或 MEDIA 生图',
    add index idx_arte_ai_turn_kind (conversation_key, turn_kind, sequence_no);

create table if not exists arte_ai_media_remote_task
(
    invocation_key  char(64)     not null primary key comment '原调用 ID 哈希',
    attempt_key     char(64)     not null unique comment '第一次外发的 Attempt ID 哈希',
    task_id         varchar(160) not null comment '供应商原任务 ID',
    phase           varchar(32)  not null comment '最近一次已确认的远端阶段',
    observed_at     bigint       not null comment 'UTC 毫秒，最后观察时刻',
    observe_until   bigint       not null comment 'UTC 毫秒，常规观察截止',
    reconcile_until bigint       not null comment 'UTC 毫秒，仅查询原任务的核对截止',
    save_until      bigint       null comment 'UTC 毫秒，首次记录远端成功后固定的保存截止',
    reported_images int          null comment '供应商报告的成功图片数量，空表示未知'
    ) engine = InnoDB comment '可查询的原生图任务恢复信息，领取由 Outbox 围栏管理';
