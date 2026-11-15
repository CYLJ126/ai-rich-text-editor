create table if not exists arte_article_ai_conversation
(
    id              char(64) character set ascii collate ascii_bin    not null comment '主体、空间和会话 ID 的摘要'
        primary key,
    tenant_id       varchar(256)                                      not null comment '文章所属租户 ID',
    workspace_id    varchar(256)                                      not null comment '文章所属空间 ID',
    subject_id      varchar(256)                                      not null comment '会话所属稳定主体 ID',
    article_id      varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    conversation_id varchar(64) character set ascii collate ascii_bin not null comment 'ainew 会话 ID',
    created_at      datetime(6)                                       not null comment '关联建立时间（UTC）',
    constraint fk_article_ai_conversation_article
        foreign key (tenant_id, workspace_id, article_id)
            references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章与本人 ainew 会话的关联';

create index idx_article_ai_conversation_recent
    on arte_article_ai_conversation (article_id, created_at);

create table if not exists arte_article_ai_operation
(
    id             char(64) character set ascii collate ascii_bin    not null comment '主体、执行空间和原操作键的摘要'
        primary key,
    tenant_id      varchar(256)                                      not null comment '文章所属租户 ID',
    workspace_id   varchar(256)                                      not null comment '文章所属空间 ID',
    subject_id     varchar(256)                                      not null comment '发起者稳定主体 ID',
    article_id     varchar(64) character set ascii collate ascii_bin not null comment '目标文章 ID',
    operation_key  varchar(256)                                      not null comment '原操作键',
    request_digest char(64) character set ascii collate ascii_bin    not null comment '文章场景请求摘要',
    plan_json      longtext                                          not null comment '固定任务、来源、模型、期限和 AI 受理摘要',
    invocation_id  varchar(64) character set ascii collate ascii_bin null     comment '原键查询确认的 ainew 调用 ID',
    accepted_at    datetime(6)                                       null     comment 'AI 权威受理时间（UTC）',
    created_at     datetime(6)                                       not null comment '登记时间（UTC）',
    constraint fk_article_ai_operation_article
        foreign key (tenant_id, workspace_id, article_id)
            references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章 AI 场景计划和受理关联';

create index idx_article_ai_operation_recent
    on arte_article_ai_operation (article_id, created_at);

create table if not exists arte_article_section_summary
(
    article_id     varchar(64) character set ascii collate ascii_bin not null comment '文章 ID',
    tenant_id      varchar(256)                                      not null comment '文章所属租户 ID',
    workspace_id   varchar(256)                                      not null comment '文章所属空间 ID',
    heading_id     varchar(64) character set ascii collate ascii_bin not null comment '章节标题稳定节点 ID',
    revision_no    bigint                                            not null comment '摘要对应的正式修订',
    section_digest char(64) character set ascii collate ascii_bin    not null comment '所绑定的规范章节摘要',
    summary        text                                              not null comment '用户确认的章节摘要',
    updated_at     datetime(6)                                       not null comment '最后确认时间（UTC）',
    primary key (article_id, heading_id, revision_no),
    constraint fk_article_section_summary_revision
        foreign key (tenant_id, workspace_id, article_id, revision_no)
            references arte_article_revision (tenant_id, workspace_id, article_id, revision_no)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '关联固定正式修订与章节节点的摘要';

-- AC12 公共聊天提案。已有库使用 arte-article-ac12-chat-proposal-migration.sql。
create table if not exists arte_article_chat_proposal
(
    id
    char
(
    64
) character set ascii collate ascii_bin not null comment '主体、空间、文章与提案 ID 的摘要'
    primary key,
    expires_ms bigint not null comment '提案到期时间（UTC Unix 毫秒）',
    payload longtext not null comment '提案快照，包含固定结果证据、采纳目标、版本及选区',
    key idx_article_chat_proposal_expiry
(
    expires_ms,
    id
)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天结果的文章采纳提案表';
