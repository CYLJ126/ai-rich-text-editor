create table if not exists arte_article_template
(
    id           varchar(64) character set ascii collate ascii_bin              not null comment '模板 ID'
        primary key,
    tenant_id    varchar(256)                                                   not null comment '实际租户',
    workspace_id varchar(256)                                                   not null comment '实际工作空间',
    article_id   varchar(64) character set ascii collate ascii_bin              not null comment '模板来源文章',
    revision_no  bigint                                                         not null comment '固定来源修订号',
    name         varchar(120)                                                   not null comment '模板名称',
    active       boolean                                           default true not null comment '是否可用于新建文章',
    version      bigint                                            default 0    not null comment '模板管理版本',
    created_at   datetime(6)                                                    not null comment '登记时间',
    index arte_article_template_scope_idx (tenant_id, workspace_id, id),
    constraint arte_article_template_revision_fk
        foreign key (tenant_id, workspace_id, article_id, revision_no)
            references arte_article_revision (tenant_id, workspace_id, article_id, revision_no)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '固定正文版本的写作模板';

create table if not exists arte_article_reference
(
    id               varchar(64) character set ascii collate ascii_bin not null comment '引用 ID'
        primary key,
    tenant_id        varchar(256)                                      not null comment '实际租户',
    workspace_id     varchar(256)                                      not null comment '实际工作空间',
    article_id       varchar(64) character set ascii collate ascii_bin not null comment '引用发起文章',
    article_revision bigint                                            not null comment '引用发起修订号',
    article_node     varchar(64) character set ascii collate ascii_bin null     comment '发起节点 ID',
    source_id        varchar(64) character set ascii collate ascii_bin not null comment '被引用文章',
    source_revision  bigint                                            not null comment '被引用固定修订号',
    source_node      varchar(64) character set ascii collate ascii_bin null     comment '被引用节点 ID',
    created_at       datetime(6)                                       not null comment '登记时间',
    index arte_article_reference_origin_idx (article_id, id),
    index arte_article_reference_source_idx (source_id, id),
    constraint arte_article_reference_origin_fk
        foreign key (tenant_id, workspace_id, article_id, article_revision)
            references arte_article_revision (tenant_id, workspace_id, article_id, revision_no),
    constraint arte_article_reference_source_fk
        foreign key (tenant_id, workspace_id, source_id, source_revision)
            references arte_article_revision (tenant_id, workspace_id, article_id, revision_no)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '仅引用关系，不保存源文摘录';

create table if not exists arte_article_copy_decision
(
    article_id    varchar(64) character set ascii collate ascii_bin not null comment '新文章 ID'
        primary key,
    template_id   varchar(64) character set ascii collate ascii_bin null     comment '使用的模板 ID（若有）',
    source_id     varchar(64) character set ascii collate ascii_bin not null comment '源文章 ID',
    revision_no   bigint                                            not null comment '固定来源修订号',
    source_digest char(64) character set ascii collate ascii_bin    not null comment '来源内容摘要',
    decision      varchar(24)                                       not null comment '传播决定，COPY_APPROVED',
    audience      varchar(24)                                       not null comment '创建时批准的目标受众',
    approved_by   varchar(256)                                      not null comment '执行传播授权的主体',
    approved_at   datetime(6)                                       not null comment '确认时间',
    constraint arte_article_copy_article_fk
        foreign key (article_id)
            references arte_article_document (id),
    constraint arte_article_copy_template_fk
        foreign key (template_id)
            references arte_article_template (id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章复制的固定来源及传播决定';

create table if not exists arte_article_review
(
    id           varchar(64) character set ascii collate ascii_bin           not null comment '审阅 ID'
        primary key,
    tenant_id    varchar(256)                                                not null comment '实际租户',
    workspace_id varchar(256)                                                not null comment '实际工作空间',
    article_id   varchar(64) character set ascii collate ascii_bin           not null comment '审阅文章',
    revision_no  bigint                                                      not null comment '审阅固定修订号',
    requester    varchar(256)                                                not null comment '发起主体',
    reviewer     varchar(256)                                                not null comment '当前审阅主体',
    instruction  varchar(1000)                                               not null comment '审阅要求',
    state        varchar(24)                                                 not null comment '审阅状态',
    version      bigint                                            default 0 not null comment '审阅命令版本',
    updated_at   datetime(6)                                                 not null comment '最近更新时间',
    index arte_article_review_article_idx (article_id, updated_at, id),
    index arte_article_review_approval_idx (article_id, revision_no, state),
    constraint arte_article_review_revision_fk
        foreign key (tenant_id, workspace_id, article_id, revision_no)
            references arte_article_revision (tenant_id, workspace_id, article_id, revision_no)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '固定正文版本的内容审阅';

create table if not exists arte_article_review_note
(
    id         varchar(64) character set ascii collate ascii_bin not null comment '审阅留言 ID'
        primary key,
    review_id  varchar(64) character set ascii collate ascii_bin not null comment '所属审阅',
    author     varchar(256)                                      not null comment '留言作者',
    body       varchar(2000)                                     not null comment '审阅留言',
    created_at datetime(6)                                       not null comment '留言时间',
    index arte_article_review_note_idx (review_id, created_at, id),
    constraint arte_article_review_note_review_fk
        foreign key (review_id)
            references arte_article_review (id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '审阅留言及意见';

create table if not exists arte_article_maintenance
(
    article_id        varchar(64) character set ascii collate ascii_bin           not null comment '维护文章 ID'
        primary key,
    tenant_id         varchar(256)                                                not null comment '实际租户',
    workspace_id      varchar(256)                                                not null comment '实际工作空间',
    owner_id          varchar(256)                                                not null comment '维护责任主体',
    applicability     varchar(1000)                                               not null comment '适用范围',
    verified_revision bigint                                                      null     comment '最近人工验证的修订',
    verified_at       datetime(6)                                                 null     comment '最近人工验证时间',
    due_at            datetime(6)                                                 null     comment '复查到期时间',
    version           bigint                                            default 0 not null comment '维护计划版本',
    index arte_article_maintenance_owner_idx (owner_id, article_id),
    constraint arte_article_maintenance_article_fk
        foreign key (tenant_id, workspace_id, article_id)
            references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '知识维护计划和人工验证记录';

create table if not exists arte_article_inbox
(
    id           char(64) character set ascii collate ascii_bin    not null comment '按收件人和事实去重的通知 ID'
        primary key,
    tenant_id    varchar(256)                                      not null comment '实际租户',
    workspace_id varchar(256)                                      not null comment '实际工作空间',
    recipient    varchar(256)                                      not null comment '接收主体',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '通知关联文章',
    kind         varchar(32)                                       not null comment '通知种类',
    reference_id varchar(256)                                      null     comment '审阅、讨论或请求的关联标识',
    created_at   datetime(6)                                       not null comment '通知时间',
    read_at      datetime(6)                                       null     comment '已读时间',
    index arte_article_inbox_recipient_idx (recipient, created_at, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '受权站内通知，无正文及标题副本';

create table if not exists arte_article_writing_profile
(
    id           char(64) character set ascii collate ascii_bin           not null comment '写作偏好或空间术语键'
        primary key,
    tenant_id    varchar(256)                                             not null comment '实际租户',
    workspace_id varchar(256)                                             not null comment '实际工作空间',
    version      bigint                                         default 0 not null comment '配置版本',
    profile_json json                                                     not null comment '显式保存的偏好或术语'
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '按空间隔离的个人写作偏好与治理术语';
