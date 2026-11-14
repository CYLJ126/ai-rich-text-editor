-- Apply before opening public chat proposals (arte.article.ai-chat-proposal.enabled).
CREATE TABLE IF NOT EXISTS arte_article_chat_proposal
(
    id
    CHAR
(
    64
) NOT NULL PRIMARY KEY,
    expires_ms BIGINT NOT NULL,
    payload LONGTEXT NOT NULL,
    KEY idx_article_chat_proposal_expiry
(
    expires_ms,
    id
)
    ) ENGINE=InnoDB;
