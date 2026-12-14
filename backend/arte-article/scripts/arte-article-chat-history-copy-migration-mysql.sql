CREATE TABLE IF NOT EXISTS arte_article_chat_history_copy
(
    link_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY
    COMMENT '目标文章会话关联的主键',
    payload LONGTEXT                                       NOT NULL COMMENT '固定原会话、已选回答和复制时的历史引用',
    CONSTRAINT fk_article_chat_history_copy_link
    FOREIGN KEY (link_id) REFERENCES arte_article_ai_conversation (id) ON DELETE CASCADE
    )
    ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4
    COLLATE = utf8mb4_bin
    COMMENT '采纳时归档到目标会话的只读聊天历史';
