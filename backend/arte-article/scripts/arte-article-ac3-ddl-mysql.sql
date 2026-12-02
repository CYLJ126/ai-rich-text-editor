-- AC3，在 AC0 V2.11 和 AC2 表之后显式安装。
create table if not exists arte_article_comment_thread
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '全局唯一批注线程 ID'
        primary key,
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    anchor_json  text                                              not null comment '正文锚点 JSON，包含正式修订号、节点 ID、UTF-16 选区及选中文本摘要',
    creator      varchar(256)                                      not null comment '创建线程的稳定主体 ID',
    state varchar
(
    16
) not null comment '线程状态：OPEN 讨论中、RESOLVED 已解决、DELETED 已删除',
    version      bigint                                            not null comment '批注线程乐观锁版本号，回复或调整线程时递增',
    created_at   datetime(6)                                       not null comment '创建时间（UTC）',
    constraint uk_article_thread_scope
        unique (tenant_id, workspace_id, article_id, id),
    key idx_article_threads (article_id, created_at, id),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '正式文章修订上的批注线程及正文锚点';

create table if not exists arte_article_comment
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '全局唯一批注发言 ID'
        primary key,
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    thread_id    varchar(64) character set ascii collate ascii_bin not null comment '所属批注线程 ID',
    author_id    varchar(256)                                      not null comment '发言者的稳定主体 ID',
    body         text                                              not null comment '发言正文，软删除时清空',
    state        varchar(16)                                       not null comment '发言状态：ACTIVE 正常、DELETED 已删除',
    version      bigint                                            not null comment '乐观锁版本号',
    created_at   datetime(6)                                       not null comment '创建时间（UTC）',
    updated_at   datetime(6)                                       not null comment '最后更新时间（UTC）',
    key idx_article_comments (thread_id, created_at, id),
    foreign key (tenant_id, workspace_id, article_id, thread_id)
        references arte_article_comment_thread (tenant_id, workspace_id, article_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '批注线程中的发言及软删除状态';

create table if not exists arte_article_attachment
(
    id               varchar(64) character set ascii collate ascii_bin                 not null comment '全局唯一私有附件 ID'
        primary key,
    tenant_id        varchar(256)                                                      not null comment '所属租户 ID',
    workspace_id     varchar(256)                                                      not null comment '所属工作空间 ID',
    owner_id         varchar(256)                                                      not null comment '上传票据持有者的稳定主体 ID',
    file_name        varchar(200)                                                      not null comment '附件原始显示文件名',
    media_type       varchar(80)                                                       not null comment '附件媒体类型，上传完成时校验实际字节',
    byte_size        bigint                                                            not null comment '附件字节数',
    digest           char(64) character set ascii collate ascii_bin                    not null comment '附件原始字节的 SHA-256 十六进制摘要',
    state            varchar(16)                                                       not null comment '附件状态：UPLOADING 待完成上传、READY 可用、RETIRED 已退役',
    version          bigint                                                            not null comment '乐观锁版本号',
    expires_at       datetime(6)                                                       not null comment '上传票据或未引用附件的清理期限（UTC）',
    created_at       datetime(6)                                                       not null comment '创建时间（UTC）',
    payload          longblob                                                          null     comment '数据库保存的附件字节，对象存储回读校验通过后可清除',
    storage_state varchar
(
    20
) default 'LOCAL' not null comment '字节存储状态：LOCAL、PENDING、EXTERNAL、DELETE_PENDING，另有对应的分块状态',
    storage_retry_at datetime(6)                                                       null     comment '对象存储任务下次可执行的时间（UTC），NULL 表示没有等待时间',
    retired_at       datetime(6)                                                       null     comment '附件退役时间（UTC），未退役时为 NULL',
    retired_by       varchar(256)                                                      null     comment '退役操作的稳定主体或清理任务标识，未退役时为 NULL',
    constraint uk_article_attachment_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_attachment_expiry (state, expires_at, id),
    key idx_article_attachment_storage (storage_state, storage_retry_at, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '私有附件、上传票据及对象存储状态';

create table if not exists arte_article_attachment_part
(
    attachment_id
    varchar
(
    64
) character set ascii collate ascii_bin not null comment '所属私有附件 ID',
    part_no int not null comment '从 0 开始的连续分块序号',
    digest char
(
    64
) character set ascii collate ascii_bin not null comment '分块的 SHA-256 摘要',
    payload longblob null comment '该分块的原始字节，迁移到对象存储后可清除',
    primary key
(
    attachment_id,
    part_no
),
    foreign key
(
    attachment_id
) references arte_article_attachment
(
    id
)
    )
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章私有附件分块';

create table if not exists arte_article_attachment_link
(
    tenant_id         varchar(256)                                      not null comment '所属租户 ID',
    workspace_id      varchar(256)                                      not null comment '所属工作空间 ID',
    article_id        varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    attachment_id     varchar(64) character set ascii collate ascii_bin not null comment '正文节点或封面引用的私有附件 ID',
    reference_kind    varchar(16)                                       not null comment '引用类型：REVISION 正式修订、DRAFT 私有草稿、COVER 正式修订封面',
    reference_id      varchar(64) character set ascii collate ascii_bin not null comment '引用所属文章 ID 或草稿 ID，由引用类型决定',
    reference_version bigint                                            not null comment '引用所在的正式修订号或草稿修订号',
    node_id           varchar(64) character set ascii collate ascii_bin not null comment '正文节点 ID 或封面固定标识',
    primary key (article_id, reference_kind, reference_id, reference_version, node_id),
    key idx_article_attachment_ref (attachment_id),
    foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id),
    foreign key (tenant_id, workspace_id, attachment_id)
    references arte_article_attachment (tenant_id, workspace_id, id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '正式修订或私有草稿的节点与附件引用关系';

create table if not exists arte_article_delivery_policy
(
    policy_kind  varchar(16)  not null comment '政策层级：TENANT 租户、WORKSPACE 工作空间',
    tenant_id    varchar(256) not null comment '所属租户 ID',
    workspace_id varchar(256) not null comment '工作空间 ID，租户级政策使用空字符串',
    version      bigint       not null comment '乐观锁版本号',
    rules_json   text         not null comment '该层级的公开发布、免登录链接和远程图片导入规则 JSON',
    primary key (policy_kind, tenant_id, workspace_id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '租户及工作空间的公开发布、免登录链接和远程图片导入政策';

-- 公开发布和免登录链接共用快照实现，各自保留独立的状态、政策和权限判定。
create table if not exists arte_article_delivery
(
    id                    varchar(64) character set ascii collate ascii_bin not null comment '全局唯一交付记录 ID'
        primary key,
    tenant_id             varchar(256)                                      not null comment '所属租户 ID',
    workspace_id          varchar(256)                                      not null comment '所属工作空间 ID',
    source_kind           varchar(24)                                       not null comment '内容来源类型：article 文章、article-folder 目录、collection 集合',
    source_id             varchar(64) character set ascii collate ascii_bin not null comment '交付来源的文章、目录或集合 ID',
    kind                  varchar(16)                                       not null comment '交付类型：PUBLICATION 公开发布、LINK 免登录链接',
    state                 varchar(16)                                       not null comment '交付状态：ACTIVE 生效中、REVOKED 已撤销',
    mode                  varchar(16)                                       not null comment '内容模式：FIXED 固定版本、FOLLOW 跟随正式修订',
    mode_epoch            bigint                                            not null comment '跟随模式代次，用于拒绝旧模式下产生的任务',
    version               bigint                                            not null comment '乐观锁版本号',
    content_generation    bigint                                            not null comment '交付内容代次，对应一份固定快照',
    credential_generation bigint                                            not null comment '免登录链接的凭据代次，用于判定旧会话是否失效',
    secret_digest         char(64) character set ascii collate ascii_bin    null     comment '免登录链接密钥的 SHA-256 十六进制摘要，公开发布为 NULL',
    expires_at            datetime(6)                                       null     comment '免登录链接到期时间（UTC），未设期限或公开发布时为 NULL',
    allow_copy boolean not null default false comment '允许登录读者将单篇公开快照另存到自己的空间',
    label                 varchar(160)                                      not null comment '交付记录备注',
    owner_id              varchar(256)                                      not null comment '创建交付记录的稳定主体 ID',
    follow_actor          varchar(256)                                      null     comment '启用跟随的稳定主体 ID，固定模式为 NULL',
    published_at datetime
(
    6
) null comment '当前公开快照发布时间（UTC）',
    updated_at            datetime(6)                                       not null comment '最后更新时间（UTC）',
    constraint uk_article_delivery_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_delivery_source
(
    source_kind,
    source_id,
    kind,
    state,
    id
),
    key idx_article_delivery_public_feed
(
    kind,
    state,
    published_at,
    id
)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '公开发布或免登录链接及其当前快照指针';

create table if not exists arte_article_delivery_item
(
    tenant_id           varchar(256)                                      not null comment '所属租户 ID',
    workspace_id        varchar(256)                                      not null comment '所属工作空间 ID',
    delivery_id         varchar(64) character set ascii collate ascii_bin not null comment '所属交付记录 ID',
    content_generation  bigint                                            not null comment '交付内容代次，对应一份固定快照',
    article_id          varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    revision_no         bigint                                            not null comment '快照固定的正式修订号',
    position_no         int                                               not null comment '该文章在交付快照中的顺序',
    relation_generation bigint                                            null     comment '固定时的容器成员关系代次，单篇交付时为 NULL',
    revoked             boolean                                           not null comment '该快照条目是否已撤销',
    primary key (delivery_id, content_generation, article_id),
    key idx_article_delivery_item (article_id, delivery_id, content_generation),
    foreign key (tenant_id, workspace_id, delivery_id)
        references arte_article_delivery (tenant_id, workspace_id, id),
    foreign key (tenant_id, workspace_id, article_id, revision_no)
        references arte_article_revision (tenant_id, workspace_id, article_id, revision_no)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '交付快照中固定的文章修订、顺序及撤销状态';

create table if not exists arte_article_link_session
(
    token_digest          char(64) character set ascii collate ascii_bin    not null comment '短时阅读会话令牌的 SHA-256 十六进制摘要'
        primary key,
    delivery_id           varchar(64) character set ascii collate ascii_bin not null comment '所属交付记录 ID',
    credential_generation bigint                                            not null comment '免登录链接的凭据代次，用于判定旧会话是否失效',
    expires_at            datetime(6)                                       not null comment '短时会话到期时间（UTC）',
    key idx_article_link_session_expiry (expires_at),
    foreign key (delivery_id)
        references arte_article_delivery (id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '免登录链接交换得到的短时阅读会话';

create table if not exists arte_article_delivery_candidate
(
    delivery_id varchar(64) character set ascii collate ascii_bin not null comment '所属交付记录 ID'
        primary key,
    mode_epoch  bigint                                            not null comment '跟随模式代次，用于拒绝旧模式下产生的任务',
    revision_no bigint                                            not null comment '等待跟随交付检查的正式修订号',
    state       varchar(20)                                       not null comment '候选处理状态，记录待处理、已应用、待确认、失败或取消',
    updated_at  datetime(6)                                       not null comment '最后更新时间（UTC）',
    key idx_article_delivery_pending (state, updated_at),
    foreign key (delivery_id)
        references arte_article_delivery (id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '等待自动跟随检查的最新正式修订';

create table if not exists arte_article_export
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '全局唯一导出任务 ID'
        primary key,
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    revision_no  bigint                                            not null comment '正式修订号',
    subject_id   varchar(256)                                      not null comment '请求导出的稳定主体 ID，下载时复核该主体的当前权限',
    format       varchar(16)                                       not null comment '导出格式：JSON、TEXT、MARKDOWN 或 ZIP',
    state        varchar(16)                                       not null comment '任务状态：PENDING 待处理、READY 可下载、DENIED 权限不足、FAILED 失败',
    created_at   datetime(6)                                       not null comment '创建时间（UTC）',
    payload      longblob                                          null     comment '生成后的导出文件字节，未生成时为 NULL',
    key idx_article_export_pending (state, created_at),
    foreign key (tenant_id, workspace_id, article_id, revision_no)
        references arte_article_revision (tenant_id, workspace_id, article_id, revision_no)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '固定文章修订的导出任务及可下载结果';

create table if not exists arte_article_delivery_asset
(
    delivery_id        varchar(64) character set ascii collate ascii_bin not null comment '所属交付记录 ID',
    content_generation bigint                                            not null comment '交付内容代次，对应一份固定快照',
    article_id         varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    attachment_id      varchar(64) character set ascii collate ascii_bin not null comment '派生文件对应的原私有附件 ID',
    media_type         varchar(80)                                       not null comment '派生附件的实际媒体类型',
    payload            longblob                                          not null comment '可公开交付的派生文件字节',
    primary key (delivery_id, content_generation, article_id, attachment_id),
    foreign key (delivery_id, content_generation, article_id)
        references arte_article_delivery_item (delivery_id, content_generation, article_id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '按交付内容代次保存的公开派生附件';

create table if not exists arte_article_public_copy_source
(
    tenant_id
    varchar
(
    256
) not null comment '副本租户 ID',
    workspace_id varchar
(
    256
) not null comment '副本工作空间 ID',
    article_id varchar
(
    64
) character set ascii collate ascii_bin not null comment '副本文章 ID',
    publication_id varchar
(
    64
) character set ascii collate ascii_bin not null comment '来源发布 ID',
    source_article_id varchar
(
    64
) character set ascii collate ascii_bin not null comment '来源文章 ID',
    content_generation bigint not null comment '复制时的公开快照代次',
    source_revision bigint not null comment '复制时的来源正文修订',
    primary key
(
    article_id
)
    ) engine = InnoDB default charset = utf8mb4 comment '公开快照副本的来源记录';

create table if not exists arte_article_attachment_storage_lease
(
    attachment_id varchar(64) character set ascii collate ascii_bin not null comment '附件 ID'
        primary key,
    token char(36) character set ascii collate ascii_bin not null comment '本次领取的唯一令牌',
    lease_until datetime(6) not null comment '对象任务租约到期时间（UTC）',
    foreign key (attachment_id) references arte_article_attachment (id) on delete cascade
)
    engine = InnoDB comment '短事务领取并确认附件对象迁移或清理';
