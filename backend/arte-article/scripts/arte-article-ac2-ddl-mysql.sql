-- AC2：在 AC0 V2.11 表与平台 ACL 表之后显式安装。
CREATE TABLE IF NOT EXISTS arte_article_collection
(
    id
    varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tenant_id varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    name varchar
(
    100
) NOT NULL,
    description varchar
(
    1000
) NOT NULL,
    cover_ref varchar
(
    2048
),
    state varchar
(
    16
) NOT NULL,
    version bigint NOT NULL,
    membership_version bigint NOT NULL,
    created_by varchar
(
    256
) NOT NULL,
    updated_at datetime
(
    6
) NOT NULL,
    PRIMARY KEY
(
    id
),
    UNIQUE KEY uk_article_collection_scope
(
    tenant_id,
    workspace_id,
    id
),
    KEY idx_article_collection_feed
(
    tenant_id,
    workspace_id,
    state,
    updated_at,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_collection_item
(
    tenant_id
    varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    collection_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    relation_generation bigint NOT NULL,
    active_slot int NULL,
    sort_rank bigint NOT NULL,
    added_by varchar
(
    256
) NOT NULL,
    added_at datetime
(
    6
) NOT NULL,
    PRIMARY KEY
(
    collection_id,
    article_id,
    relation_generation
),
    UNIQUE KEY uk_article_collection_active
(
    collection_id,
    article_id,
    active_slot
),
    KEY idx_article_collection_items
(
    tenant_id,
    workspace_id,
    collection_id,
    active_slot,
    sort_rank,
    article_id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    collection_id
) REFERENCES arte_article_collection
(
    tenant_id,
    workspace_id,
    id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
) REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

-- article_id 全局唯一，完整范围仍由外键约束，避免三个 256 字符列组成超长主键。
CREATE TABLE IF NOT EXISTS arte_article_personal
(
    tenant_id
    varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_id varchar
(
    256
) NOT NULL,
    read_at datetime
(
    6
),
    favorite_at datetime
(
    6
),
    PRIMARY KEY
(
    article_id,
    subject_id
),
    KEY idx_article_personal_read
(
    subject_id,
    read_at,
    article_id
),
    KEY idx_article_personal_favorite
(
    subject_id,
    favorite_at,
    article_id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
) REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_tag
(
    id
    varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tenant_id varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    name varchar
(
    100
) NOT NULL,
    normalized_name varchar
(
    100
) NOT NULL,
    PRIMARY KEY
(
    id
),
    UNIQUE KEY uk_article_tag_scope
(
    tenant_id,
    workspace_id,
    id
),
    UNIQUE KEY uk_article_tag_name
(
    tenant_id,
    workspace_id,
    normalized_name
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_document_tag
(
    tenant_id
    varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tag_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY
(
    tenant_id,
    workspace_id,
    article_id,
    tag_id
),
    KEY idx_article_document_tag_reverse
(
    tenant_id,
    workspace_id,
    tag_id,
    article_id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
) REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    tag_id
) REFERENCES arte_article_tag
(
    tenant_id,
    workspace_id,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_access_restriction_subject
(
    tenant_id
    varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_id varchar
(
    256
) NOT NULL,
    PRIMARY KEY
(
    article_id,
    subject_id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
) REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_share_rule
(
    id
    varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tenant_id varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    container_kind varchar
(
    24
) NOT NULL,
    container_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recipient_kind varchar
(
    16
) NOT NULL,
    recipient_value varchar
(
    256
) NOT NULL,
    mode varchar
(
    16
) NOT NULL,
    expires_at datetime
(
    6
),
    version bigint NOT NULL,
    created_by varchar
(
    256
) NOT NULL,
    PRIMARY KEY
(
    id
),
    UNIQUE KEY uk_article_rule_scope
(
    tenant_id,
    workspace_id,
    id
),
    KEY idx_article_rule_container
(
    tenant_id,
    workspace_id,
    container_id,
    container_kind,
    mode,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_share_rule_exclusion
(
    rule_id
    varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_id varchar
(
    256
) NOT NULL,
    PRIMARY KEY
(
    rule_id,
    article_id,
    subject_id
),
    FOREIGN KEY
(
    rule_id
) REFERENCES arte_article_share_rule
(
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_share_rule_grant
(
    grant_id
    varchar
(
    256
) NOT NULL,
    tenant_id varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    rule_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    relation_generation bigint NOT NULL,
    enabled boolean NOT NULL,
    PRIMARY KEY
(
    grant_id
),
    UNIQUE KEY uk_article_rule_grant_relation
(
    rule_id,
    article_id,
    relation_generation
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    rule_id
) REFERENCES arte_article_share_rule
(
    tenant_id,
    workspace_id,
    id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
) REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_folder_membership
(
    tenant_id
    varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    generation bigint NOT NULL,
    PRIMARY KEY
(
    tenant_id,
    workspace_id,
    article_id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
) REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;

CREATE TABLE IF NOT EXISTS arte_article_share_job
(
    id
    varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tenant_id varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    rule_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    relation_generation bigint NOT NULL,
    rule_version bigint NOT NULL,
    actor_id varchar
(
    256
) NOT NULL,
    accepted_at datetime
(
    6
) NOT NULL,
    next_attempt datetime
(
    6
) NOT NULL,
    attempts int NOT NULL,
    state varchar
(
    16
) NOT NULL,
    reason varchar
(
    48
),
    PRIMARY KEY
(
    id
),
    KEY idx_article_share_job_poll
(
    state,
    next_attempt,
    id
),
    KEY idx_article_share_job_rule
(
    rule_id,
    article_id,
    accepted_at
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    rule_id
) REFERENCES arte_article_share_rule
(
    tenant_id,
    workspace_id,
    id
),
    FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
) REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin;
