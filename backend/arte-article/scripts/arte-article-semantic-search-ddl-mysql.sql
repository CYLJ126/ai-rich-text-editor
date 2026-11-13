-- 在启用文章语义检索前执行。正式正文和关键词索引沿用已有表。
create table if not exists arte_article_semantic_work
(
    article_id      varchar(64) character set ascii collate ascii_bin not null comment '文章 ID',
    tenant_id       varchar(256)                                      not null comment '所属租户 ID',
    workspace_id    varchar(256)                                      not null comment '所属工作空间 ID',
    source_version  bigint                                            not null comment '待投影的正式资源版本',
    state           varchar(16) character set ascii collate ascii_bin not null comment 'PENDING、RUNNING、DONE 或 FAILED',
    attempts        int                                               not null comment '当前任务的领取次数',
    fencing         bigint                                            not null comment '领取代次',
    run_at          datetime(6)                                       not null comment '下次处理时间（UTC）',
    lease_until     datetime(6)                                       null comment '租约到期时间（UTC）',
    applied_model   char(64) character set ascii collate ascii_bin    null comment '在线向量索引的模型和分块配置标识',
    applied_version bigint                                            null comment '已完整写入且可查询的正式资源版本',
    applied_fence   bigint                                            null comment '已发布任务的领取代次',
    cleanup_pending tinyint                                           not null default 0 comment '旧版本向量是否待清理',
    primary key (article_id),
    key idx_article_semantic_work_poll (state, run_at, lease_until),
    key idx_article_semantic_work_scope (tenant_id, workspace_id, state),
    key idx_article_semantic_work_model (applied_model, cleanup_pending, article_id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '语义投影任务及每篇文章的在线版本';
