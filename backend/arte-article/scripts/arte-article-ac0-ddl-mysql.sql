-- AC0：在平台 DDL 之后，显式安装到应用 R2DBC 连接指向的 MySQL 8.0.16+ 数据库。
-- 本脚本只创建新表，不迁移或修改旧文章、ACL 或 AI 数据。启动时不执行。
-- scope／稳定主体按 core 的 utf8mb4_bin varchar(256)；新生成的文章域 ID 用 ascii_bin。
-- 时间由应用写入 UTC。删除均由显式保留流程处理，关联外键默认 RESTRICT。

create table if not exists arte_article_folder
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '全局唯一目录 ID'
        primary key,
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    parent_id    varchar(64) character set ascii collate ascii_bin null     comment 'NULL 表示空间根目录',
    name         varchar(100)                                      not null comment '目录显示名称',
    sort_rank    bigint                                            not null comment '同一父目录下的排序值',
    state        varchar(16)                                       not null comment '目录状态：ACTIVE 正常、TRASHED 已移入回收站',
    version      bigint                                            not null comment '乐观锁版本号',
    created_by   varchar(256)                                      not null comment '创建者的稳定主体 ID',
    updated_by   varchar(256)                                      not null comment '最后更新者的稳定主体 ID',
    created_at   datetime(6)                                       not null comment '创建时间（UTC）',
    updated_at   datetime(6)                                       not null comment '最后更新时间（UTC）',
    constraint uk_article_folder_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_folder_parent (tenant_id, workspace_id, parent_id, state, sort_rank, id),
    constraint fk_article_folder_parent
        foreign key (tenant_id, workspace_id, parent_id)
            references arte_article_folder (tenant_id, workspace_id, id),
    constraint ck_article_folder_version
        check (version between 0 and 9007199254740991),
    constraint ck_article_folder_state
        check (state in ('ACTIVE', 'TRASHED'))
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '目录只组织文章，不继承内容授权';

create table if not exists arte_article_document
(
    id                      varchar(64) character set ascii collate ascii_bin                        not null comment '全局唯一文章 ID'
        primary key,
    tenant_id               varchar(256)                                                             not null comment '所属租户 ID',
    workspace_id            varchar(256)                                                             not null comment '所属工作空间 ID',
    state                   varchar(16)                                                              not null comment '文章状态：ACTIVE 正常、TRASHED 已移入回收站',
    title                   varchar(500)                                                             not null comment '当前文章标题',
    author_display          varchar(256)                                                             not null comment '文章作者的显示名',
    current_revision        bigint                                                                   not null comment '创建事务中登记首份快照；无快照不允许提交',
    version                 bigint                                                                   not null comment '正式资源 CAS，独立于内容修订',
    access_restriction_mode varchar(16) character set ascii collate ascii_bin default 'UNRESTRICTED' not null comment '访问限制模式：UNRESTRICTED 不限制、DENY_LIST 拒绝名单、ALLOW_LIST 允许名单',
    created_by              varchar(256)                                                             not null comment '创建者的稳定主体 ID',
    updated_by              varchar(256)                                                             not null comment '最后更新者的稳定主体 ID',
    created_at              datetime(6)                                                              not null comment '创建时间（UTC）',
    updated_at              datetime(6)                                                              not null comment '最后更新时间（UTC）',
    deleted_at              datetime(6)                                                              null     comment '移入回收站的时间（UTC），正常状态为 NULL',
    constraint uk_article_document_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_document_scope_feed (tenant_id, workspace_id, state, updated_at, id),
    key idx_article_document_global_feed (state, updated_at, id),
    constraint ck_article_document_revision
        check (current_revision between 1 and 9007199254740991),
    constraint ck_article_document_version
        check (version between 0 and 9007199254740991),
    constraint ck_article_document_restriction_mode
        check (access_restriction_mode in ('UNRESTRICTED', 'DENY_LIST', 'ALLOW_LIST')),
    constraint ck_article_document_state
        check ((state = 'ACTIVE' and deleted_at is null)
               or (state = 'TRASHED' and deleted_at is not null))
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '文章正式头；正文由固定修订持有';

create table if not exists arte_article_revision
(
    tenant_id         varchar(256)                                      not null comment '所属租户 ID',
    workspace_id      varchar(256)                                      not null comment '所属工作空间 ID',
    article_id        varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    revision_no       bigint                                            not null comment '正式修订号',
    document_schema   varchar(48) character set ascii collate ascii_bin not null comment '正文 JSON 的 Schema 版本',
    digest_version    varchar(48) character set ascii collate ascii_bin not null comment '正文摘要计算规则版本',
    converter_version varchar(48) character set ascii collate ascii_bin not null comment '派生 Markdown 和纯文本所用的转换器版本',
    canonical_json    longtext                                          not null comment '规范 UTF-8 JSON 字节；不使用会改写序列化的 MySQL JSON 存储',
    markdown          longtext                                          null     comment '固定转换器派生值，允许尚未生成',
    plain_text        longtext                                          null     comment '固定转换器派生值，允许尚未生成',
    content_digest    char(64) character set ascii collate ascii_bin    not null comment '规范正文的 SHA-256 十六进制摘要',
    metadata_snapshot json                                              not null comment '当时的标题、摘要、封面及显示元信息',
    origin_kind       varchar(24) character set ascii collate ascii_bin not null comment '修订来源类型，如创建、保存、草稿提交或历史恢复',
    origin_ref        json                                              null     comment '固定来源引用，不复制费用或凭据',
    created_by        varchar(256)                                      not null comment '创建者的稳定主体 ID',
    created_at        datetime(6)                                       not null comment '创建时间（UTC）',
    primary key (article_id, revision_no),
    constraint uk_article_revision_scope
        unique (tenant_id, workspace_id, article_id, revision_no),
    constraint fk_article_revision_document
        foreign key (tenant_id, workspace_id, article_id)
            references arte_article_document (tenant_id, workspace_id, id),
    constraint ck_article_revision_number
        check (revision_no between 1 and 9007199254740991),
    constraint ck_article_revision_json
        check (json_valid(canonical_json) and octet_length(canonical_json) <= 2097152)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '不可变正式修订，完整快照与历史恢复权威';

create table if not exists arte_article_draft
(
    id                   varchar(64) character set ascii collate ascii_bin not null comment '全局唯一草稿 ID'
        primary key,
    tenant_id            varchar(256)                                      not null comment '所属租户 ID',
    workspace_id         varchar(256)                                      not null comment '所属工作空间 ID',
    article_id           varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    subject_id           varchar(256)                                      not null comment '仅该稳定主体可访问；仍须当前正文资格',
    editor_instance      varchar(256)                                      not null comment '创建或同步草稿的编辑器实例标识',
    base_revision        bigint                                            not null comment '草稿开始编辑时基于的正式修订号',
    base_article_version bigint                                            not null comment '草稿开始编辑时的文章乐观锁版本号',
    draft_revision       bigint                                            not null comment '草稿修订号，用于同步和提交时的版本校验',
    document_schema      varchar(48) character set ascii collate ascii_bin not null comment '正文 JSON 的 Schema 版本',
    digest_version       varchar(48) character set ascii collate ascii_bin not null comment '正文摘要计算规则版本',
    canonical_json       longtext                                          not null comment '草稿当前的规范 UTF-8 正文 JSON',
    digest               char(64) character set ascii collate ascii_bin    not null comment '草稿规范正文的 SHA-256 十六进制摘要',
    state                varchar(16)                                       not null comment '草稿状态：EDITING 编辑中、COMMITTED 已提交、DISCARDED 已丢弃',
    created_at           datetime(6)                                       not null comment '创建时间（UTC）',
    updated_at           datetime(6)                                       not null comment '最后更新时间（UTC）',
    constraint uk_article_draft_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_draft_owner (subject_id, state, updated_at, id),
    constraint fk_article_draft_base
        foreign key (tenant_id, workspace_id, article_id, base_revision)
            references arte_article_revision (tenant_id, workspace_id, article_id, revision_no),
    constraint ck_article_draft_version
        check (draft_revision between 0 and 9007199254740991 and base_article_version between 0 and 9007199254740991),
    constraint ck_article_draft_state
        check (state in ('EDITING', 'COMMITTED', 'DISCARDED')),
    constraint ck_article_draft_json
        check (json_valid(canonical_json) and octet_length(canonical_json) <= 2097152)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '显式私有分支，不写正式索引';

create table if not exists arte_article_location
(
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    folder_id    varchar(64) character set ascii collate ascii_bin null     comment '文章所在的目录 ID，NULL 表示工作空间根目录',
    sort_rank    bigint                                            not null comment '文章在所在目录或根目录中的排序值',
    version      bigint                                            not null comment '文章位置的乐观锁版本号',
    membership_generation bigint       not null default 0 comment '目录归属代次，目录改变时递增，供共享资格校验',
    updated_at   datetime(6)                                       not null comment '最后更新时间（UTC）',
    primary key (tenant_id, workspace_id, article_id),
    key idx_article_location_folder (tenant_id, workspace_id, folder_id, sort_rank, article_id),
    constraint fk_article_location_document
        foreign key (tenant_id, workspace_id, article_id)
            references arte_article_document (tenant_id, workspace_id, id),
    constraint fk_article_location_folder
        foreign key (tenant_id, workspace_id, folder_id)
            references arte_article_folder (tenant_id, workspace_id, id),
    constraint ck_article_location_version
        check (version between 0 and 9007199254740991)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '同空间一个主位置，NULL 表示根目录';

create table if not exists arte_article_revision_checkpoint
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '全局唯一检查点 ID'
        primary key,
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '关联文章 ID',
    revision_no  bigint                                            not null comment '检查点指向的正式修订号',
    name         varchar(100)                                      not null comment '检查点显示名称',
    created_by   varchar(256)                                      not null comment '创建者的稳定主体 ID',
    version      bigint                                            not null comment '乐观锁版本号',
    created_at   datetime(6)                                       not null comment '创建时间（UTC）',
    updated_at   datetime(6)                                       not null comment '最后更新时间（UTC）',
    constraint uk_article_checkpoint_scope
        unique (tenant_id, workspace_id, id),
    key idx_article_checkpoint_document (tenant_id, workspace_id, article_id, created_at, id),
    constraint fk_article_checkpoint_revision
        foreign key (tenant_id, workspace_id, article_id, revision_no)
            references arte_article_revision (tenant_id, workspace_id, article_id, revision_no),
    constraint ck_article_checkpoint_version
        check (version between 0 and 9007199254740991)
)
    engine = InnoDB row_format = dynamic default charset = utf8mb4 collate = utf8mb4_bin
    comment '命名版本指针，不复制正文';
