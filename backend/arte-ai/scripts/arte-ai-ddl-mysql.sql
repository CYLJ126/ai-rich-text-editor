-- 新 AI 独立存储表：由部署流程显式执行，不在应用启动时执行。
-- 表名统一使用 arte_ai_ 前缀；连接及数据库时区统一 UTC，所有表使用 InnoDB。
-- AI 执行存储由 R2DBC 端口访问，事务和权限边界由应用维护。
-- *_key 为 UTF-8 长度前缀编码的 SHA-256；workspace_snapshot 为 schemaVersion=1 的内部 JSON 快照。
-- 对应 Java 字段／Mapper 参数使用 workspaceSnapshot；快照内容随各表对象而定，不代表公共空间实体快照。

create table arte_ai_lock
(
    lock_key char(64) not null comment '互斥作用域哈希，仅用于数据库行锁，不保存业务数据'
        primary key
) engine = InnoDB comment '新 AI 分布式事务锁表';

create table arte_ai_invocation
(
    id_key             char(64) not null comment '逻辑调用 ID 哈希'
        primary key,
    owner_key          char(64) not null comment '租户、工作空间、主体组成的归属哈希',
    workspace_snapshot longtext not null comment '逻辑调用权威快照，包含状态、版本及执行上下文',
    next_attempt       int      not null comment '最近已分配的尝试序号，初始为 0',
    next_fence         bigint   not null comment '最近已分配的 fencing token，初始为 0',
    next_sequence      bigint   not null comment '最近已提交的事件序号，初始为 0',
    retained_after     bigint   not null comment '已裁剪事件的最大序号，初始为 0',
    written_bytes      bigint   not null comment '累计输出批次编码字节数，裁剪事件不减少该值'
) engine = InnoDB comment '新 AI 逻辑调用表';

create table arte_ai_acceptance
(
    scope_key       char(64) not null comment '归属及 capability ID 组成的幂等作用域哈希',
    idempotency_key char(64) not null comment '幂等键哈希',
    request_digest  char(64) not null comment '可信准入层生成的规范化请求摘要',
    invocation_key  char(64) not null comment '首次受理的逻辑调用 ID 哈希',
    primary key (scope_key, idempotency_key)
) engine = InnoDB comment '新 AI 受理幂等记录表';

create table arte_ai_attempt
(
    id_key             char(64)    not null comment '执行尝试 ID 哈希'
        primary key,
    invocation_key     char(64)    not null comment '所属逻辑调用 ID 哈希',
    attempt_number     int         not null comment '该调用内的尝试序号，从 1 开始递增',
    purpose            varchar(16) not null comment '租约用途：EXECUTE-执行；RECONCILE-核对',
    workspace_snapshot longtext    not null comment '执行尝试快照，包含版本、Worker、租约及 fencing token',
    constraint uk_arte_ai_attempt_number
        unique (invocation_key, attempt_number)
) engine = InnoDB comment '新 AI 执行尝试表';

create table arte_ai_event
(
    invocation_key     char(64) not null comment '所属逻辑调用 ID 哈希',
    sequence_no        bigint   not null comment '调用内连续递增的事件序号，从 1 开始',
    workspace_snapshot longtext not null comment '已提交事件快照，包含有界输出批次、状态或终态',
    primary key (invocation_key, sequence_no)
) engine = InnoDB comment '新 AI 耐久执行事件表';

create table arte_ai_operation
(
    invocation_key  char(64)     not null comment '所属逻辑调用 ID 哈希',
    operation_key   char(64)     not null comment '操作类型及业务防重键组成的哈希',
    digest          char(64)     not null comment '首次提交的操作内容摘要',
    first_sequence  bigint       not null comment '首次提交的首条事件序号',
    event_count     int          not null comment '首次提交的事件数量',
    result_snapshot longtext     null comment '完成调用或控制回执快照，用于幂等重放',
    evidence_ref    varchar(256) null comment '可信远端核对证据引用',
    primary key (invocation_key, operation_key)
) engine = InnoDB comment '新 AI 追加及完成操作防重表';

create table arte_ai_outbox
(
    message_key     char(64)     not null comment '调用 ID、消息类型及事件序号组成的消息哈希'
        primary key,
    invocation_key  char(64)     not null comment '所属逻辑调用 ID 哈希',
    invocation_id   varchar(256) not null comment '逻辑调用原始业务 ID',
    owner_tenant    varchar(256) not null comment '受理时的租户 ID',
    owner_workspace varchar(256) not null comment '受理时的工作空间 ID',
    owner_subject   varchar(256) not null comment '受理时的主体 ID',
    kind            varchar(16)  not null comment '消息类型：DISPATCH-派发；EVENT-事件通知',
    sequence_no     bigint       not null comment '事件序号；派发消息为 0',
    worker_id       varchar(256) null comment '当前领取消息的 Worker ID',
    token           bigint       not null comment '消息租约 fencing token，初始为 0',
    lease_until     bigint       not null comment '租约截止时间，UTC Unix 毫秒，初始为 0',
    delivered       int          not null comment '是否已确认投递：0-否；1-是',
    work_class      varchar(32)  not null default 'GENERATION' comment '受信调度类别；EVENT 忽略此字段',
    provider_key    char(64)     not null default '' comment '固定提供者身份哈希',
    space_key       char(64)     not null default '' comment '租户和空间组合哈希',
    subject_key     char(64)     not null default '' comment '租户和主体组合哈希',
    queued_at       bigint       not null default 0 comment '原受理排队时刻 UTC Unix 毫秒',
    queue_deadline  bigint       not null default 0 comment '原排队绝对期限 UTC Unix 毫秒',
    queue_pending   int          not null default 0 comment '是否仍在排队',
    queue_reserved  int          not null default 0 comment '是否占用队列准入预留；生成保留至终态以覆盖重试',
    finished        int          not null default 0 comment '调用是否已终态；仅用于调度收尾，不替代 Invocation 权威',
    constraint uk_arte_ai_outbox_event
        unique (invocation_key, kind, sequence_no)
) engine = InnoDB comment '新 AI 耐久派发及事件 Outbox 表';

create index idx_arte_ai_outbox_pending
    on arte_ai_outbox (kind, delivered, lease_until);

create table arte_ai_conversation
(
    id_key                  char(64) not null comment '会话 ID 哈希'
        primary key,
    owner_key               char(64) not null comment '租户、工作空间、主体组成的归属哈希',
    version_no              bigint   not null comment '会话版本，受理新调用时递增',
    active_invocation       char(64) null comment '当前活跃调用 ID 哈希；已知终态释放，UNKNOWN 保留',
    active_media_invocation char(64) null comment '活动媒体调用 ID 哈希，与聊天占用独立',
    workspace_snapshot      longtext not null comment '会话权威快照'
) engine = InnoDB comment '新 AI 独立会话表';

create table arte_ai_turn
(
    id_key             char(64)    not null comment '交流轮次 ID 哈希'
        primary key,
    conversation_key   char(64)    not null comment '所属会话 ID 哈希',
    sequence_no        bigint      not null comment '会话内连续递增的轮次序号，从 1 开始',
    turn_kind          varchar(16) not null default 'CHAT' comment 'CHAT 聊天或 MEDIA 生图',
    key idx_arte_ai_turn_kind (conversation_key, turn_kind, sequence_no),
    workspace_snapshot longtext    not null comment '轮次快照，包含固定用户输入、历史路径及调用候选',
    constraint uk_arte_ai_turn_sequence
        unique (conversation_key, sequence_no)
) engine = InnoDB comment '新 AI 交流轮次表';

create table arte_ai_account
(
    id_key             char(64) not null comment '预算账户引用哈希'
        primary key,
    owner_key          char(64) not null comment '租户、工作空间、主体组成的归属哈希',
    workspace_snapshot longtext not null comment '预算账户快照，包含币种、固定费率、限额、held、charged 及版本'
) engine = InnoDB comment '新 AI 预算账户表';

create table arte_ai_reservation
(
    id_key             char(64) not null comment '预算预留 ID 哈希'
        primary key,
    account_key        char(64) not null comment '所属预算账户引用哈希',
    invocation_key     char(64) not null comment '所属逻辑调用 ID 哈希',
    attempt_key        char(64) not null comment '所属执行尝试 ID 哈希，每次尝试最多一个预留',
    workspace_snapshot longtext not null comment '预算预留快照，包含金额、费率、状态、版本及有效期',
    constraint uk_arte_ai_reservation_attempt
        unique (attempt_key)
) engine = InnoDB comment '新 AI 预算预留表';

create table arte_ai_settlement
(
    reservation_key    char(64)     not null comment '所属预算预留 ID 哈希',
    settlement_key     char(64)     not null comment '结算业务防重键哈希',
    digest             char(64)     not null comment '结算内容及证据组成的摘要',
    workspace_snapshot longtext     not null comment '首次提交的结算事实快照',
    result_snapshot    longtext     not null comment '该次结算首次提交的预留快照，用于幂等重放',
    evidence_kind      varchar(32)  not null comment '证据类型：UNKNOWN_COST；PROVIDER_BILL；PROVEN_NOT_DISPATCHED',
    evidence_ref       varchar(256) null comment '可信账单或未发送证据引用',
    primary key (reservation_key, settlement_key)
) engine = InnoDB comment '新 AI 预算结算事实表';

create table arte_ai_conversation_creation
(
    owner_key        char(64) not null comment '租户、工作空间、主体组成的归属哈希',
    command_key      char(64) not null comment '创建会话操作幂等键哈希',
    request_digest   char(64) not null comment '创建参数的规范化摘要，不含新分配 ID 或时间',
    conversation_key char(64) not null comment '首次创建的会话 ID 哈希',
    primary key (owner_key, command_key)
) engine = InnoDB comment '新 AI 会话创建幂等记录表';

create table arte_ai_context_snapshot
(
    id_key             char(64) not null comment '归属及上下文快照 ID 组成的哈希'
        primary key,
    owner_key          char(64) not null comment '租户、工作空间、主体组成的归属哈希',
    payload_digest     char(64) not null comment '实际存储 JSON 字节的 SHA-256',
    workspace_snapshot longtext not null comment 'schemaVersion=1 的不可变上下文快照'
) engine = InnoDB comment '新 AI 实际输入快照表';

create table arte_ai_result
(
    id_key             char(64)    not null comment '归属、调用、尝试及结果防重键组成的哈希，同时作为 ResultRef ID'
        primary key,
    owner_key          char(64)    not null comment '租户、工作空间、主体组成的归属哈希',
    invocation_key     char(64)    not null comment '结果所属调用 ID 哈希',
    attempt_key        char(64)    not null comment '结果所属尝试 ID 哈希',
    result_key         char(64)    not null comment '同一尝试内的结果防重键哈希',
    result_type        varchar(64) not null comment '受信结果类型别名，不使用 Java 类名',
    schema_version     int         not null comment '结果字节编码版本',
    partial            int         not null comment '是否部分结果：0-完整；1-部分或失败结果',
    payload_digest     char(64)    not null comment '实际存储 JSON 字节的 SHA-256',
    workspace_snapshot longtext    not null comment '不可变的专有结果类型信封',
    constraint uk_arte_ai_result_operation
        unique (owner_key, invocation_key, attempt_key, result_key)
) engine = InnoDB comment '新 AI 专有结果字节表';

-- 派发限流：并发 Permit 跟随 Outbox 租约，频率窗口使用数据库时钟；同数据库的所有实例共享。
create table arte_ai_dispatch_permit
(
    message_key char(64) not null comment '所属派发 Outbox 的消息哈希'
        primary key,
    token       bigint   not null comment '所属 Outbox 当前领取的 fencing token，用于续租及释放时防重',
    tenant_key  char(64) not null comment '租户 ID 哈希，跨工作空间及主体共享并发额度',
    user_key    char(64) not null comment '租户 ID 与主体 ID 组成的哈希，跨工作空间共享并发额度',
    model_key   char(64) not null comment '连接定义 ID 与远端模型标识组成的限流作用域哈希',
    lease_until bigint   not null comment '并发许可租约截止时间，UTC Unix 毫秒，与 Outbox 同事务续租'
) engine = InnoDB comment '新 AI 派发并发许可表';

-- 按租户统计尚未过期的并发许可。
create index idx_dispatch_tenant
    on arte_ai_dispatch_permit (tenant_key, lease_until);

-- 按租户及主体统计尚未过期的并发许可。
create index idx_dispatch_user
    on arte_ai_dispatch_permit (user_key, lease_until);

-- 按连接及模型统计尚未过期的并发许可。
create index idx_dispatch_model
    on arte_ai_dispatch_permit (model_key, lease_until);

-- 按租约截止时间回收过期并发许可，并统计全局有效许可。
create index idx_dispatch_expiry
    on arte_ai_dispatch_permit (lease_until);

create table arte_ai_dispatch_rate
(
    bucket_key char(64) not null comment '限流维度与作用域组成的频率桶哈希：global；tenant；user；model'
        primary key,
    starts_at  bigint   not null comment '当前固定频率窗口的起始时间，UTC Unix 毫秒，使用数据库时钟',
    requests   int      not null comment '当前固定窗口内已获派发许可的尝试数，限流拒绝不计数'
) engine = InnoDB comment '新 AI 派发请求频率窗口表';

-- 会话目录 V1：MySQL 8 / InnoDB；显式部署，不在启动时执行。
create table arte_ai_conversation_metadata
(
    id_key                char(64)                                               not null comment '会话 ID 哈希，与会话权威表的 id_key 一致' primary key,
    owner_key             char(64)                                               not null comment '租户、工作空间、主体组成的归属哈希',
    conversation_id       varchar(256) character set utf8mb4 collate utf8mb4_bin not null comment '会话原始业务 ID，使用二进制排序规则作为游标排序的次级键',
    title                 mediumtext                                             not null comment '当前会话标题，支持自动命名及人工修改',
    active                boolean                                                not null comment '会话是否活跃：0-否；1-是，仅活跃聊天会话进入列表',
    purpose               varchar(16)                                            not null default 'CHAT' comment '会话用途：CHAT 普通聊天，ARTICLE_IMAGE 文章独立生图',
    metadata_version      bigint                                                 not null comment '标题或置顶状态变更时递增的元数据版本，初始为 0，与会话执行版本独立',
    pinned                boolean                                                not null comment '是否置顶：0-否；1-是，同一归属最多置顶 7 个会话',
    title_manually_edited boolean                                                not null comment '是否保护标题免于自动改名：0-否；1-是，人工改名及旧会话初始化时置为 1',
    auto_title_resolved   boolean                                                not null comment '是否已结束首次用户消息自动命名：0-待处理；1-已结束，旧会话初始化时置为 1',
    preview_text          mediumtext                                             null comment '最近用户轮次的输入摘要，按 30 个扩展字素簇截断，超长追加省略号，无摘要时为 NULL',
    preview_sequence      bigint                                                 not null default 0 comment '当前预览对应的轮次序号，初始为 0，防止历史回填覆盖较新预览',
    user_message_count    bigint                                                 null comment '按消息身份去重后的用户消息数，空会话为 0，历史统计尚未完成时为 NULL',
    last_message_micros   bigint                                                 null comment '最近消息生成时间，UTC Unix 微秒，无消息或历史生成时间无法完整恢复时为 NULL',
    sort_micros           bigint                                                 not null comment '列表活动排序时间，UTC Unix 微秒，按降序读取，无可用消息时间时使用会话创建时间',
    created_micros        bigint                                                 not null comment '会话创建时间，UTC Unix 微秒',
    statistics_ready      boolean                                                not null comment '消息统计是否完整可用：0-待回填或历史数据不完整；1-完整可用',
    index idx_ai_conversation_list (owner_key, pinned, active, sort_micros desc, conversation_id desc)
) engine = InnoDB comment '新 AI 会话列表元数据及消息统计表';

create table arte_ai_conversation_metadata_command
(
    owner_key          char(64) not null comment '租户、工作空间、主体组成的归属哈希',
    command_key        char(64) not null comment '元数据修改命令幂等键哈希，改名与置顶操作共用同一归属下的键空间',
    request_digest     char(64) not null comment '会话 ID、预期元数据版本、操作类型及目标值组成的规范化请求摘要',
    workspace_snapshot longtext not null comment '首次提交的命令结果快照，包含结果码及可选成功回执，用于幂等重放',
    primary key (owner_key, command_key)
) engine = InnoDB comment '新 AI 会话元数据修改命令幂等回执表';

-- 只保存消息身份与时间，不存消息正文；用户按 messageId、助手按 invocation/attempt 去重。
create table arte_ai_conversation_message_fact
(
    conversation_key char(64)    not null comment '所属会话 ID 哈希',
    fact_key         char(64)    not null comment '消息角色及身份组成的去重哈希，用户按消息 ID、助手按调用 ID 与尝试 ID 去重',
    message_role     varchar(16) not null comment '消息角色：USER-用户；ASSISTANT-助手',
    generated_micros bigint      not null comment '消息生成时间，UTC Unix 微秒，用户取轮次创建时间，助手取首次可见文本事件时间',
    primary key (conversation_key, fact_key)
) engine = InnoDB comment '新 AI 会话消息身份及生成时间去重事实表';

-- AI TOOL S1-04：与 arte-ai-tool-catalog-migration.sql 的建表段保持一致。
create table arte_ai_tool_provider
(
    id_key             char(64) not null comment '固定类型、ID、版本的长度前缀 SHA-256' primary key,
    identity_key       char(64) not null comment '类型与稳定 ID 的 SHA-256，不受数据库文本大小写规则影响',
    version_key        char(64) not null comment '精确版本标签的 SHA-256，不表示新旧关系',
    payload_digest     char(64) not null comment '实际内部快照字节的 SHA-256，读取时重新验证',
    workspace_snapshot longtext not null comment '白名单 schemaVersion=1 的不可变内部快照，不是公共工作空间数据',
    created_micros     bigint   not null comment '首次登记时的 UTC Unix 微秒，重放不改写',
    constraint uk_tool_provider_version unique (identity_key, version_key)
) engine = InnoDB comment 'AI TOOL 提供者不可变固定版本表';

create table arte_ai_tool_schema
(
    id_key             char(64) not null comment '固定类型、ID、版本的长度前缀 SHA-256' primary key,
    identity_key       char(64) not null comment '类型与稳定 ID 的 SHA-256，不受数据库文本大小写规则影响',
    version_key        char(64) not null comment '精确版本标签的 SHA-256，不表示新旧关系',
    payload_digest     char(64) not null comment '实际内部快照字节的 SHA-256，读取时重新验证',
    workspace_snapshot longtext not null comment '白名单 schemaVersion=1 的不可变内部快照，不是公共工作空间数据',
    created_micros     bigint   not null comment '首次登记时的 UTC Unix 微秒，重放不改写',
    constraint uk_tool_schema_version unique (identity_key, version_key)
) engine = InnoDB comment 'AI TOOL Schema不可变固定版本表';

create table arte_ai_tool_definition
(
    id_key                   char(64) not null comment '固定类型、ID、版本的长度前缀 SHA-256' primary key,
    identity_key             char(64) not null comment '类型与稳定 ID 的 SHA-256，不受数据库文本大小写规则影响',
    version_key              char(64) not null comment '精确版本标签的 SHA-256，不表示新旧关系',
    provider_key             char(64) not null comment '固定提供者版本主键',
    input_schema_key         char(64) not null comment '固定输入 Schema 版本主键',
    output_schema_key        char(64) not null comment '固定输出 Schema 版本主键',
    configuration_schema_key char(64) not null comment '固定配置 Schema 版本主键',
    payload_digest           char(64) not null comment '实际内部快照字节的 SHA-256，读取时重新验证',
    workspace_snapshot       longtext not null comment '白名单 schemaVersion=1 的不可变内部快照，不是公共工作空间数据',
    created_micros           bigint   not null comment '首次登记时的 UTC Unix 微秒，重放不改写',
    constraint uk_tool_definition_version unique (identity_key, version_key),
    index ix_tool_definition_provider (provider_key, id_key),
    constraint fk_tool_definition_provider foreign key (provider_key) references arte_ai_tool_provider (id_key),
    constraint fk_tool_definition_input foreign key (input_schema_key) references arte_ai_tool_schema (id_key),
    constraint fk_tool_definition_output foreign key (output_schema_key) references arte_ai_tool_schema (id_key),
    constraint fk_tool_definition_config foreign key (configuration_schema_key) references arte_ai_tool_schema (id_key)
) engine = InnoDB comment 'AI TOOL 工具定义不可变固定版本表';

-- AI TOOL S1-06：与 arte-ai-tool-release-migration.sql 的建表段保持一致。
create table arte_ai_tool_release
(
    tool_key            char(64)    not null comment '固定工具引用的长度前缀 SHA-256，与不可变定义表同键' primary key,
    compatible_from_key char(64)    null comment '已发布兼容前驱固定工具键；首次发布冻结，不按标签排序',
    row_version         bigint      not null comment '治理乐观版本，从首次成功管理变更的 1 开始',
    state               varchar(16) not null comment 'PUBLISHED、DEPRECATED 或 DISABLED；无记录派生 DRAFT',
    payload_digest      char(64)    not null comment '实际白名单快照的 SHA-256，读取时核对',
    release_snapshot    longtext    not null comment 'tool-release v1 当前治理状态，首次发布材料及契约不可原地替换',
    updated_micros      bigint      not null comment '最近成功变更的 UTC Unix 微秒；重放和拒绝不推进',
    constraint uk_tool_release_successor unique (compatible_from_key),
    constraint fk_tool_release_definition foreign key (tool_key) references arte_ai_tool_definition (id_key),
    constraint fk_tool_release_predecessor foreign key (compatible_from_key) references arte_ai_tool_definition (id_key),
    constraint ck_tool_release_version check (row_version > 0),
    constraint ck_tool_release_state check (state in ('PUBLISHED', 'DEPRECATED', 'DISABLED'))
) engine = InnoDB comment 'AI TOOL 当前生命周期与固定发布契约表';

create table arte_ai_tool_release_command
(
    command_key      char(64)    not null comment '真实主体类别、主体及幂等键的长度前缀 SHA-256' primary key,
    actor_key        char(64)    not null comment '真实稳定主体类别与身份摘要，不使用用户名或执行归属',
    tool_key         char(64)    not null comment '请求的固定工具引用摘要；允许保存不存在工具的拒绝回执',
    request_digest   char(64)    not null comment '真实主体与完整命令语义摘要，不包含重算预检时间',
    outcome          varchar(32) not null comment '首次领域决定 APPLIED、NOT_FOUND、VERSION_CONFLICT 或 INVALID_STATE',
    action           varchar(16) not null comment 'PUBLISH、DEPRECATE、DISABLE 或 REENABLE',
    payload_digest   char(64)    not null comment '首次审计回执实际快照 SHA-256',
    receipt_snapshot longtext    not null comment 'tool-release-receipt v1：实际操作者、原因、审核证据及原始决定，不可变',
    recorded_micros  bigint      not null comment '首次决定的 UTC Unix 微秒，重放不改写',
    index ix_tool_release_history (tool_key, command_key)
) engine = InnoDB comment 'AI TOOL 管理命令防重与不可变变更审计回执表';

-- AI TOOL S1-07 增量：在 S1-04 目录及 S1-06 发布表之后显式部署。
-- 停写、备份并核对四张目标表不存在；不修改已有聊天绑定，不自动建绑或启用 TOOL。
-- 固定解析材料不是 Invocation 快照；受理／派发仍须在 S2 接线并复核当前授权。

create table arte_ai_tool_binding
(
    binding_key    char(64)     not null comment '服务端稳定绑定 ID 的长度前缀 SHA-256' primary key,
    owner_key      char(64)     not null comment '真实租户、工作空间、主体的长度前缀 SHA-256',
    tool_id        varchar(256) not null comment '不可更换的稳定工具身份；固定工具版本在修订表中',
    row_version    bigint       not null comment '当前不可变 rN 修订的乐观版本，从 1 开始',
    payload_digest char(64)     not null comment '当前绑定白名单快照 SHA-256',
    snapshot       longtext     not null comment 'tool-binding v1：owner、名称、启停、当前版本及创建更新时间',
    index ix_tool_binding_owner (owner_key, binding_key),
    constraint ck_tool_binding_version check (row_version > 0)
) engine = InnoDB comment 'AI TOOL 私有绑定稳定身份及当前修订指针';

create table arte_ai_tool_binding_revision
(
    artifact_key   char(64) not null comment 'binding/rN 固定修订引用摘要' primary key,
    binding_key    char(64) not null comment '稳定绑定身份摘要',
    revision_key   char(64) not null comment '与 artifact_key 相同的源修订键，读取时核对',
    tool_key       char(64) not null comment '固定工具基线引用摘要，不表示已解析的最新版本',
    payload_digest char(64) not null comment '不可变修订快照 SHA-256',
    snapshot       longtext not null comment 'tool-binding-revision v1：完整覆盖配置、选择规则、策略与 Secret 引用；不存凭据值',
    index ix_tool_binding_revision (binding_key, artifact_key),
    constraint fk_tool_binding_revision_owner foreign key (binding_key) references arte_ai_tool_binding (binding_key),
    constraint fk_tool_binding_revision_tool foreign key (tool_key) references arte_ai_tool_definition (id_key)
) engine = InnoDB comment 'AI TOOL 不可变完整绑定修订';

create table arte_ai_tool_binding_resolution
(
    artifact_key   char(64) not null comment 'binding/p1-内容摘要固定引用的长度前缀 SHA-256' primary key,
    binding_key    char(64) not null comment '稳定绑定身份摘要',
    revision_key   char(64) not null comment '产生本材料的不可变 binding/rN 修订键',
    tool_key       char(64) not null comment '本次解析的实际固定工具版本摘要',
    payload_digest char(64) not null comment '不可变解析材料白名单快照 SHA-256',
    snapshot       longtext not null comment 'tool-binding-resolution v1：实际工具、合并配置、配置摘要和约束，不含调用参数及运行身份',
    index ix_tool_binding_resolution (binding_key, artifact_key),
    constraint fk_tool_binding_resolution_owner foreign key (binding_key) references arte_ai_tool_binding (binding_key),
    constraint fk_tool_binding_resolution_revision foreign key (revision_key) references arte_ai_tool_binding_revision (artifact_key),
    constraint fk_tool_binding_resolution_tool foreign key (tool_key) references arte_ai_tool_definition (id_key)
) engine = InnoDB comment 'AI TOOL 内容寻址的固定解析材料';

create table arte_ai_tool_binding_command
(
    command_key    char(64) not null comment 'owner、实际主体类别及幂等键的长度前缀 SHA-256' primary key,
    owner_key      char(64) not null comment '可信个人归属摘要，读取时核对原始 owner',
    binding_key    char(64) not null comment '请求的稳定绑定身份摘要，允许记录不存在或越界拒绝',
    request_digest char(64) not null comment '完整原始命令语义摘要，集合先排序',
    payload_digest char(64) not null comment '原始审计回执白名单快照 SHA-256',
    snapshot       longtext not null comment 'tool-binding-receipt v1：原始命令、原因、实际操作者及成功或拒绝决定，不可变',
    index ix_tool_binding_history (owner_key, binding_key, command_key)
) engine = InnoDB comment 'AI TOOL 个人绑定管理防重与不可变审计回执';

-- AI TOOL S1-08：完整本地目录刷新命令与不可变审计；在 S1-04/06/07 后显式部署。
-- 停写、备份、确认目标表不存在；运行时不执行 DDL，不回填发布、不创建绑定。
create table arte_ai_tool_discovery_command
(
    command_key    char(64) not null comment '实际主体、类别与幂等键的长度前缀 SHA-256' primary key,
    request_digest char(64) not null comment '完整本地刷新意图、可信 Scope 与原因的语义摘要',
    payload_digest char(64) not null comment '原始白名单审计回执的字节摘要',
    snapshot       longtext not null comment 'tool-discovery-receipt v1；首次观察、原始决定、实际操作者和原因，不包含目录内容或秘密'
) engine = InnoDB comment 'AI TOOL 完整本地目录刷新管理防重与不可变审计';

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

-- AI TOOL S2-03：独立本地免费只读执行快照，与通用受理同事务提交。
create table arte_ai_tool_execution_snapshot
(
    invocation_key     char(64) not null comment '所属 Invocation ID 的长度前缀 SHA-256，一对一主键' primary key,
    owner_key          char(64) not null comment '租户、空间、主体的长度前缀 SHA-256',
    binding_key        char(64) not null comment '稳定绑定 ID 的长度前缀 SHA-256，重放不重新选择版本',
    idempotency_key    char(64) not null comment '业务幂等键的长度前缀 SHA-256',
    submission_digest  char(64) not null comment '原始参数及请求上限摘要，不含重新分配 ID、时刻或当前配置',
    request_digest     char(64) not null comment '固定实际版本、配置、Schema、策略和权限上限的执行摘要',
    payload_digest     char(64) not null comment '实际内部快照字节的 SHA-256，读取时重验',
    snapshot           longtext not null comment 'tool-execution-snapshot v1：独立本地免费只读执行材料，无运行资源或凭据值',
    accepted_at        bigint   not null default 0 comment 'S6-02 受理时刻 UTC Unix 毫秒；0 表示历史查询投影尚未回填',
    observation        text     null comment 'S6-02 v1 小型查询元数据，不含参数、配置、授权或输出；历史待回填为 null',
    observation_digest char(64) null comment '查询元数据原文 SHA-256；读取时重验',
    constraint uk_tool_admission_replay unique (owner_key, binding_key, idempotency_key),
    constraint fk_tool_admission_invocation foreign key (invocation_key) references arte_ai_invocation (id_key)
) engine = InnoDB comment 'AI TOOL 与通用受理同事务的不可变执行快照';

create index idx_tool_observation_time on arte_ai_tool_execution_snapshot (owner_key, accepted_at, invocation_key);
create index idx_tool_observation_binding on arte_ai_tool_execution_snapshot (owner_key, binding_key, accepted_at, invocation_key);

create index idx_arte_ai_outbox_class on arte_ai_outbox (kind, work_class, delivered, lease_until, queued_at);
create index idx_arte_ai_outbox_queue on arte_ai_outbox (kind, queue_pending, queue_deadline);
create index idx_arte_ai_outbox_reserved on arte_ai_outbox (kind, queue_reserved, message_key);

create table arte_ai_scheduling_permit
(
    message_key  char(64)    not null primary key comment '原 DISPATCH 消息身份',
    token        bigint      not null comment '原工作项领取 fencing token',
    work_class   varchar(32) not null comment '容量所属类别',
    space_key    char(64)    not null comment '受信空间身份哈希',
    provider_key char(64)    not null comment '固定提供者身份哈希',
    lease_until  bigint      not null comment '数据库时钟下租约截止毫秒'
) engine = InnoDB comment '新 AI 分类调度容量许可；不代替 Attempt 或模型限流';
create index idx_arte_ai_scheduling_class on arte_ai_scheduling_permit (work_class, lease_until);
create index idx_arte_ai_scheduling_space on arte_ai_scheduling_permit (space_key, lease_until);
create index idx_arte_ai_scheduling_provider on arte_ai_scheduling_permit (provider_key, lease_until);
create table arte_ai_dispatch_cursor
(
    work_class varchar(32) not null primary key comment '公平调度类别',
    last_space char(64)    not null comment '最近服务的空间哈希；跨实例轮转'
) engine = InnoDB comment '新 AI 分类调度的耐久空间游标';
create table arte_ai_dispatch_pool
(
    pool_key        varchar(32) not null primary key comment '同构执行池身份',
    policy_digest   char(64)    not null comment '调度配置固定摘要',
    manifest_digest varchar(64) not null comment '固定本地工具清单摘要；无工具池时为空'
) engine = InnoDB comment '新 AI 同构执行池契约；变更前须停写并排空许可';

create table arte_ai_queue_capacity
(
    counter_key  char(64) not null primary key comment '集群、类别、空间或主体队列预留维度哈希',
    reservations int      not null comment '当前逻辑队列预留数；与受理及释放同事务',
    constraint ck_arte_ai_queue_nonnegative check (reservations >= 0)
) engine = InnoDB comment '新 AI 耐久队列准入容量计数；不能用近似查询放行';

-- AI TOOL S3-01：先安装通用执行及 S2 受理表，停写、备份后显式执行一次。
-- 本脚本不开放审批 HTTP／写工具、不创建审批人；运行时不建表。
-- 所有共享库消费者升级到支持 WAITING_APPROVAL／tool-execution-snapshot v2 后才开放审批受理。
create table arte_ai_tool_approval
(
    invocation_key char(64)    not null comment '原 Invocation ID 哈希，一次调用一份审批' primary key,
    owner_key      char(64)    not null comment '原租户、空间、主体哈希，不因审批者改变',
    approval_key   char(64)    not null comment '稳定审批 ID 哈希',
    state          varchar(16) not null comment 'PENDING／APPROVED／REJECTED／EXPIRED／CANCELLED',
    version_no     bigint      not null comment '审批决定版本：初始 0，唯一决定后 1',
    expires_at     bigint      not null comment '固定审批截止 UTC epoch millis，不超过原 deadline 减执行余量',
    payload_digest char(64)    not null comment '实际审批内部快照字节 SHA-256',
    snapshot       longtext    not null comment 'tool-approval v1：固定摘要、模式、审批人及决定，无凭据值',
    constraint uk_tool_approval_id unique (approval_key),
    constraint fk_tool_approval_invocation foreign key (invocation_key) references arte_ai_invocation (id_key),
    index ix_tool_approval_expiry (state, expires_at, invocation_key)
) engine = InnoDB comment 'AI TOOL 审批事实，与等待／排队／完成共用物理事务';

-- S3-02：已有 S3-01 库停写备份后执行一次，再执行同目录 audience-backfill-mysql.sql。
-- 全新库使用全量 DDL；此处不开放审批、不授予角色、不在运行时自动执行。
create table arte_ai_tool_approval_audience
(
    actor_key      char(64) not null comment '可见参与者租户、空间、稳定主体的长度前缀 SHA-256',
    invocation_key char(64) not null comment '审批所属原 Invocation ID 哈希',
    pending        int      not null default 1 comment '待办定位投影；唯一决定与该标记清理同事务，读取仍核验审批权威状态',
    primary key (actor_key, invocation_key),
    index ix_tool_approval_actor_pending (actor_key, pending, invocation_key),
    index ix_tool_approval_audience_inv (invocation_key),
    constraint fk_tool_approval_audience_inv foreign key (invocation_key) references arte_ai_invocation (id_key)
) engine = InnoDB comment '审批参与者定位索引，不替代当前成员、操作或资源授权';

-- S3-04：以下三表用于自动业务结果核对；已有库使用独立增量，不重复执行完整基线。
-- 独立新表名，不复用参考项目旧 reconciliation 表；不在应用运行时建表，不授予核对或执行权限。
create table arte_ai_tool_outcome_check
(
    invocation_key char(64)     not null primary key comment '原逻辑调用哈希，一次 UNKNOWN 只登记一个核对工作项',
    invocation_id  varchar(256) not null comment '原 Invocation ID，不是新执行',
    owner_key      char(64)     not null comment '原租户、空间与主体哈希',
    attempt_id     varchar(256) not null comment '唯一原 Attempt 身份，不创建第二次执行',
    operation_key  varchar(256) not null comment '受信适配器派生的原领域或远端操作键',
    space_key      char(64)     not null comment '容量仲裁的原空间哈希',
    provider_key   char(64)     not null comment '容量仲裁的固定提供方哈希',
    state          varchar(32)  not null comment 'CHECKING／NEEDS_REVIEW／UNRESOLVABLE／RESOLVED',
    check_count    int          not null comment '已分配的逻辑查询次数，最多 6；重领不重置',
    version_no     bigint       not null comment '工作项版本，不同于 Invocation 或 Attempt 版本',
    worker_id      varchar(256) not null comment '当前系统核对 Worker；空串表示未领取',
    fence          bigint       not null comment '每次领取增加的核对 fencing',
    lease_until    bigint       not null comment '数据库 UTC epoch millis 租约截止，零为未领取',
    query_deadline bigint       not null comment '当前查询 UTC epoch millis 截止，重领不延长',
    next_check     bigint       not null comment '下一允许查询 UTC epoch millis；不受浏览器刷新重置',
    created_at     bigint       not null comment '首次 UNKNOWN 时间 UTC epoch millis',
    valid_until    bigint       not null comment '首次 UNKNOWN 加 30 分钟硬上限',
    last_code      varchar(96)  not null comment '安全结果码，不保存原始异常或业务参数',
    evidence_key   varchar(64)  not null comment '最终可信证据键，空串表示未确认',
    index ix_tool_outcome_due (state, next_check, invocation_key),
    constraint fk_tool_outcome_inv foreign key (invocation_key) references arte_ai_invocation (id_key),
    constraint ck_tool_outcome_count check (check_count >= 0 and check_count <= 6)
) engine = InnoDB comment '独立可靠业务核对工作项；无 execute 权限';

create table arte_ai_tool_outcome_evidence
(
    invocation_key  char(64)     not null,
    evidence_key    char(64)     not null,
    check_no        int          not null,
    decision        varchar(32)  not null,
    evidence_ref    varchar(256) not null comment '受信领域回执或查询证据引用，不是用户自报成功',
    evidence_digest char(64)     not null,
    result_digest   char(64)     not null,
    recorded_at     bigint       not null,
    primary key (invocation_key, evidence_key),
    constraint fk_tool_outcome_evidence foreign key (invocation_key) references arte_ai_tool_outcome_check (invocation_key)
) engine = InnoDB comment '核对证据审计，与原调用终态及事件同事务';

create table arte_ai_tool_outcome_scan
(
    scan_key  varchar(16) not null primary key,
    after_key varchar(64) not null comment '一次历史回填的主键游标，不重扫全库',
    completed boolean     not null comment '扫描完毕后仅靠 UNKNOWN 原子登记接收新任务'
) engine = InnoDB comment '启用时每轮最多扫描 32 条历史调用，游标与任务同事务';

-- S3-05：已有 S3-04 库停写、备份后显式执行；全新基线已包含，不重复执行。
-- 不修改业务／费用事实，不授予角色，不复用旧项目核对表。
create index ix_tool_outcome_scope on arte_ai_tool_outcome_check (space_key, invocation_key);

create table arte_ai_tool_outcome_review
(
    invocation_key char(64)      not null primary key,
    assignee_id    varchar(256)  not null comment '当前认领的稳定主体；空串为当前空间核对责任池',
    assigned_at    bigint        not null,
    next_step      varchar(1000) not null,
    due_at         bigint        not null comment '责任方处理截止 UTC epoch millis',
    alerted_at     bigint        not null comment '最近后台告警，避免每轮重复通知',
    index ix_tool_review_due (due_at, invocation_key),
    constraint fk_tool_review_case foreign key (invocation_key) references arte_ai_tool_outcome_check (invocation_key)
) engine = InnoDB comment '人工责任方及下一步；原 Case 版本统一仲裁';

create table arte_ai_tool_outcome_review_command
(
    command_key        char(64)      not null primary key,
    invocation_key     char(64)      not null,
    actor_id           varchar(256)  not null,
    request_digest     char(64)      not null,
    action             varchar(32)   not null,
    outcome            varchar(32)   not null,
    case_version       bigint        not null,
    invocation_version bigint        not null,
    case_state         varchar(32)   not null,
    invocation_state   varchar(32)   not null,
    attempt_id         varchar(256)  not null,
    operation_key      varchar(256)  not null,
    source             varchar(32)   not null,
    decision           varchar(32)   not null,
    evidence_ref       varchar(256)  not null,
    evidence_digest    varchar(64)   not null,
    note               varchar(2100) not null comment '人工核验记录及决定原因；不得录入凭据',
    next_step          varchar(1000) not null,
    recorded_at        bigint        not null,
    index ix_tool_review_history (invocation_key, recorded_at, command_key),
    constraint fk_tool_review_command foreign key (invocation_key) references arte_ai_tool_outcome_check (invocation_key)
) engine = InnoDB comment '核对命令防重与不可变人工证据审计，同键异义拒绝';

-- S4-02：已有 S3 库停写、备份后显式执行；新装完整基线已包含，不重复执行。
-- 独立 Run 推进基础，不改 Invocation、Turn、账本和现有 Outbox，不自动启动 Worker。
create table arte_ai_tool_chat_run
(
    run_key           char(64) not null primary key,
    owner_key         char(64) not null comment '租户／空间／主体的统一长度前缀摘要',
    idempotency_key   char(64) not null,
    submission_digest char(64) not null,
    input_digest      char(64) not null,
    input_snapshot    longtext not null comment '固定用户输入、模型、工具集合及权限上限，不含运行对象或 Secret 值',
    state_digest      char(64) not null,
    state_snapshot    longtext not null comment '权威检查点和累计计划数；子操作计划不表示实际执行',
    version           bigint   not null,
    deadline          bigint   not null comment 'Run 原总期限，UTC epoch millis；恢复不能延长',
    unique key uk_tool_chat_admission (owner_key, idempotency_key)
) engine = InnoDB comment '工具聊天根执行；不冒充通用 Invocation';

create table arte_ai_tool_chat_run_work
(
    run_key        char(64)     not null primary key,
    available_at   bigint       not null comment '下一次唤醒；park 最迟在原总期限醒来',
    enabled        boolean      not null,
    worker_id      varchar(256) not null,
    lease_until    bigint       not null,
    fence          bigint       not null comment '每次领取递增；过期及旧 token 不能写检查点',
    signal_version bigint       not null comment '持租期间收到的唤醒不能被稍后的 park 覆盖',
    index ix_tool_chat_work_due (enabled, available_at, lease_until, run_key),
    constraint fk_tool_chat_work_run foreign key (run_key) references arte_ai_tool_chat_run (run_key)
) engine = InnoDB comment 'Run 独立耐久唤醒与租约，不派发模型或业务工具';

create table arte_ai_tool_chat_run_step
(
    child_key      char(64) not null primary key comment '逻辑子执行 ID 的统一摘要，稳定且全局唯一',
    run_key        char(64) not null,
    payload_digest char(64) not null,
    snapshot       longtext not null comment 'round／kind／modelCallId 到子执行及领域操作键的不可变映射',
    index ix_tool_chat_steps (run_key, child_key),
    constraint fk_tool_chat_step_run foreign key (run_key) references arte_ai_tool_chat_run (run_key)
) engine = InnoDB comment '固定逻辑步骤及输入；实际子 Invocation 由后续受理幂等创建';

create table arte_ai_tool_chat_run_command
(
    run_key        char(64) not null,
    command_key    char(64) not null,
    request_digest char(64) not null,
    payload_digest char(64) not null,
    snapshot       longtext not null comment '同键同义返回原回执，跨租约重放不重复推进',
    primary key (run_key, command_key),
    constraint fk_tool_chat_command_run foreign key (run_key) references arte_ai_tool_chat_run (run_key)
) engine = InnoDB comment '推进命令防重，与检查点、步骤和工作项同事务提交';
-- S4-03：已有 S4-02 库停写、备份后显式执行；新装完整基线已包含，不重复执行。
-- 会话轮次快照以 schemaVersion=2 写入，保存由会话历史读取的类型化候选。
alter table arte_ai_conversation
    add column active_kind varchar(32) not null default 'INVOCATION' comment '活动根类型；active_invocation 为该类型根 ID 的摘要';

create table arte_ai_tool_chat_link
(
    run_key              char(64)     not null primary key,
    conversation_id      varchar(256) not null,
    turn_id              varchar(256) not null,
    conversation_version bigint       not null,
    request_digest       char(64)     not null comment '原 Turn 及提交版本摘要，防跨会话幂等串用',
    final_invocation_id  varchar(256) null comment '最终完整模型回答的真实子 Invocation；工具中间结果不能写入',
    index ix_tool_chat_link_turn (conversation_id, turn_id),
    constraint fk_tool_chat_link_run foreign key (run_key) references arte_ai_tool_chat_run (run_key)
) engine = InnoDB comment 'Run 聊天归属及最终回答来源；与会话占用、Turn 同事务';

create table arte_ai_tool_chat_run_event
(
    run_key     char(64) not null,
    sequence_no bigint   not null comment '独立 Run 游标，从 1 开始；不与子 Invocation 序号合并',
    snapshot    longtext not null comment '状态与检查点通知，不含正文、工具参数、密钥',
    primary key (run_key, sequence_no),
    constraint fk_tool_chat_event_run foreign key (run_key) references arte_ai_tool_chat_run (run_key)
) engine = InnoDB comment 'Run 事务事件；RUN_EVENT Outbox 至少一次提示，可按游标补读';
-- S4-04：已有 S4-03 库停写、备份后显式执行；新装完整基线已包含，不重复执行。
-- 不为旧 Run 猜测额度／账户；旧无预算快照可读取，但不得派发新的 Run 子调用。
create table arte_ai_tool_chat_budget
(
    run_key  char(64) not null comment '根 Run ID 的长度前缀 SHA-256 摘要，关联所属 Run',
    currency char(3)  not null comment 'ISO 4217 三字母币种代码；各币种独立限额，按币种顺序锁定',
    version  bigint   not null comment '本币种预算版本，从 0 开始用于条件更新；独立于 Run 检查点版本',
    digest   char(64) not null comment 'snapshot 编码内容的 SHA-256 摘要，用于读取时校验完整性',
    snapshot longtext not null comment '预算快照：限额 L、已确认费用 C、未收敛预留 H 和超额阻断标志；金额按 Money 精确保存',
    primary key (run_key, currency),
    constraint fk_tool_chat_budget_run foreign key (run_key) references arte_ai_tool_chat_run (run_key)
) engine = InnoDB comment 'Run 附加费用上限，与现有账户账本同事务占用和结算';

create table arte_ai_tool_chat_budget_allocation
(
    run_key         char(64)    not null comment '所属根 Run ID 的长度前缀 SHA-256 摘要',
    invocation_key  char(64)    not null comment '收费子 Invocation ID 的长度前缀 SHA-256 摘要',
    attempt_key     char(64)    not null comment '收费 Attempt ID 的长度前缀 SHA-256 摘要，全局唯一',
    attempt_number  int         not null comment '子 Invocation 内的尝试序号，从 1 开始；重试独立占用额度',
    charge_kind     varchar(16) not null comment '费用类别；MODEL 模型调用或 TOOL 按次收费工具',
    reservation_key char(64)    not null comment '账户 Reservation ID 的长度前缀 SHA-256 摘要，与本分配记录一一对应',
    digest          char(64)    not null comment 'snapshot 编码内容的 SHA-256 摘要，用于读取时校验完整性',
    snapshot        longtext    not null comment '分配快照：固定报价、费率、账户引用、预留身份、费用状态、实际费用及版本；未知费用保留报价预留',
    primary key (run_key, invocation_key, attempt_number, charge_kind),
    unique key uk_tool_chat_allocation_attempt (attempt_key),
    unique key uk_tool_chat_allocation_reservation (reservation_key),
    constraint fk_tool_chat_allocation_run foreign key (run_key) references arte_ai_tool_chat_run (run_key)
) engine = InnoDB comment '收费 Attempt 唯一 Run 预留事实；未知费用不因到期或取消释放';

-- S5-02：已有环境在升级消费者后、启用收费工具前执行一次；不修改既有账户或历史费用。
create table arte_ai_tool_bill
(
    attempt_key     char(64) not null primary key comment '收费 Attempt 摘要，一次尝试仅一份不可变费用事实',
    invocation_key  char(64) not null comment '所属 Invocation 摘要',
    owner_key       char(64) not null comment '主体和空间归属摘要',
    payload_digest  char(64) not null comment '费用快照 SHA-256 摘要',
    charge_snapshot longtext not null comment '可信账单或未进入适配器的零费用证据；不含密钥及原始响应',
    constraint fk_tool_bill_attempt foreign key (attempt_key) references arte_ai_attempt (id_key),
    constraint fk_tool_bill_invocation foreign key (invocation_key) references arte_ai_invocation (id_key)
) engine = InnoDB comment '工具独立费用证据，业务结果保存失败时仍可恢复结算';
create table arte_ai_tool_price_guard
(
    rate_key     char(64)     not null primary key comment '固定工具费率引用摘要，跨账户及 Run 共享',
    blocked      boolean      not null default false comment '真实费用超过报价后锁存，禁止该费率新派发',
    evidence_ref varchar(256) null comment '触发阻断的可信费用证据引用'
) engine = InnoDB comment '工具报价上界失效阻断，不自动复位';

-- AC12 公共聊天命令。已有库使用 arte-ai-chat-command-migration.sql。
create table if not exists arte_ai_chat_defaults
(
    conversation_key
    char(64) character set ascii collate ascii_bin not null comment '会话 ID 的摘要'
    primary key,
    payload longtext                                       not null comment '会话默认配置快照，包含配置版本、默认助手及工具'
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天会话默认配置表';

create table if not exists arte_ai_chat_defaults_receipt
(
    command_key
    char(64) character set ascii collate ascii_bin not null comment '会话默认配置修改命令的幂等键摘要'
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
    conversation_key
    char(64) character set ascii collate ascii_bin not null comment '会话 ID 的摘要'
    primary key,
    version_no bigint                                         not null comment '确认范围版本，保存或撤回时递增',
    payload    longtext                                       null comment '已授权沿用的确认范围快照，撤回后为空'
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天会话可沿用的确认范围表';

create table if not exists arte_ai_chat_confirmation
(
    ticket_key
    char(64) character set ascii collate ascii_bin not null comment '发送预检确认票据 ID 的摘要'
    primary key,
    expires_ms bigint                                         not null comment '票据到期时间（UTC Unix 毫秒）',
    claimed_by char(64) character set ascii collate ascii_bin null comment '已使用该票据的发送命令键摘要，未使用时为空',
    payload    longtext                                       not null comment '票据快照，包含归属、预检计划及当时的确认范围版本',
    key idx_ai_chat_confirmation_expiry
(
    expires_ms
)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天发送预检确认票据表';

create table if not exists arte_ai_chat_command
(
    command_key
    char(64) character set ascii collate ascii_bin not null comment '发送命令的原幂等键摘要'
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
    unique key uk_ai_chat_command_active
(
    active_key
),
    unique key uk_ai_chat_command_execution
(
    execution_key
),
    key idx_ai_chat_command_expiry
(
    state,
    expires_ms,
    command_key
),
    key idx_ai_chat_command_recent
(
    conversation_key,
    registered_ms,
    command_key
)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天发送命令及受理回执表';

-- 思考展示快照独立提交，写入时复核权威调用、执行尝试和租约。
create table arte_ai_thinking_snapshot
(
    invocation_key     char(64) not null comment '逻辑调用 ID 哈希',
    attempt_key        char(64) not null comment '执行尝试 ID 哈希',
    owner_key          char(64) not null comment '租户、工作空间、主体组成的归属哈希',
    version_no         bigint   not null comment '展示快照版本，用于防止迟到写入覆盖',
    workspace_snapshot longtext not null comment '有界思考展示快照，不含供应商续传材料',
    primary key (invocation_key, attempt_key)
) engine = InnoDB comment '思考内容独立展示快照表';

create table arte_ai_provider_continuation
(
    material_key   char(64)      not null primary key comment '内部续传材料固定引用',
    owner_key      char(64)      not null comment '租户、空间及执行主体归属哈希',
    run_key        char(64)      not null comment '来源工具 Run ID 哈希',
    invocation_key char(64)      not null comment '来源模型调用 ID 哈希',
    attempt_key    char(64)      not null comment '来源模型执行 Attempt ID 哈希',
    round_index    int           not null comment '来源模型轮次，从 0 开始',
    expires_at     bigint        not null comment '原 Run 截止时间，UTC 毫秒',
    message_digest char(64)      not null comment '与原助手消息配对的摘要',
    key_id         varchar(64)   not null comment 'SM4-GCM 密钥版本标识',
    nonce          varbinary(12) not null comment 'SM4-GCM 随机 nonce',
    ciphertext     mediumblob    not null comment '原始供应商续传材料密文及认证标签',
    index ix_ai_provider_continuation_expiry (expires_at, material_key),
    index ix_ai_provider_continuation_run (run_key, round_index)
) engine = InnoDB comment '供应商原始续传材料，仅供同一受信工具 Run';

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

-- 与原任务同一事务保存本地下载状态，不复制供应商任务或签名链接。
create table if not exists arte_ai_media_delivery
(
    invocation_key char(64) not null primary key comment '唯一原调用哈希',
    provider_id varchar(64) not null comment '下载协议供应商',
    delivery_state varchar(32) not null comment 'WAITING_POLICY 等待下载放行，RETRYING 重试下载，WAITING_QUERY_AUTHORIZATION 等待查询授权，WAITING_QUERY_CREDENTIAL 等待凭据，RETRYING_QUERY 重试查询',
    origin varchar(255) null comment '被拦截的规范 HTTPS 来源，不含路径及查询参数',
    policy_version bigint null comment '拦截时下载策略版本',
    index idx_delivery_wait (provider_id, delivery_state, origin),
    foreign key (invocation_key) references arte_ai_media_remote_task(invocation_key) on delete cascade
) engine=InnoDB comment '生图结果下载恢复，截止和计费证据沿用原任务';
