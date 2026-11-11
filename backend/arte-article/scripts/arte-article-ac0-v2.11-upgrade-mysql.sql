-- 一次性升级，限已安装 V2.1 AC0 且尚无 access_restriction_mode 的文章库。
-- 新安装使用 arte-article-ac0-ddl-mysql.sql。已有文章沿用不限制的行为。
ALTER TABLE arte_article_document
    ADD COLUMN access_restriction_mode varchar(16) CHARACTER SET ascii COLLATE ascii_bin
        NOT NULL DEFAULT 'UNRESTRICTED',
    ADD CONSTRAINT ck_article_document_restriction_mode
        CHECK (access_restriction_mode IN ('UNRESTRICTED', 'DENY_LIST', 'ALLOW_LIST'));
