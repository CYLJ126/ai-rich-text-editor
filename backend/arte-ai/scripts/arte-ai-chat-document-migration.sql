-- 聊天文档沿用附件元数据及引用。扩大 MIME 列以容纳 DOCX 的标准类型。
set @arte_ai_document_ddl = if(
    exists(select 1 from information_schema.columns where table_schema = database()
           and table_name = 'arte_ai_image' and column_name = 'media_type' and character_maximum_length < 128),
    'alter table arte_ai_image modify column media_type varchar(128) not null comment ''附件 MIME 类型，草稿登记时为声明值，发布前须通过内容校验''',
    'select 1'
);
prepare arte_ai_document_stmt from @arte_ai_document_ddl;
execute arte_ai_document_stmt;
deallocate prepare arte_ai_document_stmt;
