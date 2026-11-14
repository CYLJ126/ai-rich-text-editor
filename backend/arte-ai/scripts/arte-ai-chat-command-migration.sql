-- Apply on the AI execution database before enabling arte.ai-new-chat-command.gate-enabled.
-- Enable the gate on every node that admits conversation writes before enabling send-enabled.
-- Rollback: turn send-enabled off first. Keep the gate and compatible workers for existing commands.
CREATE TABLE IF NOT EXISTS arte_ai_chat_defaults
(
    conversation_key
    CHAR
(
    64
) NOT NULL PRIMARY KEY,
    payload LONGTEXT NOT NULL
    ) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS arte_ai_chat_defaults_receipt
(
    command_key
    CHAR
(
    64
) NOT NULL PRIMARY KEY,
    request_digest CHAR
(
    64
) NOT NULL,
    payload LONGTEXT NOT NULL
    ) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS arte_ai_chat_confirmation_scope
(
    conversation_key
    CHAR
(
    64
) NOT NULL PRIMARY KEY,
    version_no BIGINT NOT NULL,
    payload LONGTEXT NULL
    ) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS arte_ai_chat_confirmation
(
    ticket_key
    CHAR
(
    64
) NOT NULL PRIMARY KEY,
    expires_ms BIGINT NOT NULL,
    claimed_by CHAR
(
    64
) NULL,
    payload LONGTEXT NOT NULL,
    KEY idx_ai_chat_confirmation_expiry
(
    expires_ms
)
    ) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS arte_ai_chat_command
(
    command_key
    CHAR
(
    64
) NOT NULL PRIMARY KEY,
    conversation_key CHAR
(
    64
) NOT NULL,
    active_key CHAR
(
    64
) NULL,
    execution_key CHAR
(
    64
) NOT NULL,
    operation_key VARCHAR
(
    256
) NOT NULL,
    expires_ms BIGINT NOT NULL,
    registered_ms BIGINT NOT NULL,
    state VARCHAR
(
    16
) NOT NULL,
    accepted_ms BIGINT NULL,
    reason VARCHAR
(
    64
) NULL,
    payload LONGTEXT NOT NULL,
    UNIQUE KEY uk_ai_chat_command_active
(
    active_key
),
    UNIQUE KEY uk_ai_chat_command_execution
(
    execution_key
),
    KEY idx_ai_chat_command_expiry
(
    state,
    expires_ms,
    command_key
),
    KEY idx_ai_chat_command_recent
(
    conversation_key,
    registered_ms,
    command_key
)
    ) ENGINE=InnoDB;
