-- 一次性升级，限已安装 V2.1 AC0 且尚无 access_restriction_mode 的文章库。
-- 新安装使用 arte-article-ac0-ddl-mysql.sql。已有文章沿用不限制的行为。
alter table arte_article_document
    add column access_restriction_mode varchar(16) character set ascii collate ascii_bin
        default 'UNRESTRICTED' not null comment '访问限制模式：UNRESTRICTED 不限制、DENY_LIST 拒绝名单、ALLOW_LIST 允许名单',
    add constraint ck_article_document_restriction_mode
        check (access_restriction_mode in ('UNRESTRICTED', 'DENY_LIST', 'ALLOW_LIST'));
