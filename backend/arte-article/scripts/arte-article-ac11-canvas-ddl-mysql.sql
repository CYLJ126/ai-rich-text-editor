-- AC11，安装 AC0 后执行。保留 v1 正文和既有修订。
create table if not exists arte_article_canvas
(
    id           varchar(64) character set ascii collate ascii_bin not null comment '画布 ID'
    primary key,
    tenant_id    varchar(256)                                      not null comment '所属租户 ID',
    workspace_id varchar(256)                                      not null comment '所属工作空间 ID',
    article_id   varchar(64) character set ascii collate ascii_bin not null comment '所属文章 ID',
    canvas_type  varchar(16)                                       not null comment '画布类型：drawio 流程图、mindmap 思维导图',
    created_by   varchar(256)                                      not null comment '创建主体 ID',
    created_at   datetime(6)                                       not null comment '创建时间',
    constraint arte_article_canvas_article_fk
    foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '归属文章的私有画布';

create table if not exists arte_article_canvas_version
(
    id                varchar(64) character set ascii collate ascii_bin not null comment '画布版本 ID'
    primary key,
    canvas_id         varchar(64) character set ascii collate ascii_bin not null comment '所属画布 ID',
    version_no        bigint                                            not null comment '画布版本号',
    parent_version_id varchar(64) character set ascii collate ascii_bin null comment '父画布版本 ID，首版为空',
    title             varchar(200)                                      not null comment '此版本的画布标题',
    source_data       mediumtext                                        not null comment '此版本的原生源数据',
    source_digest     char(64) character set ascii collate ascii_bin    not null comment '源数据 UTF-8 字节的 SHA-256 摘要',
    pages             text                                              not null comment '页标题列表 JSON，按原生页序排列',
    cover_page        int                                               not null comment '正文封面页号，从 1 开始',
    created_at        datetime(6)                                       not null comment '版本创建时间',
    constraint arte_article_canvas_version_number_uk
    unique (canvas_id, version_no),
    constraint arte_article_canvas_version_canvas_fk
    foreign key (canvas_id)
    references arte_article_canvas (id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '固定且不可变的画布版本与原生源数据';

create table if not exists arte_article_canvas_draft
(
    id                 varchar(64) character set ascii collate ascii_bin not null comment '画布草稿 ID'
    primary key,
    tenant_id          varchar(256)                                      not null comment '所属租户 ID',
    workspace_id       varchar(256)                                      not null comment '所属工作空间 ID',
    article_id         varchar(64) character set ascii collate ascii_bin not null comment '所属文章 ID',
    subject_id         varchar(256)                                      not null comment '草稿所有者主体 ID',
    branch_id          varchar(64) character set ascii collate ascii_bin not null comment '文章分支 ID，正式分支使用空字符串，私有分支使用文章草稿 ID',
    editor_instance    varchar(64) character set ascii collate ascii_bin not null comment '画布编辑实例 ID',
    target_node        text                                              not null comment '目标画布块或插入位置 JSON',
    target_path_digest char(64) character set ascii collate ascii_bin    not null comment '目标节点父级路径的 SHA-256 摘要',
    base_revision      bigint                                            not null comment '基准文章修订号或私有草稿修订号',
    draft_version      bigint                                            not null comment '画布草稿乐观锁版本号',
    canvas_type        varchar(16)                                       not null comment '画布类型：drawio 流程图、mindmap 思维导图',
    title              varchar(200)                                      not null comment '画布草稿标题',
    source_data        mediumtext                                        not null comment '画布草稿原生源数据',
    source_digest      char(64) character set ascii collate ascii_bin    not null comment '源数据 UTF-8 字节的 SHA-256 摘要',
    pages              text                                              not null comment '页标题列表 JSON，按原生页序排列',
    cover_page         int                                               not null comment '正文封面页号，从 1 开始',
    updated_at         datetime(6)                                       not null comment '草稿最后同步时间',
    index arte_article_canvas_draft_subject_idx (article_id, subject_id, branch_id, updated_at),
    constraint arte_article_canvas_draft_article_fk
    foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '按主体、文章分支和编辑实例隔离的画布工作草稿';

create table if not exists arte_article_canvas_link
(
    tenant_id         varchar(256)                                      not null comment '所属租户 ID',
    workspace_id      varchar(256)                                      not null comment '所属工作空间 ID',
    article_id        varchar(64) character set ascii collate ascii_bin not null comment '引用画布的文章 ID',
    branch_id         varchar(64) character set ascii collate ascii_bin not null comment '文章分支 ID，正式分支使用空字符串，私有分支使用文章草稿 ID',
    branch_revision   bigint                                            not null comment '引用所在的文章修订号或私有草稿修订号',
    node_id           varchar(64) character set ascii collate ascii_bin not null comment '引用画布的正文节点 ID',
    canvas_version_id varchar(64) character set ascii collate ascii_bin not null comment '引用的固定画布版本 ID',
    primary key (article_id, branch_id, branch_revision, node_id),
    index arte_article_canvas_link_version_idx (canvas_version_id),
    constraint arte_article_canvas_link_article_fk
    foreign key (tenant_id, workspace_id, article_id)
    references arte_article_document (tenant_id, workspace_id, id),
    constraint arte_article_canvas_link_version_fk
    foreign key (canvas_version_id)
    references arte_article_canvas_version (id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '文章正式修订或私有草稿修订与固定画布版本的引用关系';

create table if not exists arte_article_canvas_preview
(
    canvas_version_id varchar(64) character set ascii collate ascii_bin not null comment '所属画布版本 ID',
    page_no           int                                               not null comment '预览页号，从 1 开始',
    size_kind         varchar(16)                                       not null comment '预览规格：thumbnail 缩略图、large 大图',
    renderer_version  int                                               not null comment '预览渲染器版本号',
    png               mediumblob                                        null comment '已生成的 PNG 预览字节，失败时为空',
    state             varchar(16)                                       not null comment '预览状态：READY 就绪、FAILED 生成失败',
    updated_at        datetime(6)                                       not null comment '预览最后更新时间',
    primary key (canvas_version_id, page_no, size_kind, renderer_version),
    constraint arte_article_canvas_preview_version_fk
    foreign key (canvas_version_id)
    references arte_article_canvas_version (id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '按画布固定版本、页号、规格和渲染器版本保存的私有预览';
