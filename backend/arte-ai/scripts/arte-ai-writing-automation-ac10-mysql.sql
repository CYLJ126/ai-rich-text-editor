create table if not exists arte_ai_skill_version
(
    owner_key
    char
(
    64
) not null comment '租户、空间和稳定主体的归属摘要',
    skill_key char
(
    64
) not null comment '归属与 Skill 标识的摘要',
    version_no bigint not null comment '固定版本号',
    state varchar
(
    16
) not null comment '草稿、已验证、已发布、已停用',
    definition longtext not null comment '不可变的无脚本定义',
    trial_run_id char
(
    64
) null comment '已验证的试用任务',
    updated_at datetime
(
    6
) not null comment '状态更新时间',
    constraint arte_ai_skill_version_pk primary key
(
    owner_key,
    skill_key,
    version_no
),
    index arte_ai_skill_version_owner_idx
(
    owner_key,
    updated_at
)
    )
    comment '执行空间内的固定 Skill 版本';

create table if not exists arte_ai_automation_run
(
    owner_key
    char
(
    64
) not null comment '租户、空间和稳定主体的归属摘要',
    id char
(
    64
) not null comment '原任务意图的稳定 ID',
    target_key char
(
    64
) not null comment '目标资源类型和标识摘要',
    intent_hash char
(
    64
) not null comment '固定任务意图摘要',
    revision bigint not null comment '任务状态比较并交换版本',
    snapshot longtext not null comment '任务约束、检查点和调用回执',
    updated_at datetime
(
    6
) not null comment '任务更新时间',
    constraint arte_ai_automation_run_pk primary key
(
    owner_key,
    id
),
    index arte_ai_automation_run_owner_idx
(
    owner_key,
    target_key,
    updated_at
)
    )
    comment '有界自动化任务及固定检查点';
