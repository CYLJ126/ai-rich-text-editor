-- 文章独立生图会话复用会话目录元数据。已存在的普通会话默认保持 CHAT。
set @arte_ai_article_image_session_ddl = if(
    exists(select 1 from information_schema.columns
           where table_schema = database() and table_name = 'arte_ai_conversation_metadata' and column_name = 'purpose'),
    'select 1',
    'alter table arte_ai_conversation_metadata add column purpose varchar(16) not null default ''CHAT'' comment ''会话用途：CHAT 普通聊天，ARTICLE_IMAGE 文章独立生图'' after active'
);
prepare arte_ai_article_image_session_stmt from @arte_ai_article_image_session_ddl;
execute arte_ai_article_image_session_stmt;
deallocate prepare arte_ai_article_image_session_stmt;
