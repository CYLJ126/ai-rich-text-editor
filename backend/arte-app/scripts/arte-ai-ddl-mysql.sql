-- App-owned model and assistant schema for a fresh database.
SET NAMES utf8mb4;

-- section: default-tool-publication
CREATE TABLE arte_ai_tool_publication_seed
(
    tool_id      VARCHAR(256) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    tool_version VARCHAR(256) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    review       JSON                                               NOT NULL,
    PRIMARY KEY (tool_id, tool_version)
) ENGINE=InnoDB COMMENT='全新部署的默认工具发布清单，由后端启动时校验并记录正式发布';

-- section: model-resource
-- Batch 3.2: public workspace and ACL DDL first; no automatic migration or ownership inference.
-- Sources and exact references remain immutable. No execution/account/credential data is moved.
SET NAMES utf8mb4;
SET
time_zone = '+00:00';
CREATE TABLE arte_ai_model_resource
(
    resource_key char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '租户 ID、model 资源类型及资源 ID 经长度前缀编码后的 SHA-256 摘要，用作物理主键；读取时仍核对完整资源身份',
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '模型管理资源所属租户 ID，与资源引用、主空间及载荷中的归属一致',
    resource_id  varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '服务器生成的稳定模型管理资源 ID；独立于 bindingRef，新发布版本沿用原资源身份及 ACL',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '模型固定管理空间；空间模型亦为归属空间，租户模型真实归属取载荷 ownership，使用范围另行授权',
    payload      longtext                                               NOT NULL COMMENT '模型管理元数据的固定结构 JSON：资源引用、归属、名称、创建者、状态、绑定族、版本及创建时间；不含凭据明文或预算账本',
    version      bigint                                                 NOT NULL COMMENT '管理资源乐观锁版本，初始为 0；关联新发布版本或停用时递增，通过 CAS 更新，与公共 ACL 版本独立',
    PRIMARY KEY (resource_key),
    CHECK (version >= 0),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id)
) ENGINE=InnoDB COMMENT='稳定模型管理资源：保存空间归属及当前管理状态，创建者、凭据责任与执行归属分别处理';

CREATE TABLE arte_ai_model_version
(
    binding_key     char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '租户 ID 与精确 bindingRef 经长度前缀编码后的 SHA-256 摘要；保证同租户同一发布引用仅映射到一个管理资源',
    resource_key    char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '关联的稳定模型管理资源身份摘要；同一资源可关联绑定族的多个精确发布版本',
    tenant_id       varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '映射所属租户 ID；不同租户可经各自明确授权关联同一固定发布引用',
    binding_id      varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '精确发布引用中的 binding 标识，关联后须属于管理资源已确定的绑定族，不作为管理资源 ID',
    binding_version varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT 'binding 的不可变字符串版本，与 binding_id 共同定位精确发布内容；不解析 latest 或覆盖旧版本',
    snapshot_digest char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '资源身份、发布内容摘要、来源、目录修订、releaseRef、关联主体及时间的 SHA-256 摘要；读取时核验历史快照完整性',
    payload         longtext                                               NOT NULL COMMENT '不可变版本关联的固定结构 JSON：资源引用、绑定及连接和费率快照、来源、明确目录修订、发布标识、关联主体及时间；仅含凭据引用',
    PRIMARY KEY (binding_key),
    KEY             ix_ai_model_versions(resource_key,binding_key),
    FOREIGN KEY (resource_key) REFERENCES arte_ai_model_resource (resource_key),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id)
) ENGINE=InnoDB COMMENT='模型精确发布版本映射：保留不可变关联及快照，新版本共享稳定管理资源和公共 ACL';

CREATE TABLE arte_ai_model_definition_source
(
    definition_key     char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '定义类型、ID 及精确版本经长度前缀编码后的 SHA-256 摘要；全局唯一，读取冲突行时核对原始元组',
    definition_type    varchar(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin  NOT NULL COMMENT '已登记定义类型；首批为模型 binding 及其 capability、connection、rate 依赖',
    definition_id      varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '发布定义的原始 ID，与类型及版本共同确定内容身份，不代表资源归属或使用授权',
    definition_version varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '发布定义的精确字符串版本；同一精确引用不得被不同内容覆盖',
    source int NOT NULL COMMENT '已登记的内容权威来源：0 FIXED 固定部署定义，1 DATABASE 数据库已发布定义，2 PERSONAL 历史个人发布，3 RESOURCE 实际模型资源发布；相同依赖保留原权威',
    content_digest     char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '该定义规范化内容的 SHA-256 摘要；能力特性集合排序、数值归一化，用于拒绝同一精确引用的内容冲突',
    PRIMARY KEY (definition_key),
    CONSTRAINT ck_ai_model_definition_source CHECK (source >= 0 AND source <= 3)
) ENGINE=InnoDB COMMENT='模型发布定义来源登记：固定精确引用的内容权威及摘要，不直接授予模型、凭据或预算权限';

-- section: model-acl-scope
-- Batch 3.3. Apply public workspace, public ACL and model resource migrations before this script.
-- Deploy on every API/Worker node before explicitly activating a scope; no automatic backfill or source switch.
SET NAMES utf8mb4;
SET
time_zone = '+00:00';
CREATE TABLE arte_ai_model_acl_scope
(
    scope_key    char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '租户和空间 ID 经长度前缀编码后的 SHA-256 摘要；读取时核对原始范围',
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '明确迁移的执行租户；不改写历史 ExecutionOwner',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '明确迁移的执行空间；没有记录才沿用旧授权，不能删除记录回退',
    payload      longtext                                               NOT NULL COMMENT '封闭迁移清单 JSON：范围、单一配置来源、精确 binding 集合、版本、变更主体和时间；空模型集合表示全部拒绝',
    version      bigint                                                 NOT NULL COMMENT '迁移清单版本，首次为 1；后续更新通过 CAS 递增，不提供取消迁移或回退 LEGACY 接口',
    PRIMARY KEY (scope_key),
    CHECK (version >= 1),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id)
) ENGINE=InnoDB COMMENT='模型公共 ACL 迁移权威：按执行空间明确切换，已迁移范围禁止旧 Grant 兜底';

-- section: model-draft
-- M2 全新数据草稿与凭据：在模型资源及公共 ACL 后安装；不回填或自动启用运行模型。
SET NAMES utf8mb4;
CREATE INDEX idx_model_resource_workspace ON arte_ai_model_resource (tenant_id, workspace_id, resource_key);
CREATE TABLE arte_ai_model_draft
(
    resource_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '稳定模型资源身份摘要，与模型资源表主键一致；关联租户、model 资源类型及资源 ID，不作为授权依据',
    version      BIGINT                                         NOT NULL COMMENT '草稿乐观锁版本，首次保存为 1，后续保存通过 CAS 递增；独立于模型管理版本、发布版本和凭据版本',
    payload LONGTEXT NOT NULL COMMENT '草稿固定结构 JSON：资源引用、租户及主空间范围、名称、精确 planRef、受信方案快照、收紧的上下文与输出上限、版本及更新时间；不含密钥或已发布定义',
    PRIMARY KEY (resource_key),
    CHECK (version >= 1),
    CONSTRAINT fk_model_draft_resource FOREIGN KEY (resource_key) REFERENCES arte_ai_model_resource (resource_key)
) ENGINE=InnoDB COMMENT='实际模型配置草稿：保存待验证和发布的配置，修改草稿不覆盖已有发布或自动授予执行资格';

CREATE TABLE arte_ai_model_credential
(
    resource_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联的稳定模型资源身份摘要；每个实际模型保存一份当前凭据记录，凭据种类、归属与责任分别核验',
    version      BIGINT                                         NOT NULL COMMENT '凭据乐观锁版本，首次提供为 1，替换或首次撤销通过 CAS 递增；用于绑定加密附加认证数据及使旧验证结果失效',
    payload      LONGTEXT                                       NOT NULL COMMENT '凭据固定结构 JSON：资源及空间范围、SecretRef、责任主体、加密密钥 ID、带算法版本前缀的 SM4-GCM 密文、固定凭据种类、撤销标记、版本及更新时间；不保存明文，撤销后密文为空',
    PRIMARY KEY (resource_key),
    CHECK (version >= 1),
    CONSTRAINT fk_model_credential_resource FOREIGN KEY (resource_key) REFERENCES arte_ai_model_resource (resource_key)
) ENGINE=InnoDB COMMENT='实际模型加密凭据：独立记录提供者维护责任及当前凭据代次，不因模型分享或空间治理角色自动转交维护资格';

CREATE TABLE arte_ai_model_validation
(
    id           VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '服务器生成的验证请求 ID，用于原子领取、完成及结果查询；不作为访问令牌或模型执行 ID',
    resource_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '本次验证关联的稳定模型资源身份摘要；同一模型可以保留多次独立验证记录',
    version      BIGINT                                                 NOT NULL COMMENT '验证记录乐观锁版本，登记 PENDING 时为 0，领取、完成或标记失效时通过 CAS 递增',
    payload LONGTEXT NOT NULL COMMENT '验证固定结构 JSON：请求 ID、资源及空间范围、请求主体、草稿与凭据版本、精确 planRef、完整方案摘要、连接摘要、状态及安全结果码、处理期限、检查时间和版本；不含密钥或远端响应正文',
    PRIMARY KEY (id),
    CHECK (version >= 0),
    KEY          idx_model_validation_resource(resource_key),
    CONSTRAINT fk_model_validation_resource FOREIGN KEY (resource_key) REFERENCES arte_ai_model_resource (resource_key)
) ENGINE=InnoDB COMMENT='实际模型连接验证记录：耐久保存受理、领取、完成及失效状态，同键重试不重复已领取探测，验证成功不自动发布';

-- section: model-publication
-- M2 全新数据安装：公共空间、ACL、模型资源、草稿和凭据 DDL 后执行；不运行旧 PERSONAL 来源迁移。
CREATE TABLE arte_ai_model_publication
(
    binding_key  char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '租户与精确 bindingRef 的不可逆索引键，与模型版本行一致',
    scope_key    char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '租户及主空间的不可逆索引键，限定运行目录范围',
    resource_key char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '关联稳定模型资源索引键，历史版本共用原身份及 ACL',
    digest       char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '不可变发布附加证据的规范 JSON SHA-256 摘要，读取时核验',
    payload      longtext                                       NOT NULL COMMENT '固定绑定、精确 planRef、方案与连接摘要、审核目录修订、草稿及凭据代次、凭据种类、验证 ID、输出上限及发布者时间；不含明文或密文密钥',
    PRIMARY KEY (binding_key),
    KEY          ix_model_publication_scope(scope_key,binding_key),
    KEY          ix_model_publication_resource(resource_key,binding_key),
    FOREIGN KEY (binding_key) REFERENCES arte_ai_model_version (binding_key),
    FOREIGN KEY (resource_key) REFERENCES arte_ai_model_resource (resource_key)
) ENGINE=InnoDB COMMENT='实际模型不可变发布证据：供同空间目录及凭据用途门控使用，不创建预算或调用';

-- section: model-sharing
-- 第四批：显式安装后启用 model-sharing；不回填旧模型，不转交个人密钥用途。
CREATE UNIQUE INDEX ux_ai_model_resource_tenant ON arte_ai_model_resource (resource_key, tenant_id);
CREATE TABLE arte_ai_model_sharing
(
    resource_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '稳定租户模型摘要',
    tenant_id    VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '模型所属租户',
    version      BIGINT                                                 NOT NULL COMMENT '范围及凭据用途 CAS 版本',
    payload      LONGTEXT                                               NOT NULL COMMENT '管理空间、使用空间、凭据代次和绑定成员代次的消费者；无密钥',
    PRIMARY KEY (resource_key),
    UNIQUE (resource_key, tenant_id),
    CHECK (version >= 0),
    FOREIGN KEY (resource_key, tenant_id) REFERENCES arte_ai_model_resource (resource_key, tenant_id),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id)
) ENGINE=InnoDB COMMENT='租户模型独立使用范围与租户凭据用途';

CREATE TABLE arte_ai_model_use_scope
(
    resource_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '模型摘要',
    tenant_id    VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '与模型归属相同的租户',
    workspace_id VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '明确允许使用的空间',
    PRIMARY KEY (resource_key, workspace_id),
    KEY          ix_model_use_target(tenant_id,workspace_id,resource_key),
    FOREIGN KEY (resource_key, tenant_id) REFERENCES arte_ai_model_sharing (resource_key, tenant_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id)
) ENGINE=InnoDB COMMENT='运行候选索引，仍核验 ACL 和凭据用途';

-- section: model-egress-policy
-- auto-generated definition
create table arte_ai_model_egress_policy
(
    id      int      not null comment '平台策略固定标识 1'
        primary key,
    version bigint   not null comment '出口策略版本，保存时递增',
    payload longtext not null comment '规范化的精确 origin JSON 数组',
    check ((`id` = 1) and (`version` >= 0))
)
    comment '平台模型 HTTP 出口策略';


create table arte_ai_result_egress_policy
(
    provider_id varchar(64) character set ascii collate ascii_bin not null primary key comment '下载协议所属供应商',
    version bigint not null comment '下载策略版本，与模型 API 独立',
    payload longtext not null comment '精确 HTTPS origin JSON 数组，不含路径和签名',
    check (version >= 0)
) engine=InnoDB comment '平台模型结果下载出口策略';

-- section: assistant
-- AS1. Install after platform workspace and resource ACL tables.
CREATE TABLE arte_ai_assistant_resource
(
    assistant_id            CHAR(36) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL PRIMARY KEY COMMENT '助手唯一 ID，也是公共资源授权使用的资源 ID',
    tenant_id               VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户 ID',
    workspace_id            VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属工作空间 ID，与租户 ID 共同定位工作空间',
    chat_profile_id         CHAR(36) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '稳定的聊天配置 ID，与发布版本共同构成会话绑定的精确引用',
    state                   INT                                                    NOT NULL COMMENT '生命周期状态，0 为草稿（DRAFT），1 为已发布（ACTIVE），2 为已停用（DISABLED）',
    current_release_version BIGINT NULL COMMENT '当前发布版本号，首次发布前为空，停用后保留原值',
    version                 BIGINT                                                 NOT NULL COMMENT '助手资源的乐观锁版本号，用于并发更新校验',
    created_by              VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '创建助手的稳定主体 ID',
    created_at              DATETIME(6) NOT NULL COMMENT '创建时间，UTC，微秒精度',
    updated_by              VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '最近一次更新助手资源的稳定主体 ID',
    updated_at              DATETIME(6) NOT NULL COMMENT '最近一次更新助手资源的时间，UTC，微秒精度',
    UNIQUE KEY uk_ai_assistant_profile (chat_profile_id),
    KEY                     ix_ai_assistant_scope (tenant_id, workspace_id, assistant_id),
    KEY                     ix_ai_assistant_state (tenant_id, workspace_id, state, assistant_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (state BETWEEN 0 AND 2),
    CHECK (version >= 0 AND updated_at >= created_at),
    CHECK (current_release_version IS NULL OR current_release_version > 0),
    CHECK (state <> 1 OR current_release_version IS NOT NULL),
    CHECK (state <> 0 OR current_release_version IS NULL)
) ENGINE=InnoDB COMMENT='AI 助手资源，记录工作空间归属、生命周期和当前发布版本';

CREATE TABLE arte_ai_assistant_draft
(
    assistant_id       CHAR(36) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL PRIMARY KEY COMMENT '所属助手 ID，同一助手只保留一份当前草稿',
    draft_revision     BIGINT                                                 NOT NULL COMMENT '当前草稿修订号，从 1 开始递增，用于并发编辑与试用版本校验',
    display_name       VARCHAR(80)                                            NOT NULL COMMENT '草稿中的助手名称，可暂留空字符串',
    description        VARCHAR(500)                                           NOT NULL COMMENT '草稿中的助手用途说明，可暂留空字符串',
    system_instruction TEXT                                                   NOT NULL COMMENT '草稿中的工作指令，试用时由服务端组装为系统消息',
    expected_output    VARCHAR(1000)                                          NOT NULL COMMENT '草稿中的预期输出约定，试用时与工作指令共同组成系统消息',
    example_prompts    JSON                                                   NOT NULL COMMENT '按显示顺序保存的纯文本示例问题 JSON 数组，草稿可为空数组',
    updated_by         VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '最近一次保存草稿的稳定主体 ID',
    updated_at         DATETIME(6) NOT NULL COMMENT '最近一次保存草稿的时间，UTC，微秒精度',
    FOREIGN KEY (assistant_id) REFERENCES arte_ai_assistant_resource (assistant_id),
    CHECK (draft_revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 助手当前工作草稿，每个助手保留一份可编辑草稿';

CREATE TABLE arte_ai_assistant_trial
(
    trial_id            CHAR(36) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL PRIMARY KEY COMMENT '试用记录唯一 ID',
    assistant_id        CHAR(36) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '试用的助手 ID',
    draft_revision      BIGINT                                                 NOT NULL COMMENT '试用时锁定的草稿修订号',
    actor_id            VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '发起试用并持有本次执行的稳定主体 ID',
    idempotency_digest  CHAR(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '由试用操作、租户、空间、主体及原幂等键生成的摘要，用于定位原试用',
    request_digest      CHAR(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '试用请求及预算引用的摘要，用于校验同一幂等键下的请求是否一致',
    content_digest      CHAR(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '试用时固定的助手草稿内容摘要，用于发布时核验草稿一致性',
    context_snapshot_id VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '试用的上下文快照 ID，引用冻结的执行输入',
    invocation_id       VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '为试用预先分配的执行 ID，受理后用于查询执行状态、结果和费用',
    created_at          DATETIME(6) NOT NULL COMMENT '试用上下文快照的创建时间，UTC，微秒精度',
    UNIQUE KEY uk_ai_assistant_trial_owner (assistant_id, trial_id),
    UNIQUE KEY uk_ai_assistant_trial_request (idempotency_digest),
    UNIQUE KEY uk_ai_assistant_trial_invocation (invocation_id),
    KEY                 ix_ai_assistant_trial_revision (assistant_id, draft_revision, created_at, trial_id),
    FOREIGN KEY (assistant_id) REFERENCES arte_ai_assistant_resource (assistant_id),
    CHECK (draft_revision > 0)
) ENGINE=InnoDB COMMENT='AI 助手草稿试用记录，固定试用修订和执行引用，供原键恢复及发布校验';

CREATE TABLE arte_ai_assistant_release
(
    assistant_id          CHAR(36) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '所属助手 ID，与发布版本号共同标识一条发布记录',
    release_version       BIGINT                                                 NOT NULL COMMENT '助手发布版本号，在同一助手内从 1 开始递增',
    source_draft_revision BIGINT                                                 NOT NULL COMMENT '本次发布采用的草稿修订号，同一修订最多发布一次',
    trial_id              CHAR(36) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '通过发布校验的同助手成功试用记录 ID',
    schema_version        INT                                                    NOT NULL COMMENT '发布内容的结构版本号，用于解析兼容性',
    content_digest        CHAR(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '发布时固定的助手内容摘要，用于核验发布配置',
    published_by          VARCHAR(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '执行发布操作的稳定主体 ID',
    published_at          DATETIME(6) NOT NULL COMMENT '发布时间，UTC，微秒精度',
    display_name          VARCHAR(80)                                            NOT NULL COMMENT '发布时固定的助手名称，用于可用目录与会话摘要',
    description           VARCHAR(500)                                           NOT NULL COMMENT '发布时固定的助手用途说明，用于可用目录与会话摘要',
    system_instruction    TEXT                                                   NOT NULL COMMENT '发布时固定的工作指令，由服务端组装为会话的系统消息',
    expected_output       VARCHAR(1000)                                          NOT NULL COMMENT '发布时固定的预期输出约定，与工作指令共同组成系统消息',
    example_prompts       JSON                                                   NOT NULL COMMENT '发布时按显示顺序固定的纯文本示例问题 JSON 数组',
    PRIMARY KEY (assistant_id, release_version),
    UNIQUE KEY uk_ai_assistant_release_draft (assistant_id, source_draft_revision),
    FOREIGN KEY (assistant_id) REFERENCES arte_ai_assistant_resource (assistant_id),
    FOREIGN KEY (assistant_id, trial_id) REFERENCES arte_ai_assistant_trial (assistant_id, trial_id),
    CHECK (release_version > 0 AND source_draft_revision > 0 AND schema_version > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 助手不可变发布版本，保存试用证据及会话使用的固定配置';
