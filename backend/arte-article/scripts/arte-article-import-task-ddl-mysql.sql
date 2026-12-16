-- 批量 Markdown ZIP 导入任务。缺表时应用使用此脚本建表，也可由数据库升级账号提前执行。
CREATE TABLE IF NOT EXISTS arte_article_import_task
(
    id                  CHAR(36) CHARACTER SET ascii COLLATE ascii_bin    NOT NULL COMMENT '导入任务 ID',
    owner_subject       VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '发起导入的用户稳定主体 ID',
    tenant_id           VARCHAR(256) COLLATE utf8mb4_bin                  NOT NULL COMMENT '目标工作空间所属的租户 ID',
    workspace_id        VARCHAR(256) COLLATE utf8mb4_bin                  NOT NULL COMMENT '导入目标工作空间 ID',
    target_folder_id    VARCHAR(256) COLLATE utf8mb4_bin                  NULL COMMENT '目标目录 ID，NULL 表示工作空间根目录',
    request_key         CHAR(64) CHARACTER SET ascii COLLATE ascii_bin    NOT NULL COMMENT '客户端幂等键的 SHA-256',
    request_hash        CHAR(64) CHARACTER SET ascii COLLATE ascii_bin    NOT NULL COMMENT '目标目录、文件名和声明字节数组成的请求摘要',
    file_name           VARCHAR(255)                                      NOT NULL COMMENT '用户上传的 ZIP 文件名称',
    file_size           BIGINT                                            NOT NULL COMMENT '任务创建时声明的 ZIP 文件字节数',
    state               VARCHAR(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '导入业务阶段和终态',
    source_artifact_id  CHAR(36) CHARACTER SET ascii COLLATE ascii_bin    NULL COMMENT '已封存的 ZIP 临时文件 ID',
    plan_artifact_id    CHAR(36) CHARACTER SET ascii COLLATE ascii_bin    NULL COMMENT '已发布的导入计划临时文件 ID',
    review_artifact_id  CHAR(36) CHARACTER SET ascii COLLATE ascii_bin    NULL COMMENT '已发布的详细校验结果临时文件 ID',
    preview_json        JSON                                              NULL COMMENT '预览摘要，包含计划版本、摘要和可用确认方式',
    confirmed_mode      VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '用户确认的导入方式，STANDARD 普通，COMPATIBLE 兼容',
    authorization_epoch BIGINT                                            NULL COMMENT '用户确认时的账号安全代次，提交时重新核验',
    confirmed_at        DATETIME(6)                                       NULL COMMENT '用户确认导入的时间（UTC）',
    available_at        DATETIME(6)                                       NOT NULL COMMENT '后台阶段最早可领取时间（UTC）',
    lease_owner         CHAR(36) CHARACTER SET ascii COLLATE ascii_bin    NULL COMMENT '当前业务租约的工作实例 ID',
    lease_epoch         BIGINT                                            NOT NULL DEFAULT 0 COMMENT '业务租约代次，变更后旧持有者不可推进任务',
    lease_until         DATETIME(6)                                       NULL COMMENT '当前业务租约到期时间（UTC）',
    stage_deadline      DATETIME(6)                                       NULL COMMENT '当前阶段的最晚执行时间（UTC）',
    scan_attempts       INT                                               NOT NULL DEFAULT 0 COMMENT '校验阶段已领取的次数',
    import_attempts     INT                                               NOT NULL DEFAULT 0 COMMENT '导入阶段已领取的次数',
    upload_deadline     DATETIME(6)                                       NOT NULL COMMENT '最晚可发起或重试 ZIP 上传的时间（UTC）',
    confirm_deadline    DATETIME(6)                                       NULL COMMENT '预览结果最晚可确认时间（UTC）',
    hard_deadline       DATETIME(6)                                       NOT NULL COMMENT '任务执行的总截止时间（UTC）',
    result_json         JSON                                              NULL COMMENT '成功提交的文章和目录回执',
    error_code          VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '最近一次可见的错误码',
    error_message       VARCHAR(1024)                                     NULL COMMENT '展示给任务操作者的错误说明',
    terminal_at         DATETIME(6)                                       NULL COMMENT '业务状态进入终态的时间（UTC）',
    cleanup_state       VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'NONE' COMMENT '独立于业务终态的临时文件清理状态',
    cleanup_at          DATETIME(6)                                       NULL COMMENT '清理最早可领取时间，领取后表示清理租约到期时间（UTC）',
    cleanup_epoch       BIGINT                                            NOT NULL DEFAULT 0 COMMENT '清理租约代次，用于拒绝旧实例回写状态',
    cleanup_attempts    INT                                               NOT NULL DEFAULT 0 COMMENT '清理发生失败的次数，用于计算退避时间',
    cleaned_at          DATETIME(6)                                       NULL COMMENT '所有已登记临时文件清理核验完成时间（UTC）',
    created_at          DATETIME(6)                                       NOT NULL COMMENT '导入任务创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uq_article_import_request (owner_subject, tenant_id, workspace_id, request_key),
    KEY ix_article_import_owner (owner_subject, tenant_id, workspace_id, created_at, id),
    KEY ix_article_import_schedule (state, available_at, id),
    KEY ix_article_import_lease (state, lease_until, id),
    KEY ix_article_import_deadline (state, hard_deadline, id),
    KEY ix_article_import_upload (state, upload_deadline, id),
    KEY ix_article_import_confirm (state, confirm_deadline, id),
    KEY ix_article_import_cleanup (cleanup_state, cleanup_at, id),
    KEY ix_article_import_retention (cleanup_state, terminal_at, id)
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4 COMMENT ='批量 Markdown ZIP 导入任务，记录业务进度、确认结果和临时文件清理状态';

CREATE TABLE IF NOT EXISTS arte_article_import_artifact
(
    id              CHAR(36) CHARACTER SET ascii COLLATE ascii_bin     NOT NULL COMMENT '临时文件登记 ID',
    task_id         CHAR(36) CHARACTER SET ascii COLLATE ascii_bin     NOT NULL COMMENT '所属导入任务 ID',
    attempt_epoch   BIGINT                                             NOT NULL COMMENT '创建该对象时持有的业务租约代次',
    kind            VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin   NOT NULL COMMENT '对象种类，SOURCE 原包，PLAN 计划，REVIEW 校验明细',
    object_key      VARCHAR(180) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '私有临时桶中不可变的对象键',
    byte_size       BIGINT                                             NOT NULL COMMENT '临时对象登记时核验的文件字节数',
    sha256          CHAR(64) CHARACTER SET ascii COLLATE ascii_bin     NOT NULL COMMENT '临时对象内容的 SHA-256 十六进制摘要',
    state           VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin   NOT NULL COMMENT '对象写入、封存及删除复查状态',
    upload_id       VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '七牛分片上传会话 ID，写入分片前登记',
    write_until     DATETIME(6)                                        NOT NULL COMMENT '对象写入令牌的最晚有效时间（UTC）',
    delete_check_at DATETIME(6)                                        NULL COMMENT '删除未封存对象后的最早复查时间（UTC）',
    deleted_at      DATETIME(6)                                        NULL COMMENT '对象已核验删除的时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uq_article_import_object (object_key),
    UNIQUE KEY uq_article_import_attempt (task_id, attempt_epoch, kind),
    KEY ix_article_import_artifact_gc (state, write_until, task_id),
    CONSTRAINT fk_article_import_artifact_task FOREIGN KEY (task_id)
    REFERENCES arte_article_import_task (id) ON DELETE CASCADE
    ) ENGINE = InnoDB
    DEFAULT CHARSET = utf8mb4 COMMENT ='批量 Markdown ZIP 导入临时文件登记，跟踪私有对象、分片会话和删除复查';

CREATE TABLE IF NOT EXISTS arte_article_import_blob_part (
    artifact_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '所属临时文件登记 ID',
    part_no     INT NOT NULL COMMENT '分片序号，0 是完整对象的发布标记',
    payload     MEDIUMBLOB NOT NULL COMMENT '数据库模式下按附件分片大小保存的导入临时内容',
    PRIMARY KEY (artifact_id, part_no),
    CONSTRAINT fk_article_import_blob_artifact FOREIGN KEY (artifact_id)
        REFERENCES arte_article_import_artifact (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='文章附件使用数据库存储时的导入临时文件分片';
