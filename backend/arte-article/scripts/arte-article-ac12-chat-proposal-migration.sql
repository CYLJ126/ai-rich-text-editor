-- 在启用公共聊天提案（arte.article.ai-chat-proposal.enabled）前执行本脚本。

create table if not exists arte_article_chat_proposal
(
    id         char(64) character set ascii collate ascii_bin not null comment '主体、空间、文章与提案 ID 的摘要'
    primary key,
    expires_ms bigint                                         not null comment '提案到期时间（UTC Unix 毫秒）',
    payload    longtext                                       not null comment '提案快照，包含固定结果证据、采纳目标、版本及选区',
    key idx_article_chat_proposal_expiry (expires_ms, id)
    )
    engine = InnoDB
    row_format = dynamic
    default charset = utf8mb4
    collate = utf8mb4_bin
    comment '公共聊天结果的文章采纳提案表';
