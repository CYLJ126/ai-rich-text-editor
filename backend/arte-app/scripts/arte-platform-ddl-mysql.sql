-- Platform schema for a fresh database.
SET NAMES utf8mb4;

-- section: identity
-- 第一批：只新增身份映射。部署前执行；应用不会自动执行 DDL 或回填。
-- 连接／会话时区统一 UTC；external_created_at 原样保留旧账户 create_time 以检测主键复用。
CREATE TABLE arte_platform_principal_identity
(
    subject_id          varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '稳定主体标识，不随账号改名变化，退休后不可重新绑定',
    provider            varchar(96) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '身份来源标识，如 arte-rbac',
    external_user_id    varchar(64) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '来源系统账号主键，当前为十进制字符串，与身份来源联合唯一',
    external_created_at datetime(6) NOT NULL COMMENT '来源账号原始创建时间，原样保留 create_time，用于检测账号主键复用',
    created_at          datetime(6) NOT NULL COMMENT '身份映射创建时间，统一使用 UTC',
    retired_at          datetime(6) NULL COMMENT '身份映射退休时间，统一使用 UTC；NULL 表示未退休，退休后保留关联并禁止重新绑定',
    version             bigint                                                 NOT NULL DEFAULT 0 COMMENT '乐观锁版本号，初始为 0，退休更新时递增',
    PRIMARY KEY (subject_id),
    UNIQUE KEY uk_platform_external_identity (provider, external_user_id),
    CONSTRAINT ck_platform_identity_version CHECK (version >= 0),
    CONSTRAINT ck_platform_identity_retired CHECK (retired_at IS NULL OR retired_at >= created_at)
) ENGINE=InnoDB COMMENT='既有账户与稳定主体的不可变关联';

-- section: workspace
-- Batch 2: MySQL 8+, InnoDB. Apply identity DDL first, then this file once through deployment migrations.
-- No automatic DDL or legacy resource backfill. All connections use UTC.
-- Tenant/workspace times and membership scan keys use UTC DATETIME(6); application truncates new values before persistence.
-- Historical audit/outbox occurrence pairs retain original nanoseconds; their JSON is not rewritten.
-- Policy rules, favorites, receipts and events use fixed versioned JSON structures, never executable scripts or Java type names.
-- IDs use case sensitive utf8mb4_bin; platform identifiers reject leading/trailing whitespace.
SET NAMES utf8mb4;
SET
time_zone = '+00:00';

CREATE TABLE arte_platform_tenant
(
    id                  varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '租户唯一 ID',
    name                varchar(100)                                           NOT NULL COMMENT '租户显示名称',
    type                int                                                    NOT NULL COMMENT '租户类型：0 个人，1 组织',
    personal_subject_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '个人租户关联的稳定主体 ID；组织租户为空，每个主体最多一个个人租户',
    state               int                                                    NOT NULL COMMENT '租户状态：0 正常，1 停用，2 关闭处理中',
    created_by          varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '创建人稳定主体 ID，仅用于审计，不代表资源归属或权限',
    version             bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    auth_epoch          bigint                                                 NOT NULL COMMENT '租户授权变更代次，非负；用于使旧授权缓存失效',
    created_at datetime(6) NOT NULL COMMENT 'UTC 微秒创建时间；应用写入前统一截断',
    updated_at datetime(6) NOT NULL COMMENT 'UTC 微秒更新时间；应用写入前统一截断',
    PRIMARY KEY (id),
    UNIQUE KEY uk_platform_personal_tenant(personal_subject_id),
    CONSTRAINT ck_platform_tenant_time CHECK (updated_at >= created_at),
    CHECK (version >= 0 AND auth_epoch >= 0),
    CHECK ((type = 0 AND personal_subject_id IS NOT NULL) OR (type = 1 AND personal_subject_id IS NULL)),
    FOREIGN KEY (personal_subject_id) REFERENCES arte_platform_principal_identity (subject_id)
) ENGINE=InnoDB COMMENT='平台租户：个人或组织的治理与资源隔离边界';

CREATE TABLE arte_platform_workspace
(
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户 ID',
    id           varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '工作空间唯一 ID',
    name         varchar(100)                                           NOT NULL COMMENT '工作空间显示名称',
    description  varchar(1000)                                          NOT NULL COMMENT '工作空间描述',
    state        int                                                    NOT NULL COMMENT '工作空间状态：0 正常，1 已归档，2 关闭处理中，3 已软删除',
    created_by   varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '创建人稳定主体 ID，仅用于审计，不代表资源归属或权限',
    version      bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    auth_epoch   bigint                                                 NOT NULL COMMENT '空间授权变更代次，非负；用于使旧授权缓存失效',
    created_at datetime(6) NOT NULL COMMENT 'UTC 微秒创建时间；应用写入前统一截断',
    updated_at datetime(6) NOT NULL COMMENT 'UTC 微秒更新时间；应用写入前统一截断',
    PRIMARY KEY (id),
    UNIQUE KEY uk_platform_workspace_scope(tenant_id,id),
    UNIQUE KEY uk_platform_workspace_created_at(tenant_id,id,created_at),
    KEY        ix_platform_workspace_scan(created_at DESC,tenant_id,id),
    CHECK (version >= 0 AND auth_epoch >= 0),
    CONSTRAINT ck_platform_workspace_time CHECK (updated_at >= created_at),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id)
) ENGINE=InnoDB COMMENT='平台工作空间：资源归属、协作和空间策略的边界';

CREATE TABLE arte_platform_tenant_member
(
    id         varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '租户成员记录唯一 ID',
    tenant_id  varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户 ID',
    subject_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '稳定主体 ID，关联平台身份，不使用可变登录名',
    role       int                                                    NOT NULL COMMENT '租户治理角色：0 负责人，1 管理员，2 成员，3 访客；不隐式继承到空间',
    state      int                                                    NOT NULL COMMENT '成员状态：0 有效，1 已撤销；撤销后保留成员记录',
    generation bigint                                                 NOT NULL COMMENT '成员资格代次，非负；重新加入时递增，防止旧授权恢复生效',
    version    bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    PRIMARY KEY (id),
    UNIQUE KEY uk_platform_tenant_member(tenant_id,subject_id),
    KEY        ix_platform_tenant_member_subject(subject_id,tenant_id),
    CHECK (version >= 0 AND generation >= 0),
    FOREIGN KEY (subject_id) REFERENCES arte_platform_principal_identity (subject_id),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id)
) ENGINE=InnoDB COMMENT='平台租户成员：主体在租户内的治理角色和成员资格';

CREATE TABLE arte_platform_workspace_member
(
    id                     varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '空间成员记录唯一 ID',
    tenant_id              varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户 ID',
    workspace_id           varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属工作空间 ID，与租户 ID 共同确定空间范围',
    subject_id             varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '稳定主体 ID，关联平台身份，不使用可变登录名',
    subject_digest         char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '主体 ID 的 SHA-256 十六进制摘要，仅用于缩短导航索引；鉴权仍核对原主体 ID',
    workspace_created_at datetime(6) NOT NULL COMMENT '关联空间的不可变 UTC 微秒创建时间；联合外键保证扫描键一致',
    role                   int                                                    NOT NULL COMMENT '空间治理角色：0 负责人，1 管理员，2 成员，3 访客；不隐式授予私有正文读取权限',
    state                  int                                                    NOT NULL COMMENT '成员状态：0 有效，1 已撤销；撤销后保留成员记录',
    generation             bigint                                                 NOT NULL COMMENT '成员资格代次，非负；重新加入时递增，防止旧授权恢复生效',
    version                bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    PRIMARY KEY (id),
    UNIQUE KEY uk_platform_workspace_member(tenant_id,workspace_id,subject_id),
    KEY                    ix_platform_workspace_member_subject(subject_id,tenant_id,workspace_id),
    KEY                  ix_platform_workspace_member_scan(subject_digest,workspace_created_at DESC,tenant_id,workspace_id),
    CHECK (version >= 0 AND generation >= 0),
    FOREIGN KEY (subject_id) REFERENCES arte_platform_principal_identity (subject_id),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CONSTRAINT fk_platform_workspace_member_created_at FOREIGN KEY (tenant_id, workspace_id, workspace_created_at)
        REFERENCES arte_platform_workspace (tenant_id, id, created_at),
    FOREIGN KEY (tenant_id, subject_id) REFERENCES arte_platform_tenant_member (tenant_id, subject_id)
) ENGINE=InnoDB COMMENT='平台空间成员：主体在工作空间内的治理角色和成员资格';

CREATE TABLE arte_platform_tenant_policy
(
    personal_template_version bigint NULL COMMENT '创建时个人模板版本；旧政策／组织为空，后续治理保留来源',
    tenant_id                    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户 ID',
    rules                        longtext                                               NOT NULL COMMENT '租户策略规则 JSON，使用固定版本结构，不包含可执行脚本或 Java 类型名',
    members_may_create_workspace boolean                                                NOT NULL COMMENT '是否允许普通租户成员创建工作空间，仍须通过成员资格和基础授权检查',
    policy_schema_version        int                                                    NOT NULL COMMENT '策略 JSON 结构版本，正整数；不支持的版本拒绝处理',
    role_preset_version          int                                                    NOT NULL COMMENT '治理角色预设版本，正整数；不支持的版本拒绝处理',
    version                      bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    PRIMARY KEY (tenant_id),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id),
    CHECK (policy_schema_version >= 1 AND role_preset_version >= 1 AND version >= 0),
    CHECK (personal_template_version IS NULL OR personal_template_version >= 1)
) ENGINE=InnoDB COMMENT='平台租户策略：租户内空间和资源行为的策略上限';

CREATE TABLE arte_platform_workspace_policy
(
    tenant_id             varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户 ID',
    workspace_id          varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属工作空间 ID，与租户 ID 共同确定空间范围',
    rules                 longtext                                               NOT NULL COMMENT '空间策略规则 JSON，使用固定版本结构；不得突破租户策略上限',
    policy_schema_version int                                                    NOT NULL COMMENT '策略 JSON 结构版本，正整数；不支持的版本拒绝处理',
    role_preset_version   int                                                    NOT NULL COMMENT '治理角色预设版本，正整数；不支持的版本拒绝处理',
    version               bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (policy_schema_version >= 1 AND role_preset_version >= 1 AND version >= 0)
) ENGINE=InnoDB COMMENT='平台空间策略：受租户策略上限约束的空间资源行为规则';

CREATE TABLE arte_platform_workspace_preference
(
    subject_id           varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '稳定主体 ID，关联平台身份，不使用可变登录名',
    default_tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '系统初始化的默认个人空间所属租户 ID，用户偏好更新不可修改',
    default_workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '系统初始化的默认个人空间 ID，用户偏好更新不可修改',
    startup_tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '用户指定启动空间的租户 ID；未指定时为空，与启动空间 ID 同时设置或清空',
    startup_workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '用户指定启动空间 ID；仅为偏好，使用时重新校验访问资格',
    last_tenant_id       varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '最近使用空间的租户 ID；尚无记录时为空，与最近空间 ID 同时设置或清空',
    last_workspace_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '最近使用空间 ID；仅为偏好，使用时重新校验访问资格',
    favorites            longtext                                               NOT NULL COMMENT '收藏空间集合 JSON，固定 scopes 结构，每项包含租户和空间 ID；不授予访问资格',
    version              bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    PRIMARY KEY (subject_id),
    UNIQUE KEY uk_platform_default_workspace(default_workspace_id),
    FOREIGN KEY (subject_id) REFERENCES arte_platform_principal_identity (subject_id),
    FOREIGN KEY (default_tenant_id, default_workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (version >= 0),
    CHECK ((startup_tenant_id IS NULL AND startup_workspace_id IS NULL) OR
           (startup_tenant_id IS NOT NULL AND startup_workspace_id IS NOT NULL)),
    CHECK ((last_tenant_id IS NULL AND last_workspace_id IS NULL) OR
           (last_tenant_id IS NOT NULL AND last_workspace_id IS NOT NULL))
) ENGINE=InnoDB COMMENT='平台用户空间偏好：默认、启动、最近使用及收藏空间';

CREATE TABLE arte_platform_command
(
    operation_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '操作唯一 ID，用于关联命令回执、审计和事件',
    identity_digest char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '操作者、租户、空间、命令类型及幂等键的 SHA-256 摘要；空范围参与编码',
    actor_id        varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '命令实际操作者的稳定主体 ID',
    tenant_id       varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '命令所属租户 ID；无租户范围的命令为空',
    workspace_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '命令所属空间 ID；无空间范围的命令为空',
    command_type    varchar(96)                                            NOT NULL COMMENT '命令类型标识，与操作者、范围及幂等键共同确定命令身份',
    operation_key   varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '请求幂等键，按操作者、范围和命令类型隔离',
    request_digest  varchar(256)                                           NOT NULL COMMENT '规范化请求摘要，用于拒绝同一幂等键提交不同请求内容',
    result_schema   varchar(96)                                            NOT NULL COMMENT '结果结构标识，须为服务端支持的版本化结构，不是 Java 类名',
    receipt         longtext                                               NOT NULL COMMENT '命令回执 JSON，固定结构保存完整命令身份、请求摘要及结果等信息，不含凭据',
    version         bigint                                                 NOT NULL COMMENT '乐观锁版本号，非负；更新时用于版本比较',
    PRIMARY KEY (operation_id),
    UNIQUE KEY uk_platform_command_identity(identity_digest),
    CHECK (version >= 0)
) ENGINE=InnoDB COMMENT='平台命令回执：命令幂等、防重复执行及结果重放';

CREATE TABLE arte_platform_outbox
(
    id            varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '事件唯一 ID，用于发布和消费幂等去重',
    event_type    varchar(96)                                            NOT NULL COMMENT '公共事件类型标识',
    event         longtext                                               NOT NULL COMMENT '公共事件 JSON，使用固定版本结构，仅包含允许公开的元数据，不含正文或凭据',
    occurred_sec  bigint                                                 NOT NULL COMMENT '事件发生时间的 Unix 秒数，与 occurred_nano 配对',
    occurred_nano int                                                    NOT NULL COMMENT '事件发生时间的秒内纳秒数，范围 0 至 999999999',
    state         int                                                    NOT NULL COMMENT '发布状态：0 待发布，1 租约领取中，2 已发布到 Redis；已发布不代表已消费',
    attempts      bigint                                                 NOT NULL COMMENT '累计领取次数，初始为 0，每次领取递增',
    available_at  datetime(6) NULL COMMENT 'UTC 下次可领取时间：待发布时为重试时间，领取中为租约到期时间，已发布为空',
    lease_token   varchar(36) NULL COMMENT '当前领取租约令牌，确认或重试时比较，防止过期发布者修改记录',
    published_at  datetime(6) NULL COMMENT 'Redis 接收事件并确认后记录的 UTC 发布时间，尚未确认时为空',
    PRIMARY KEY (id),
    KEY           ix_platform_outbox_ready(available_at,id),
    CHECK (state >= 0 AND state <= 2 AND attempts >= 0)
) ENGINE=InnoDB COMMENT='平台事务事件发件箱：与业务事务同库提交，租约领取并发布到 Redis';

CREATE TABLE arte_platform_audit
(
    id               varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '审计记录唯一 ID',
    actor_subject_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '实际操作者的稳定主体 ID',
    tenant_id        varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '操作范围的租户 ID；无租户范围时为空',
    workspace_id     varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '操作范围的空间 ID；无空间范围时为空',
    action           varchar(96)                                            NOT NULL COMMENT '审计动作标识',
    operation_id     varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '关联操作 ID，对应命令回执及相关事件',
    reason           varchar(1000)                                          NOT NULL COMMENT '操作原因或审计说明',
    occurred_sec     bigint                                                 NOT NULL COMMENT '操作发生时间的 Unix 秒数，与 occurred_nano 配对',
    occurred_nano    int                                                    NOT NULL COMMENT '操作发生时间的秒内纳秒数，范围 0 至 999999999',
    details          json                                                   NULL COMMENT '操作类型定义的结构化详情',
    PRIMARY KEY (id),
    KEY              ix_platform_audit_operation(operation_id),
    KEY              ix_platform_audit_scope(tenant_id,workspace_id)
) ENGINE=InnoDB COMMENT='平台操作审计：记录实际操作者、操作范围及关联命令';

-- section: personal-policy-template
-- Create the personal policy template and release pointer after the platform tables.
-- Revisions are append-only deployment artifacts. Runtime account only needs SELECT on these two tables.
CREATE TABLE arte_platform_personal_policy_template
(
    version                      bigint       NOT NULL COMMENT '模板修订版本，正整数；发布时递增，与租户政策版本相互独立',
    rules                        longtext     NOT NULL COMMENT '政策规则 JSON，使用固定版本结构；空白名单表示禁止，不包含可执行脚本或 Java 类型名',
    members_may_create_workspace boolean      NOT NULL COMMENT '是否允许新租户的普通成员创建工作空间，仍须通过成员资格和授权检查',
    policy_schema_version        int          NOT NULL COMMENT '政策规则 JSON 的结构版本，正整数；应用不支持的版本拒绝用于初始化',
    role_preset_version          int          NOT NULL COMMENT '治理角色预设版本，正整数；应用不支持的版本拒绝用于初始化',
    published_by                 varchar(256) NOT NULL COMMENT '发布该修订的部署操作者标识，仅用于记录发布来源，不授予租户或空间权限',
    published_at timestamp(6) NOT NULL COMMENT '模板修订发布时显式写入的时间，微秒精度',
    PRIMARY KEY (version),
    CHECK (version >= 1 AND policy_schema_version >= 1 AND role_preset_version >= 1)
) ENGINE=InnoDB COMMENT='新个人租户政策模板：不可变历史修订，只由部署发布';

CREATE TABLE arte_platform_personal_policy_template_head
(
    id      int    NOT NULL COMMENT '唯一发布指针的固定主键，值必须为 1',
    version bigint NOT NULL COMMENT '当前发布的模板修订版本，关联模板历史修订；仅供后续新建个人租户使用',
    PRIMARY KEY (id),
    CHECK (id = 1),
    FOREIGN KEY (version) REFERENCES arte_platform_personal_policy_template (version)
) ENGINE=InnoDB COMMENT='个人政策模板当前发布指针，发布与新租户初始化互斥';

-- section: resource-acl
-- Public resource ACL batch 1. Apply workspace DDL first. Run once through deployment migrations.
-- No startup DDL, backfill, model mapping or authorization source switch.
-- Digests bound physical indexes; original identities remain in checked columns/payloads.
SET NAMES utf8mb4;
SET
time_zone = '+00:00';
CREATE TABLE arte_platform_resource_access
(
    resource_key  char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '租户 ID、资源类型及资源 ID 经长度前缀编码后的 SHA-256 摘要，用作物理主键；读取时仍核对原始资源身份',
    tenant_id     varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '资源所属租户 ID，与领域权威归属及载荷一致',
    resource_type varchar(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin  NOT NULL COMMENT '受信资源类型标识，如 model；用于定位资源及匹配动作定义，不直接授予权限',
    resource_id   varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '领域资源的稳定 ID，与租户 ID、资源类型共同确定资源身份',
    workspace_id  varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '资源归属空间 ID；空间归属资源必填，租户级资源为空；须与领域权威归属一致',
    payload       longtext                                               NOT NULL COMMENT '资源 ACL 根记录的封闭 JSON：资源引用、归属、访问模式及 ACL 版本；不含正文、凭据或可执行策略',
    acl_version   bigint                                                 NOT NULL COMMENT 'ACL 乐观锁版本号，初始为 0；授权或访问模式变更时递增，通过 CAS 防止并发覆盖',
    PRIMARY KEY (resource_key),
    CHECK (acl_version >= 0),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id)
) ENGINE=InnoDB COMMENT='公共资源 ACL 根：保存资源归属镜像、访问模式及授权版本，不直接表示某个主体具有权限';

CREATE TABLE arte_platform_resource_grant
(
    id                     varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '授权记录唯一 ID；一条记录表达一个目标的单个允许动作，撤销后保留历史',
    resource_key           char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '被授权资源的身份摘要，关联 ACL 根；读取时核对载荷中的完整资源引用',
    source_identity_digest char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '资源、动作、来源及来源操作 ID、目标范围及适用成员代次的 SHA-256 摘要；同来源授权防重，不覆盖其他独立来源',
    payload                longtext                                               NOT NULL COMMENT '授权记录的封闭 JSON：资源、目标、成员代次、动作、状态、期限、来源、来源操作 ID、签发主体、创建时间及版本；不使用 Java 类名多态',
    version                bigint                                                 NOT NULL COMMENT '授权记录乐观锁版本号，初始为 0；撤销时递增并通过 CAS 更新，不允许复活已撤销记录',
    PRIMARY KEY (id),
    UNIQUE KEY uk_platform_resource_grant_source(source_identity_digest),
    KEY                    ix_platform_resource_grants(resource_key,id),
    CHECK (version >= 0),
    FOREIGN KEY (resource_key) REFERENCES arte_platform_resource_access (resource_key)
) ENGINE=InnoDB COMMENT='公共资源允许授权：独立保存各来源的动作授权，实际访问仍校验成员资格、政策、期限及领域条件';

-- section: workspace-lifecycle
-- 工作空间归档/保留型关闭。先安装工作空间基础表；不自动执行、不物理删除历史数据。
-- auto-generated definition
create table arte_platform_workspace_closure
(
    id           varchar(256) collate utf8mb4_bin not null comment '与受理命令回执一致的关闭操作 ID'
        primary key,
    tenant_id    varchar(256) collate utf8mb4_bin not null comment '固定租户',
    workspace_id varchar(256) collate utf8mb4_bin not null comment '固定空间',
    state        int                              not null comment '0 待处理，1 处理中，2 等待证据，3 完成，4 失败',
    version      bigint                           not null comment '关闭操作 CAS 版本',
    updated_at   datetime(6)                      not null comment '最近推进时间，UTC',
    payload      longtext                         not null comment '封闭关闭操作 JSON，不含正文或凭据',
    constraint uk_platform_closure_scope
        unique (tenant_id, workspace_id),
    constraint arte_platform_workspace_closure_ibfk_1
        foreign key (tenant_id, workspace_id) references arte_platform_workspace (tenant_id, id),
    constraint ck_platform_closure_state
        check ((`state` between 0 and 4) and (`version` >= 0))
)
    comment '不可取消的工作空间关闭操作；软删除保留审计及账本';

create index ix_platform_closure_pending
    on arte_platform_workspace_closure (state, updated_at, id);


create table arte_platform_workspace_closure_work
(
    operation_id varchar(256) collate utf8mb4_bin not null comment '固定关闭操作',
    domain       varchar(96) collate utf8mb4_bin  not null comment '稳定领域标识',
    work_key     varchar(256) collate utf8mb4_bin not null comment '固定工作项',
    version      bigint                           not null comment '工作项 CAS 版本',
    fencing      bigint                           not null comment '持久递增的租约令牌，释放租约不归零',
    lease_until  datetime(6)                      null comment '当前租约截止时间，UTC',
    payload      longtext                         not null comment '工作项及最小阻塞信息的封闭 JSON',
    primary key (operation_id, domain, work_key),
    constraint arte_platform_workspace_closure_work_ibfk_1
        foreign key (operation_id) references arte_platform_workspace_closure (id),
    constraint ck_platform_closure_work_version
        check ((`version` >= 0) and (`fencing` >= 0))
)
    comment '关闭固定领域工作项；未知与失败不代表完成';

-- 执行后检查：
-- SHOW CREATE TABLE arte_platform_workspace_closure;
-- SHOW CREATE TABLE arte_platform_workspace_closure_work;

-- section: membership-invitation
-- C11 邀请表，依赖平台身份和工作空间表。
create table arte_platform_membership_invitation
(
    id                 varchar(256) collate utf8mb4_bin not null comment '邀请记录唯一标识'
        primary key,
    tenant_id          varchar(256) collate utf8mb4_bin not null comment '所属租户标识',
    workspace_id       varchar(256) collate utf8mb4_bin null comment '目标工作空间标识，NULL 表示仅邀请加入租户',
    target_subject_id  varchar(256) collate utf8mb4_bin not null comment '受邀账号的稳定主体标识',
    issued_by          varchar(256) collate utf8mb4_bin not null comment '发出邀请的稳定主体标识',
    role               int                              not null comment '接受后授予的角色，2 为成员，3 为访客，租户邀请只允许成员',
    state              int                              not null comment '邀请状态，0 为待接受，1 为已接受，2 为已撤销，3 为已过期，4 为已拒绝',
    expires_at         datetime(6)                      not null comment '邀请到期时间，统一使用 UTC',
    accepted_member_id varchar(256) collate utf8mb4_bin null comment '接受邀请后关联的成员记录标识，按邀请范围指向租户或空间成员',
    version            bigint                           not null comment '乐观锁版本号，邀请状态更新时递增',
    constraint arte_platform_membership_invitation_ibfk_1
        foreign key (target_subject_id) references arte_platform_principal_identity (subject_id),
    constraint arte_platform_membership_invitation_ibfk_2
        foreign key (issued_by) references arte_platform_principal_identity (subject_id),
    constraint arte_platform_membership_invitation_ibfk_3
        foreign key (tenant_id) references arte_platform_tenant (id),
    constraint arte_platform_membership_invitation_ibfk_4
        foreign key (tenant_id, workspace_id) references arte_platform_workspace (tenant_id, id),
    check ((`role` = 2) or ((`workspace_id` is not null) and (`role` = 3))),
    check (((`state` = 1) and (`accepted_member_id` is not null)) or
           ((`state` <> 1) and (`accepted_member_id` is null))),
    constraint ck_platform_invitation_state
        check ((`state` between 0 and 4) and (`version` >= 0))
)
    comment '租户与工作空间成员邀请';

create index issued_by
    on arte_platform_membership_invitation (issued_by);

create index ix_platform_membership_invitation_scope
    on arte_platform_membership_invitation (tenant_id, workspace_id);

create index ix_platform_membership_invitation_target
    on arte_platform_membership_invitation (target_subject_id, id);

-- section: tag
-- Install after the platform workspace schema. The tag tree starts empty.
CREATE TABLE IF NOT EXISTS arte_platform_tag
(
    tenant_id       varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户',
    workspace_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属工作空间',
    id              varchar(64) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '稳定标签 ID',
    parent_id       varchar(64) CHARACTER SET ascii COLLATE ascii_bin      NULL COMMENT '同空间父标签 ID，空值表示根层',
    sort_rank       bigint                                                 NOT NULL COMMENT '同一父节点下的顺序',
    name            varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '标签显示名',
    normalized_name varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '名称规范化结果，归档时保留',
    state           varchar(16) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT 'ACTIVE 活跃，ARCHIVED 已归档',
    version         bigint                                                 NOT NULL COMMENT '节点乐观锁版本',
    created_by      varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '创作者稳定主体 ID',
    created_at      datetime(6)                                            NOT NULL COMMENT 'UTC 创建时间',
    archived_at     datetime(6)                                            NULL COMMENT 'UTC 归档时间',
    PRIMARY KEY (tenant_id, workspace_id, id),
    UNIQUE KEY uk_platform_tag_name (tenant_id, workspace_id, normalized_name),
    KEY ix_platform_tag_tree (tenant_id, workspace_id, parent_id, state, sort_rank, id),
    KEY ix_platform_tag_archived (tenant_id, workspace_id, state, archived_at, id),
    CHECK (sort_rank >= 0 AND version >= 0),
    CHECK ((state = 'ACTIVE' AND archived_at IS NULL) OR (state = 'ARCHIVED' AND archived_at IS NOT NULL)),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    FOREIGN KEY (tenant_id, workspace_id, parent_id) REFERENCES arte_platform_tag (tenant_id, workspace_id, id)
    ) ENGINE = InnoDB COMMENT ='工作空间公共标签树';

CREATE TABLE IF NOT EXISTS arte_platform_resource_tag
(
    binding_key   char(64) CHARACTER SET ascii COLLATE ascii_bin         NOT NULL COMMENT '完整空间、资源和标签身份的长度前缀摘要',
    tenant_id     varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属租户',
    workspace_id  varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '资源和标签的同一归属空间',
    resource_type varchar(96) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '平台登记的资源类型',
    resource_id   varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '资源稳定 ID，实际归属由领域适配核验',
    tag_id        varchar(64) CHARACTER SET ascii COLLATE ascii_bin      NOT NULL COMMENT '关联标签 ID',
    bound_by      varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '绑定者稳定主体 ID',
    bound_at      datetime(6)                                            NOT NULL COMMENT 'UTC 绑定时间',
    PRIMARY KEY (binding_key),
    KEY ix_platform_resource_tag_target (tenant_id, workspace_id, resource_type, resource_id(192)),
    KEY ix_platform_resource_tag_reverse (tenant_id, workspace_id, tag_id, resource_type, resource_id(192)),
    FOREIGN KEY (tenant_id, workspace_id, tag_id) REFERENCES arte_platform_tag (tenant_id, workspace_id, id)
    ) ENGINE = InnoDB COMMENT ='公共标签与领域资源的关联';

-- section: ai-control
-- Apply once after public workspace and new AI execution DDL. No startup DDL or implicit config import.
CREATE TABLE arte_ai_control_revision
(
    version      bigint       NOT NULL COMMENT '已发布控制面修订版本，正整数；历史不可覆盖',
    payload longtext NOT NULL COMMENT '审核连接、独立 reviewedPlans、精确费率、默认开关与费率上限及工具定义的固定结构 JSON；审核方案不生成执行绑定或用户账户',
    published_by varchar(256) NOT NULL COMMENT '发布者稳定主体 ID，供审计关联',
    published_at timestamp(6) NOT NULL COMMENT '修订发布时显式写入的时间，微秒精度',
    PRIMARY KEY (version),
    CHECK (version >= 1)
) ENGINE=InnoDB COMMENT='AI 数据库控制面的不可变发布历史';

CREATE TABLE arte_ai_control_head
(
    id      int    NOT NULL COMMENT '唯一发布指针，固定为 1',
    version bigint NOT NULL COMMENT '当前发布版本；0 表示尚未显式导入配置',
    PRIMARY KEY (id),
    CHECK (id = 1 AND version >= 0)
) ENGINE=InnoDB COMMENT='AI 控制面当前发布指针';

CREATE TABLE arte_ai_tenant_catalog_revision
(
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '目录所属租户',
    version      bigint       NOT NULL COMMENT '租户内不可变修订号',
    payload      longtext     NOT NULL COMMENT '连接、方案、费率版本及空间授权，不含密钥',
    published_by varchar(256) NOT NULL COMMENT '操作主体 ID',
    published_at datetime(6) NOT NULL COMMENT 'UTC 发布时间',
    PRIMARY KEY (tenant_id, version),
    FOREIGN KEY (tenant_id) REFERENCES arte_platform_tenant (id),
    CHECK (version > 0)
) ENGINE=InnoDB COMMENT='租户 AI 目录修订';

CREATE TABLE arte_ai_tenant_catalog_head
(
    tenant_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '目录所属租户',
    version   bigint NOT NULL COMMENT '当前已发布修订',
    adoption_enabled boolean NOT NULL DEFAULT FALSE COMMENT '是否已切换本租户的模型新采用入口',
    PRIMARY KEY (tenant_id),
    FOREIGN KEY (tenant_id, version) REFERENCES arte_ai_tenant_catalog_revision (tenant_id, version)
) ENGINE=InnoDB COMMENT='租户 AI 目录当前修订';

CREATE TABLE arte_ai_workspace_configuration
(
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属公共租户 ID',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '所属公共空间 ID，与租户共同限定范围',
    payload longtext NOT NULL COMMENT '实际模型资源与固定版本选择、启用状态及模板来源；预算规则独立保存；不包含历史消息或密钥',
    version      bigint                                                 NOT NULL COMMENT '空间 AI 配置的乐观锁版本，更新时递增',
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (version >= 0)
) ENGINE=InnoDB COMMENT='空间独立 AI 设置；模板发布不覆盖已有配置';

CREATE TABLE arte_ai_legacy_model_retirement
(
    id int NOT NULL COMMENT '平台唯一行，固定为 1',
    version bigint NOT NULL COMMENT '平台退役 CAS 版本',
    retired boolean NOT NULL COMMENT '是否永久关闭旧模型目录的新采用和执行',
    PRIMARY KEY (id),
    CHECK (id = 1 AND version >= 0)
) ENGINE=InnoDB COMMENT='平台旧模型目录退役开关';

CREATE TABLE arte_ai_workspace_model_cutover
(
    tenant_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '切换所属租户',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '切换执行空间',
    version bigint NOT NULL COMMENT '切换操作的 CAS 版本',
    payload longtext NOT NULL COMMENT '固定替换版本、配置和预算版本、审批编号及切换状态',
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (version > 0)
) ENGINE=InnoDB COMMENT='空间模型迁移与显式回切记录';

CREATE TABLE arte_ai_workspace_rate_cap
(
    tenant_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '审批所属租户',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '审批适用空间',
    payload longtext NOT NULL COMMENT '租户批准的精确费率和分主体额度上限',
    version bigint NOT NULL COMMENT '审批 CAS 版本',
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (version > 0)
) ENGINE=InnoDB COMMENT='租户审批的空间 AI 费率和额度上限';

CREATE TABLE arte_ai_workspace_budget_rule
(
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '规则所属租户',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '规则所属目标空间',
    payload      longtext                                               NOT NULL COMMENT '独立精确费率批准规则；不保存主体账户或模型授权',
    version      bigint                                                 NOT NULL COMMENT '规则集合 CAS 版本，与模型配置版本独立',
    PRIMARY KEY (tenant_id, workspace_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    CHECK (version >= 0)
) ENGINE=InnoDB COMMENT='目标空间独立预算规则；撤销不删除历史账本';

CREATE TABLE arte_ai_budget_definition
(
    budget_ref   varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '预算唯一引用，按空间、主体及费率确定，不复用旧账户',
    tenant_id    varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '预算所属租户 ID',
    workspace_id varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '预算所属空间 ID',
    subject_id   varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '账户所属稳定主体 ID；不同主体保持独立账本',
    payload      longtext                                               NOT NULL COMMENT '预算定义 JSON；余额、预留和已计费用继续由 arte_ai_account 权威保存',
    version      bigint                                                 NOT NULL COMMENT '预算定义乐观锁版本，非负',
    PRIMARY KEY (budget_ref),
    KEY          ix_ai_budget_scope(tenant_id,workspace_id,subject_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES arte_platform_workspace (tenant_id, id),
    FOREIGN KEY (subject_id) REFERENCES arte_platform_principal_identity (subject_id),
    CHECK (version >= 0)
) ENGINE=InnoDB COMMENT='公共空间预算定义，不覆盖既有 AI 历史和账本归属';
