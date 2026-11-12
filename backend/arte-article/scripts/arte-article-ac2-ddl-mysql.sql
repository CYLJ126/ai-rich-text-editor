-- AC2：在 AC0 V2.11 表与平台 ACL 表之后显式安装。
create table if not exists arte_article_collection
(
    id                 varchar(64) character set ascii collate ascii_bin not null comment '全局唯一集合 ID'
        primary key,
    tenant_id          varchar(256)                                      not null comment '所属租户 ID',
    workspace_id       varchar(256)                                      not null comment '所属工作空间 ID',
    name               varchar(100)                                      not null comment '集合显示名称',
    description        varchar(1000)                                     not null comment '集合说明',
    cover_ref          varchar(2048)                                     null     comment '集合封面引用，未设置时为 NULL',
    state              varchar(16)                                       not null comment '集合状态：ACTIVE 正常、TRASHED 已移入回收站',
    version            bigint                                            not null comment '乐观锁版本号',
    membership_version bigint                                            not null comment '集合成员列表的乐观锁版本号，独立于集合元信息版本',
    created_by         varchar(256)                                      not null comment '创建者的稳定主体 ID',
    updated_at         datetime(6)                                       not null comment '最后更新时间（UTC）',
    constraint uk_article_collection_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_collection_feed (tenant_id, workspace_id, state, updated_at, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章集合及其成员版本';

create table if not exists arte_article_collection_item
(
    tenant_id           varchar(256)                                      not null comment '所属租户 ID',
    workspace_id        varchar(256)                                      not null comment '所属工作空间 ID',
    collection_id       varchar(64) character set ascii collate ascii_bin not null comment '所属集合 ID',
    article_id          varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    relation_generation bigint                                            not null comment '同一文章与集合的关系代次，移出后重新加入使用新代次',
    active_slot         int                                               null     comment '有效成员关系为 1，历史关系为 NULL',
    sort_rank           bigint                                            not null comment '文章在集合成员列表中的排序值',
    added_by            varchar(256)                                      not null comment '将文章加入集合的稳定主体 ID',
    added_at            datetime(6)                                       not null comment '本代成员关系建立时间（UTC）',
    primary key (collection_id, article_id, relation_generation),
    constraint uk_article_collection_active
        unique (collection_id, article_id, active_slot),
    key idx_article_collection_items (tenant_id, workspace_id, collection_id, active_slot, sort_rank, article_id),
    foreign key (tenant_id, workspace_id, collection_id)
        references arte_article_collection (tenant_id, workspace_id, id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章集合的成员关系及历史代次';

-- article_id 全局唯一，完整范围仍由外键约束，避免三个 256 字符列组成超长主键。
create table if not exists arte_article_personal
(
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    subject_id   varchar(256)                                      not null comment '阅读或收藏文章的稳定主体 ID',
    read_at      datetime(6)                                       null     comment '最近一次阅读时间（UTC），无记录时为 NULL',
    favorite_at  datetime(6)                                       null     comment '收藏时间（UTC），未收藏或已取消时为 NULL',
    primary key (article_id, subject_id),
    key idx_article_personal_read (subject_id, read_at, article_id),
    key idx_article_personal_favorite (subject_id, favorite_at, article_id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '主体对文章的最近阅读和收藏状态';

create table if not exists arte_article_tag
(
    id              varchar(64) character set ascii collate ascii_bin not null comment '全局唯一标签 ID'
        primary key,
    tenant_id       varchar(256)                                      not null comment '所属租户 ID',
    workspace_id    varchar(256)                                      not null comment '所属工作空间 ID',
    name            varchar(100)                                      not null comment '标签显示名称',
    normalized_name varchar(100)                                      not null comment '规范化后的名称，用于空间内判重和查询',
    constraint uk_article_tag_scope
        unique (tenant_id, workspace_id, id),
    constraint uk_article_tag_name
        unique (tenant_id, workspace_id, normalized_name)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '工作空间内的文章标签';

create table if not exists arte_article_document_tag
(
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    tag_id       varchar(64) character set ascii collate ascii_bin not null comment '关联标签 ID',
    primary key (tenant_id, workspace_id, article_id, tag_id),
    key idx_article_document_tag_reverse (tenant_id, workspace_id, tag_id, article_id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id),
    foreign key (tenant_id, workspace_id, tag_id)
        references arte_article_tag (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章与标签的关联关系';

create table if not exists arte_article_access_restriction_subject
(
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    subject_id   varchar(256)                                      not null comment '限制名单中的稳定主体 ID，按文章当前限制模式解释',
    primary key (article_id, subject_id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章访问限制名单中的主体条目';

create table if not exists arte_article_share_rule
(
    id              varchar(64) character set ascii collate ascii_bin not null comment '全局唯一共享规则 ID'
        primary key,
    tenant_id       varchar(256)                                      not null comment '所属租户 ID',
    workspace_id    varchar(256)                                      not null comment '所属工作空间 ID',
    container_kind  varchar(24)                                       not null comment '共享容器类型：article-folder 目录、collection 集合',
    container_id    varchar(64) character set ascii collate ascii_bin not null comment '共享来源的目录或集合 ID',
    recipient_kind  varchar(16)                                       not null comment '接收方类型：SUBJECT 指定主体、ROLE 空间角色、SPACE 工作空间',
    recipient_value varchar(256)                                      not null comment '接收主体 ID 或空间角色值，SPACE 类型使用空字符串',
    mode            varchar(16)                                       not null comment '共享模式：FIXED 固定、AUTOMATIC 自动、REVOKED 已撤销',
    expires_at      datetime(6)                                       null     comment '共享规则到期时间（UTC），NULL 表示未设置到期时间',
    version         bigint                                            not null comment '乐观锁版本号',
    created_by      varchar(256)                                      not null comment '创建者的稳定主体 ID',
    constraint uk_article_rule_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_rule_container (tenant_id, workspace_id, container_id, container_kind, mode, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '目录或集合的成员共享规则';

create table if not exists arte_article_share_rule_exclusion
(
    rule_id    varchar(64) character set ascii collate ascii_bin not null comment '来源共享规则 ID',
    article_id varchar(64) character set ascii collate ascii_bin not null comment '排除的文章 ID，空字符串表示适用于规则下的所有文章',
    subject_id varchar(256)                                      not null comment '排除的稳定主体 ID，空字符串表示适用于规则下的所有主体',
    primary key (rule_id, article_id, subject_id),
    foreign key (rule_id)
        references arte_article_share_rule (id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '共享规则中按文章、主体或两者组合排除的条目';

create table if not exists arte_article_share_rule_grant
(
    grant_id            varchar(256)                                      not null comment '共享规则生成的平台授权记录 ID'
        primary key,
    tenant_id           varchar(256)                                      not null comment '所属租户 ID',
    workspace_id        varchar(256)                                      not null comment '所属工作空间 ID',
    rule_id             varchar(64) character set ascii collate ascii_bin not null comment '来源共享规则 ID',
    article_id          varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    relation_generation bigint                                            not null comment '生成授权时所绑定的文章与容器关系代次',
    enabled             boolean                                           not null comment '该授权来源是否仍有效',
    constraint uk_article_rule_grant_relation
        unique (rule_id, article_id, relation_generation),
    foreign key (tenant_id, workspace_id, rule_id)
        references arte_article_share_rule (tenant_id, workspace_id, id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '共享规则及成员关系代次与平台授权记录的映射';

create table if not exists arte_article_folder_membership
(
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    generation   bigint                                            not null comment '文章目录归属的当前代次，移动文章时递增',
    primary key (tenant_id, workspace_id, article_id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章目录归属的关系代次，用于校验自动共享来源';

create table if not exists arte_article_share_job
(
    id                  varchar(64) character set ascii collate ascii_bin not null comment '全局唯一自动共享任务 ID'
        primary key,
    tenant_id           varchar(256)                                      not null comment '所属租户 ID',
    workspace_id        varchar(256)                                      not null comment '所属工作空间 ID',
    rule_id             varchar(64) character set ascii collate ascii_bin not null comment '来源共享规则 ID',
    article_id          varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    relation_generation bigint                                            not null comment '任务受理时绑定的文章与容器关系代次',
    rule_version        bigint                                            not null comment '任务受理时记录的共享规则版本号',
    actor_id            varchar(256)                                      not null comment '触发自动共享操作的稳定主体 ID',
    accepted_at         datetime(6)                                       not null comment '任务受理时间（UTC）',
    next_attempt        datetime(6)                                       not null comment '下一次允许尝试处理的时间（UTC）',
    attempts            int                                               not null comment '已处理的尝试次数，用于并发更新校验',
    state               varchar(16)                                       not null comment '任务状态：PENDING 待处理、SHARED 已共享、SKIPPED 已跳过、FAILED 已失败',
    reason              varchar(48)                                       null     comment '跳过或失败的原因代码，无原因时为 NULL',
    key idx_article_share_job_poll (state, next_attempt, id),
    key idx_article_share_job_rule (rule_id, article_id, accepted_at),
    foreign key (tenant_id, workspace_id, rule_id)
        references arte_article_share_rule (tenant_id, workspace_id, id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '自动共享规则的授权处理及重试任务';
