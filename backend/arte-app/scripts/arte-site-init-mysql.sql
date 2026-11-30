-- Site tables for a fresh database.
SET NAMES utf8mb4;

-- section: base
create table if not exists arte_base_tag
(
    id          int auto_increment comment '主键'
        primary key,
    name        varchar(64)                         not null comment '标签名',
    status      varchar(8)                          null comment '状态',
    order_id    smallint                            null comment '顺序',
    description varchar(192)                        null comment '描述',
    father_id   int                                 null comment '父id，无则为顶级标签',
    create_by   varchar(32)                         not null comment '创建人id',
    update_by   varchar(32)                         not null comment '更新人id',
    create_time timestamp default CURRENT_TIMESTAMP not null comment '创建时间',
    update_time timestamp default CURRENT_TIMESTAMP not null comment '更新时间'
)
    comment '标签表';

create table if not exists arte_base_tag_relation
(
    id        int auto_increment comment '主键'
        primary key,
    tag_type  varchar(32) not null comment '标签类型',
    tag_id    int         not null comment '标签 ID',
    source_id int         not null comment '源 ID',
    constraint arte_base_tag_relation_uk
        unique (source_id, tag_id)
)
    comment '标签关系表';

create table if not exists arte_base_summary
(
    id        int auto_increment comment '主键'
        primary key,
    type      varchar(16) not null comment '对应类型',
    target_id int         not null comment '目标 ID',
    content   text        not null comment '内容',
    constraint arte_base_summary_pk
        unique (target_id, type),
    fulltext key content (content)
)
    comment '总结内容表';

create table if not exists arte_dw_sticky
(
    id          int auto_increment comment '便笺id'
        primary key,
    title       varchar(60)                                    not null comment '标题',
    order_id    tinyint                                        null comment '顺序',
    fold_Flag   char                 default '1'               not null comment '折叠标记：0-折叠；1-展开；',
    show_type   varchar(16)                                    not null comment '表现形式',
    width       smallint                                       null comment '宽度',
    height      smallint                                       null comment '高度',
    content     text                                           null comment '内容',
    theme_color char(6)                                        null comment '标签主题色，默认为 #81d3f8',
    create_by   varchar(32)                                    not null comment '创建人id',
    update_by   varchar(32)                                    not null comment '更新人id',
    start_date  date                 default (curdate())       not null comment '开始日期',
    end_date    date                 default (curdate())       not null comment '结束日期',
    create_time timestamp            default CURRENT_TIMESTAMP not null comment '创建时间',
    update_time timestamp            default CURRENT_TIMESTAMP not null comment '更新时间',
    status      enum ('1', '2', '3') default '1'               not null comment '状态，1-正常；2-完成；3-关闭；'
)
    comment '便笺表';

-- section: home
create table if not exists arte_home_website_info
(
    id                   int auto_increment comment 'ID'
        primary key,
    name                 varchar(32)          not null comment '网站名',
    module               varchar(32)          null comment '模块',
    type                 varchar(16)          null comment '新闻类型',
    website_order        int                  null comment '顺序',
    website_status       tinyint              null comment '状态，1-显示；3-不显示',
    logo_url             varchar(256)         null comment '图标地址',
    module_url           varchar(256)         null comment '模块地址',
    request_type         varchar(8)           null comment '请求类型：如 POST、GET等',
    resolve_type         varchar(16)          null comment '解析类型，解析 json 还是 html',
    information_url      varchar(256)         null comment '资讯列表地址',
    formatter            varchar(256)         null comment '格式化模板，用于替换生成最终的新闻访问链接',
    data_path            varchar(256)         null comment '新闻列表json路径',
    field_mapping        varchar(512)         null comment '映射字段',
    condition_path       varchar(64)          null comment '条件值路径',
    condition_value      varchar(32)          null comment '条件路径下的值等于此值时才认为请求成功',
    request_headers      varchar(1024)        null comment '请求头',
    logo_request_headers varchar(1024)        null comment 'Logo 获取时要加的请求头',
    request_body         varchar(1024)        null comment '请求体',
    proxy                tinyint(1) default 0 not null comment '是否需要代理'
)
    comment '资讯网站信息';
