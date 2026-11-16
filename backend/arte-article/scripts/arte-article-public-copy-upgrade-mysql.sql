-- 已安装 AC3 的数据库执行一次。新库使用最新 AC3 建表脚本。
alter table arte_article_delivery
    add column allow_copy boolean not null default false comment '允许登录读者将单篇公开快照另存到自己的空间';

create table if not exists arte_article_public_copy_source
(
    tenant_id          varchar(256)                                      not null comment '副本租户 ID',
    workspace_id       varchar(256)                                      not null comment '副本工作空间 ID',
    article_id         varchar(64) character set ascii collate ascii_bin not null comment '副本文章 ID',
    publication_id     varchar(64) character set ascii collate ascii_bin not null comment '来源发布 ID',
    source_article_id  varchar(64) character set ascii collate ascii_bin not null comment '来源文章 ID',
    content_generation bigint                                            not null comment '复制时的公开快照代次',
    source_revision    bigint                                            not null comment '复制时的来源正文修订',
    primary key (article_id)
    ) engine = InnoDB
    default charset = utf8mb4 comment '公开快照副本的来源记录';
