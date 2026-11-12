-- AC4，在文章 AC0、AC2、AC3 表之后显式安装。
create table if not exists arte_article_search_work
(
    kind            varchar(16) character set ascii collate ascii_bin not null comment '投影类型，PRIVATE 私有或 PUBLIC 公开',
    resource_id     varchar(64) character set ascii collate ascii_bin not null comment '文章 ID 或公开发布记录 ID',
    tenant_id       varchar(256)                                      not null comment '所属租户 ID',
    workspace_id    varchar(256)                                      not null comment '所属工作空间 ID',
    source_version  bigint                                            not null comment '最新待投影的权威资源版本',
    state           varchar(16) character set ascii collate ascii_bin not null comment '任务状态，PENDING、RUNNING、DONE、FAILED 或 CANCELLED',
    attempts        int                                               not null comment '本版本已经领取的次数',
    run_at          datetime(6)                                       not null comment '下次执行时间（UTC）',
    lease_until     datetime(6)                                       null     comment '当前租约到期时间（UTC）',
    fencing         bigint                                            not null comment '单调递增的领取代次',
    applied_version bigint                                            null     comment '最近完成投影的权威资源版本',
    error_code      varchar(48) character set ascii collate ascii_bin null     comment '最近一次失败的原因码',
    primary key (kind, resource_id),
    key idx_article_search_work_poll (state, run_at, lease_until),
    key idx_article_search_work_scope (tenant_id, workspace_id, state)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '按资源合并的文章检索投影任务及已完成版本';

create table if not exists arte_article_search_scope
(
    tenant_id         varchar(256)                                      not null comment '所属租户 ID',
    workspace_id      varchar(256)                                      not null comment '所属工作空间 ID',
    active_generation varchar(64) character set ascii collate ascii_bin not null comment '查询使用的物理索引代次',
    build_generation  varchar(64) character set ascii collate ascii_bin null     comment '正在重建的物理索引代次',
    state             varchar(16) character set ascii collate ascii_bin not null comment '重建状态，READY、BUILDING、PAUSED、FAILED 或 CANCELLED',
    version           bigint                                            not null comment '重建管理版本，用于并发控制',
    phase             varchar(16) character set ascii collate ascii_bin not null comment '重建阶段，PRIVATE、PUBLIC 或 VERIFY',
    after_id          varchar(64) character set ascii collate ascii_bin not null comment '本阶段最后已处理的资源 ID',
    indexed_count     bigint                                            not null comment '本次重建已处理的资源数',
    attempts          int                                               not null comment '当前分页的连续领取次数',
    run_at            datetime(6)                                       not null comment '下次执行时间（UTC）',
    lease_until       datetime(6)                                       null     comment '重建工作租约到期时间（UTC）',
    fencing           bigint                                            not null comment '单调递增的重建领取代次',
    error_code        varchar(48) character set ascii collate ascii_bin null     comment '重建失败原因码',
    primary key (tenant_id, workspace_id),
    key idx_article_search_scope_poll (state, run_at, lease_until)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '工作空间文章索引的在线代次与分页重建进度';

create table if not exists arte_article_notice
(
    sequence_no bigint auto_increment                                 not null comment '单篇文章的通知读取顺序'
        primary key,
    tenant_id   varchar(256)                                          not null comment '所属租户 ID',
    workspace_id varchar(256)                                        not null comment '所属工作空间 ID',
    article_id  varchar(64) character set ascii collate ascii_bin      not null comment '需要重新读取的文章 ID',
    kind        varchar(16) character set ascii collate ascii_bin      not null comment '最小通知类别，REVISION、COMMENT 或 LIFECYCLE',
    created_at  datetime(6)                                           not null comment '通知登记时间（UTC）',
    key idx_article_notice_target (article_id, sequence_no),
    foreign key (tenant_id, workspace_id, article_id)
        references arte_article_document (tenant_id, workspace_id, id)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章变更的耐久通知，仅保存标识和类型';
