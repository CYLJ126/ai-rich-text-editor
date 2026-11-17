-- 已安装 AC3 的实例执行本脚本，原有附件数据无需搬迁。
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
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '文章私有附件分块';
