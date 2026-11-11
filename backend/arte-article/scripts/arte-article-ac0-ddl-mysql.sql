-- AC0：在平台 DDL 之后，显式安装到 appDataSource 指向的 MySQL 8.0.16+ 数据库。
-- 本脚本只创建新表，不迁移或修改旧文章、ACL 或 AI 数据。启动时不执行。
-- scope／稳定主体按 core 的 utf8mb4_bin varchar(256)；新生成的文章域 ID 用 ascii_bin。
-- 时间由应用写入 UTC。删除均由显式保留流程处理，关联外键默认 RESTRICT。

CREATE TABLE IF NOT EXISTS arte_article_folder
(
    id
    varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '全局唯一目录 ID',
    tenant_id varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    parent_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT 'NULL 表示空间根目录',
    name varchar
(
    100
) NOT NULL,
    sort_rank bigint NOT NULL,
    state varchar
(
    16
) NOT NULL,
    version bigint NOT NULL,
    created_by varchar
(
    256
) NOT NULL,
    updated_by varchar
(
    256
) NOT NULL,
    created_at datetime
(
    6
) NOT NULL,
    updated_at datetime
(
    6
) NOT NULL,
    PRIMARY KEY
(
    id
),
    UNIQUE KEY uk_article_folder_scope
(
    tenant_id,
    workspace_id,
    id
),
    KEY idx_article_folder_parent
(
    tenant_id,
    workspace_id,
    parent_id,
    state,
    sort_rank,
    id
),
    CONSTRAINT fk_article_folder_parent FOREIGN KEY
(
    tenant_id,
    workspace_id,
    parent_id
)
    REFERENCES arte_article_folder
(
    tenant_id,
    workspace_id,
    id
),
    CONSTRAINT ck_article_folder_version CHECK
(
    version
    BETWEEN
    0
    AND
    9007199254740991
),
    CONSTRAINT ck_article_folder_state CHECK
(
    state
    IN
(
    'ACTIVE',
    'TRASHED'
))
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin COMMENT='目录只组织文章，不继承内容授权';

CREATE TABLE IF NOT EXISTS arte_article_document
(
    id
    varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '全局唯一文章 ID',
    tenant_id varchar
(
    256
) NOT NULL,
    workspace_id varchar
(
    256
) NOT NULL,
    state varchar
(
    16
) NOT NULL,
    title varchar
(
    500
) NOT NULL,
    author_display varchar
(
    256
) NOT NULL,
    current_revision bigint NOT NULL COMMENT '创建事务中登记首份快照；无快照不允许提交',
    version bigint NOT NULL COMMENT '正式资源 CAS，独立于内容修订',
    access_restriction_mode varchar
(
    16
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'UNRESTRICTED',
    created_by varchar
(
    256
) NOT NULL,
    updated_by varchar
(
    256
) NOT NULL,
    created_at datetime
(
    6
) NOT NULL,
    updated_at datetime
(
    6
) NOT NULL,
    deleted_at datetime
(
    6
) NULL,
    PRIMARY KEY
(
    id
),
    UNIQUE KEY uk_article_document_scope
(
    tenant_id,
    workspace_id,
    id
),
    KEY idx_article_document_scope_feed
(
    tenant_id,
    workspace_id,
    state,
    updated_at,
    id
),
    KEY idx_article_document_global_feed
(
    state,
    updated_at,
    id
),
    CONSTRAINT ck_article_document_revision CHECK
(
    current_revision
    BETWEEN
    1
    AND
    9007199254740991
),
    CONSTRAINT ck_article_document_version CHECK
(
    version
    BETWEEN
    0
    AND
    9007199254740991
),
    CONSTRAINT ck_article_document_restriction_mode
    CHECK
(
    access_restriction_mode
    IN
(
    'UNRESTRICTED',
    'DENY_LIST',
    'ALLOW_LIST'
)),
    CONSTRAINT ck_article_document_state CHECK
(
(
    state =
    'ACTIVE'
    AND
    deleted_at
    IS
    NULL
) OR
(
    state =
    'TRASHED'
    AND
    deleted_at
    IS
    NOT
    NULL
))
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin COMMENT='文章正式头；正文由固定修订持有';

CREATE TABLE IF NOT EXISTS arte_article_revision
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
    revision_no bigint NOT NULL,
    document_schema varchar
(
    48
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    digest_version varchar
(
    48
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    converter_version varchar
(
    48
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    canonical_json longtext NOT NULL COMMENT '规范 UTF-8 JSON 字节；不使用会改写序列化的 MySQL JSON 存储',
    markdown longtext NULL COMMENT '固定转换器派生值，允许尚未生成',
    plain_text longtext NULL COMMENT '固定转换器派生值，允许尚未生成',
    content_digest char
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    metadata_snapshot json NOT NULL COMMENT '当时的标题、摘要、封面及显示元信息',
    origin_kind varchar
(
    24
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    origin_ref json NULL COMMENT '固定来源引用，不复制费用或凭据',
    created_by varchar
(
    256
) NOT NULL,
    created_at datetime
(
    6
) NOT NULL,
    PRIMARY KEY
(
    article_id,
    revision_no
),
    UNIQUE KEY uk_article_revision_scope
(
    tenant_id,
    workspace_id,
    article_id,
    revision_no
),
    CONSTRAINT fk_article_revision_document FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
)
    REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
),
    CONSTRAINT ck_article_revision_number CHECK
(
    revision_no
    BETWEEN
    1
    AND
    9007199254740991
),
    CONSTRAINT ck_article_revision_json CHECK
(
    JSON_VALID
(
    canonical_json
) AND OCTET_LENGTH
(
    canonical_json
) <= 2097152)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin COMMENT='不可变正式修订，完整快照与历史恢复权威';

CREATE TABLE IF NOT EXISTS arte_article_draft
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
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject_id varchar
(
    256
) NOT NULL COMMENT '仅该稳定主体可访问；仍须当前正文资格',
    editor_instance varchar
(
    256
) NOT NULL,
    base_revision bigint NOT NULL,
    base_article_version bigint NOT NULL,
    draft_revision bigint NOT NULL,
    document_schema varchar
(
    48
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    digest_version varchar
(
    48
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    canonical_json longtext NOT NULL,
    digest char
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state varchar
(
    16
) NOT NULL,
    created_at datetime
(
    6
) NOT NULL,
    updated_at datetime
(
    6
) NOT NULL,
    PRIMARY KEY
(
    id
),
    UNIQUE KEY uk_article_draft_scope
(
    tenant_id,
    workspace_id,
    id
),
    KEY idx_article_draft_owner
(
    subject_id,
    state,
    updated_at,
    id
),
    CONSTRAINT fk_article_draft_base FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id,
    base_revision
)
    REFERENCES arte_article_revision
(
    tenant_id,
    workspace_id,
    article_id,
    revision_no
),
    CONSTRAINT ck_article_draft_version CHECK
(
    draft_revision
    BETWEEN
    0
    AND
    9007199254740991
    AND
    base_article_version
    BETWEEN
    0
    AND
    9007199254740991
),
    CONSTRAINT ck_article_draft_state CHECK
(
    state
    IN
(
    'EDITING',
    'COMMITTED',
    'DISCARDED'
)),
    CONSTRAINT ck_article_draft_json CHECK
(
    JSON_VALID
(
    canonical_json
) AND OCTET_LENGTH
(
    canonical_json
) <= 2097152)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin COMMENT='显式私有分支，不写正式索引';

CREATE TABLE IF NOT EXISTS arte_article_location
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
    folder_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NULL,
    sort_rank bigint NOT NULL,
    version bigint NOT NULL,
    updated_at datetime
(
    6
) NOT NULL,
    PRIMARY KEY
(
    tenant_id,
    workspace_id,
    article_id
),
    KEY idx_article_location_folder
(
    tenant_id,
    workspace_id,
    folder_id,
    sort_rank,
    article_id
),
    CONSTRAINT fk_article_location_document FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id
)
    REFERENCES arte_article_document
(
    tenant_id,
    workspace_id,
    id
),
    CONSTRAINT fk_article_location_folder FOREIGN KEY
(
    tenant_id,
    workspace_id,
    folder_id
)
    REFERENCES arte_article_folder
(
    tenant_id,
    workspace_id,
    id
),
    CONSTRAINT ck_article_location_version CHECK
(
    version
    BETWEEN
    0
    AND
    9007199254740991
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin COMMENT='同空间一个主位置，NULL 表示根目录';

CREATE TABLE IF NOT EXISTS arte_article_revision_checkpoint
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
    article_id varchar
(
    64
) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision_no bigint NOT NULL,
    name varchar
(
    100
) NOT NULL,
    created_by varchar
(
    256
) NOT NULL,
    version bigint NOT NULL,
    created_at datetime
(
    6
) NOT NULL,
    updated_at datetime
(
    6
) NOT NULL,
    PRIMARY KEY
(
    id
),
    UNIQUE KEY uk_article_checkpoint_scope
(
    tenant_id,
    workspace_id,
    id
),
    KEY idx_article_checkpoint_document
(
    tenant_id,
    workspace_id,
    article_id,
    created_at,
    id
),
    CONSTRAINT fk_article_checkpoint_revision FOREIGN KEY
(
    tenant_id,
    workspace_id,
    article_id,
    revision_no
)
    REFERENCES arte_article_revision
(
    tenant_id,
    workspace_id,
    article_id,
    revision_no
),
    CONSTRAINT ck_article_checkpoint_version CHECK
(
    version
    BETWEEN
    0
    AND
    9007199254740991
)
    ) ENGINE=InnoDB ROW_FORMAT= DYNAMIC DEFAULT CHARSET=utf8mb4 COLLATE =utf8mb4_bin COMMENT='命名版本指针，不复制正文';
