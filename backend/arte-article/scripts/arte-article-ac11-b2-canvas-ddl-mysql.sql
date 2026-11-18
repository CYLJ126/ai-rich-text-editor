-- AC11 第二批：白板沿用固定版本表，附件引用类型增加画布草稿和画布版本。
-- 在 AC3 与 AC11 基础表安装后执行。本脚本同时安装画布 AI 的资料、线程、轮次、候选和采纳表。
alter table arte_article_canvas
    modify canvas_type varchar(16) not null comment '画布类型：drawio 流程图、mindmap 思维导图、whiteboard 手绘白板';

alter table arte_article_attachment_link
    modify reference_kind varchar(16) not null comment '引用类型：REVISION 正式正文、DRAFT 私有草稿、COVER 封面、CANVAS_DRAFT 画布草稿、CANVAS_VERSION 画布版本',
    modify node_id varchar(64) character set ascii collate ascii_bin not null comment '正文节点 ID、封面标识或白板 fileId';

create table if not exists arte_article_canvas_ai_material
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '标识'
    primary key,
    tenant_id    varchar(256)                                      not null comment '实际租户',
    workspace_id varchar(256)                                      not null comment '实际工作空间',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '来源文章',
    subject_id   varchar(256)                                      not null comment '所属稳定主体',
    owner_key    char(64) character set ascii collate ascii_bin    not null comment '主体标识摘要，仅用于索引',
    body_json    longtext                                          not null comment '已校验的固定契约记录',
    prepare_id   varchar(64) character set ascii collate ascii_bin null comment '平台准备标识',
    expires_at   datetime(6)                                       not null comment '准备有效期',
    created_at   datetime(6)                                       not null comment '登记时间',
    constraint article_canvas_ai_material_scope_uk unique (tenant_id, workspace_id, article_id, owner_key, id),
    constraint article_canvas_ai_material_article_fk foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id),
    constraint article_canvas_ai_material_prepare_uk unique (prepare_id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '本人画布 AI 不可变资料及准备快照';

create table if not exists arte_article_canvas_ai_thread
(
    id             varchar(64) character set ascii collate ascii_bin not null comment '标识'
    primary key,
    tenant_id      varchar(256)                                      not null comment '实际租户',
    workspace_id   varchar(256)                                      not null comment '实际工作空间',
    article_id     varchar(64) character set ascii collate ascii_bin not null comment '来源文章',
    subject_id     varchar(256)                                      not null comment '所属稳定主体',
    owner_key      char(64) character set ascii collate ascii_bin    not null comment '主体标识摘要，仅用于索引',
    body_json      longtext                                          not null comment '已校验的固定契约记录',
    branch_id      varchar(64) character set ascii collate ascii_bin not null comment '文章正式或私有分支',
    version        bigint                                            not null comment '线程 CAS 版本',
    active_turn_id varchar(64) character set ascii collate ascii_bin null comment '进行中轮次',
    updated_at     datetime(6)                                       not null comment '最近更新时间',
    constraint article_canvas_ai_thread_scope_uk unique (tenant_id, workspace_id, article_id, owner_key, id),
    index article_canvas_ai_thread_page_idx (tenant_id, workspace_id, article_id, owner_key, branch_id, updated_at, id),
    constraint article_canvas_ai_thread_article_fk foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '本人画布 AI 多轮线程';

create table if not exists arte_article_canvas_ai_turn
(
    id              varchar(64) character set ascii collate ascii_bin not null comment '标识'
    primary key,
    tenant_id       varchar(256)                                      not null comment '实际租户',
    workspace_id    varchar(256)                                      not null comment '实际工作空间',
    article_id      varchar(64) character set ascii collate ascii_bin not null comment '来源文章',
    subject_id      varchar(256)                                      not null comment '所属稳定主体',
    owner_key       char(64) character set ascii collate ascii_bin    not null comment '主体标识摘要，仅用于索引',
    body_json       longtext                                          not null comment '已校验的固定契约记录',
    thread_id       varchar(64) character set ascii collate ascii_bin not null comment '所属线程',
    material_id     varchar(64) character set ascii collate ascii_bin not null comment '固定资料',
    operation_key   varchar(64) character set ascii collate ascii_bin not null comment '提交原幂等键',
    request_digest  char(64) character set ascii collate ascii_bin    not null comment '原请求摘要',
    execution_state varchar(32)                                       not null comment '平台执行状态映射',
    candidate_state varchar(32)                                       not null comment '候选校验状态',
    created_at      datetime(6)                                       not null comment '受理时间',
    lease_until     datetime(6)                                       null comment '后台推进租约',
    fencing         bigint default 0                                  not null comment '后台推进栅栏',
    next_attempt_at datetime(6)                                       null comment '下次核对时间',
    constraint article_canvas_ai_turn_scope_uk unique (tenant_id, workspace_id, article_id, owner_key, id),
    constraint article_canvas_ai_turn_article_fk foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id),
    constraint article_canvas_ai_turn_thread_id_fk foreign key (tenant_id, workspace_id, article_id, owner_key, thread_id)
    references arte_article_canvas_ai_thread (tenant_id, workspace_id, article_id, owner_key, id),
    constraint article_canvas_ai_turn_material_id_fk foreign key (tenant_id, workspace_id, article_id, owner_key, material_id)
    references arte_article_canvas_ai_material (tenant_id, workspace_id, article_id, owner_key, id),
    constraint article_canvas_ai_turn_operation_uk unique (tenant_id, workspace_id, owner_key, operation_key),
    constraint article_canvas_ai_turn_material_uk unique (material_id),
    index article_canvas_ai_turn_pending_idx (execution_state, next_attempt_at, lease_until, created_at),
    index article_canvas_ai_turn_page_idx (thread_id, created_at, id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '画布 AI 轮次、原键与执行恢复';

create table if not exists arte_article_canvas_ai_candidate
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '标识'
    primary key,
    tenant_id    varchar(256)                                      not null comment '实际租户',
    workspace_id varchar(256)                                      not null comment '实际工作空间',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '来源文章',
    subject_id   varchar(256)                                      not null comment '所属稳定主体',
    owner_key    char(64) character set ascii collate ascii_bin    not null comment '主体标识摘要，仅用于索引',
    body_json    longtext                                          not null comment '已校验的固定契约记录',
    turn_id      varchar(64) character set ascii collate ascii_bin not null comment '来源轮次',
    expires_at   datetime(6)                                       not null comment '候选有效期',
    constraint article_canvas_ai_candidate_scope_uk unique (tenant_id, workspace_id, article_id, owner_key, id),
    constraint article_canvas_ai_candidate_article_fk foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id),
    constraint article_canvas_ai_candidate_turn_id_fk foreign key (tenant_id, workspace_id, article_id, owner_key, turn_id)
    references arte_article_canvas_ai_turn (tenant_id, workspace_id, article_id, owner_key, id),
    constraint article_canvas_ai_candidate_turn_uk unique (turn_id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '每轮唯一的不可变候选';

create table if not exists arte_article_canvas_ai_adoption
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '标识'
    primary key,
    tenant_id    varchar(256)                                      not null comment '实际租户',
    workspace_id varchar(256)                                      not null comment '实际工作空间',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '来源文章',
    subject_id   varchar(256)                                      not null comment '所属稳定主体',
    owner_key    char(64) character set ascii collate ascii_bin    not null comment '主体标识摘要，仅用于索引',
    body_json    longtext                                          not null comment '已校验的固定契约记录',
    candidate_id varchar(64) character set ascii collate ascii_bin not null comment '已采纳候选',
    constraint article_canvas_ai_adoption_scope_uk unique (tenant_id, workspace_id, article_id, owner_key, id),
    constraint article_canvas_ai_adoption_article_fk foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id),
    constraint article_canvas_ai_adoption_candidate_id_fk foreign key (tenant_id, workspace_id, article_id, owner_key, candidate_id)
    references arte_article_canvas_ai_candidate (tenant_id, workspace_id, article_id, owner_key, id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '画布 AI 草稿采纳及安全撤销记录';
